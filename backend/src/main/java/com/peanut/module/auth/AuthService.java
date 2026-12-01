package com.peanut.module.auth;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.ParseException;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AuthService {
    static final Duration REFRESH_TTL = Duration.ofDays(7);
    private static final String ISSUER = "peanut-platform";
    private final JdbcClient jdbc;
    private final Clock clock;
    private final byte[] key;
    private final String bootstrapName;
    private final String bootstrapPassword;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();
    private final String dummy = passwords.encode(UUID.randomUUID().toString());

    AuthService(JdbcClient jdbc, Clock clock, @Value("${jwt.secret:}") String key,
            @Value("${auth.bootstrap-admin-username:admin}") String bootstrapName,
            @Value("${auth.bootstrap-admin-password:}") String bootstrapPassword) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.key = key.getBytes(StandardCharsets.UTF_8);
        this.bootstrapName = bootstrapName;
        this.bootstrapPassword = bootstrapPassword;
        if (enabled() && this.key.length < 32) throw new IllegalArgumentException("JWT_SECRET requires at least 32 bytes");
    }

    public record User(long id, String username, String role, List<Long> fieldIds) {
        public boolean scoped() { return !"ADMIN".equals(role); }
        public void checkField(long id) {
            if (scoped() && !fieldIds.contains(id)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账户无权访问该地块");
        }
    }
    record Tokens(User user, String accessToken, String refreshToken, OffsetDateTime expires) {}
    private record Account(User user, String hash) {}
    private record Session(UUID id, UUID family, long userId, OffsetDateTime expiry, boolean rotated, boolean revoked) {}

    public boolean enabled() { return key.length > 0; }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void bootstrap() {
        if (bootstrapPassword.isEmpty()) return;
        int length = bootstrapPassword.getBytes(StandardCharsets.UTF_8).length;
        if (!enabled() || length < 12 || length > 72 || bootstrapName.isBlank() || bootstrapName.length() > 80) {
            throw new IllegalStateException("Invalid bootstrap administrator configuration");
        }
        jdbc.sql("LOCK TABLE sys_user IN SHARE ROW EXCLUSIVE MODE").update();
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM sys_user WHERE role='ADMIN')").query(Boolean.class).single()) {
            jdbc.sql("INSERT INTO sys_user(username,password_hash,role) VALUES (:name,:hash,'ADMIN')")
                    .param("name", bootstrapName).param("hash", passwords.encode(bootstrapPassword)).update();
        }
    }

    @Transactional
    public Tokens login(String name, String password) {
        if (!enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台登录尚未配置");
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) throw unauthorized();
        Account account = jdbc.sql("SELECT * FROM sys_user WHERE username=:name AND enabled FOR UPDATE")
                .param("name", name).query((row,n) -> new Account(user(row), row.getString("password_hash")))
                .optional().orElse(null);
        if (!passwords.matches(password, account == null ? dummy : account.hash()) || account == null) throw unauthorized();
        return issue(account.user(), UUID.randomUUID(), null, now().plus(REFRESH_TTL));
    }

    @Transactional
    public Tokens refresh(String token) {
        if (!enabled()) return null;
        Session initial = session(token);
        if (initial == null) return null;
        User user = findUser(initial.userId(), true);
        Session current = session(token);
        if (user == null || current == null || current.revoked() || !current.expiry().isAfter(now())) return null;
        if (current.rotated()) {
            revoke(current.family());
            return null;
        }
        jdbc.sql("UPDATE auth_refresh_session SET rotated_at=:now WHERE id=:id")
                .param("now", now()).param("id", current.id()).update();
        return issue(user, current.family(), current.id(), current.expiry());
    }

    @Transactional
    public void logout(String token) {
        Session current = session(token);
        if (current == null) return;
        jdbc.sql("SELECT id FROM sys_user WHERE id=:id FOR UPDATE").param("id", current.userId()).query(Long.class).single();
        revoke(current.family());
    }

    public User bearer(String header) {
        if (!enabled() || header == null || !header.startsWith("Bearer ")) return null;
        String value = header.substring(7);
        if (value.chars().filter(c -> c == '.').count() != 2) return null;
        try {
            var jwt = SignedJWT.parse(value);
            if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(new MACVerifier(key))) throw unauthorized();
            var claims = jwt.getJWTClaimsSet();
            if (!ISSUER.equals(claims.getIssuer()) || claims.getExpirationTime() == null
                    || !claims.getExpirationTime().toInstant().isAfter(clock.instant())) throw unauthorized();
            long id = Long.parseLong(claims.getSubject());
            UUID family = UUID.fromString(claims.getStringClaim("sid"));
            boolean active = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM auth_refresh_session
                    WHERE family_id=:family AND user_id=:user AND rotated_at IS NULL AND revoked_at IS NULL AND expires_at>:now)
                    """).param("family", family).param("user", id).param("now", now()).query(Boolean.class).single();
            User user = active ? findUser(id, false) : null;
            if (user == null) throw unauthorized();
            return user;
        } catch (ParseException | JOSEException | IllegalArgumentException error) {
            throw unauthorized();
        }
    }

    private Tokens issue(User user, UUID family, UUID previous, OffsetDateTime expiry) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.sql("""
                INSERT INTO auth_refresh_session(id,family_id,user_id,token_hash,previous_id,expires_at)
                VALUES (:id,:family,:user,:hash,:previous,:expires)
                """).param("id", UUID.randomUUID()).param("family", family).param("user", user.id())
                .param("hash", hash(token)).param("previous", previous).param("expires", expiry).update();
        var claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject(Long.toString(user.id()))
                .jwtID(UUID.randomUUID().toString()).claim("sid", family.toString()).issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plus(Duration.ofHours(2)))).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            jwt.sign(new MACSigner(key));
            return new Tokens(user, jwt.serialize(), token, expiry);
        } catch (JOSEException error) {
            throw new IllegalStateException("Could not sign access token", error);
        }
    }

    Duration remaining(Tokens tokens) { return Duration.between(now(), tokens.expires()); }

    private void revoke(UUID family) {
        jdbc.sql("UPDATE auth_refresh_session SET revoked_at=:now WHERE family_id=:family AND revoked_at IS NULL")
                .param("now", now()).param("family", family).update();
    }

    private Session session(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return null;
        return jdbc.sql("SELECT * FROM auth_refresh_session WHERE token_hash=:hash").param("hash", hash(token))
                .query((row,n) -> new Session(row.getObject("id", UUID.class), row.getObject("family_id", UUID.class),
                        row.getLong("user_id"), row.getObject("expires_at", OffsetDateTime.class),
                        row.getTimestamp("rotated_at") != null, row.getTimestamp("revoked_at") != null))
                .optional().orElse(null);
    }

    private User findUser(long id, boolean lock) {
        return jdbc.sql("SELECT * FROM sys_user WHERE id=:id AND enabled" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query((row,n) -> user(row)).optional().orElse(null);
    }

    private static User user(ResultSet row) throws SQLException {
        return new User(row.getLong("id"), row.getString("username"), row.getString("role"),
                List.copyOf(Arrays.asList((Long[]) row.getArray("field_ids").getArray())));
    }

    private OffsetDateTime now() { return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录凭证无效或已过期");
    }
}
