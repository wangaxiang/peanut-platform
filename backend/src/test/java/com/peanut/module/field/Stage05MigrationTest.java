package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named = "PEANUT_UPGRADE_TEST_URL", matches = ".+/peanut_stage05_upgrade$")
class Stage05MigrationTest {
    @Test
    void upgradesACloneOfV9WithoutChangingExistingCountsOrChecksums() {
        var source = new DriverManagerDataSource(System.getenv("PEANUT_UPGRADE_TEST_URL"),
                System.getenv("DB_USER"), System.getenv("DB_PASS"));
        var db = new JdbcTemplate(source);
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : db.queryForList("""
                SELECT tablename FROM pg_tables WHERE schemaname='public'
                AND tablename NOT IN ('spatial_ref_sys','flyway_schema_history') ORDER BY tablename
                """, String.class)) {
            assertThat(table).matches("[a-z0-9_]+");
            counts.put(table, db.queryForObject("SELECT count(*) FROM public." + table, Long.class));
        }
        var before = history(db);
        assertThat(before).hasSize(9);
        assertThat(db.queryForObject("SELECT count(*) FROM field", Long.class)).isPositive();
        var areas = db.queryForList("SELECT id,area_mu FROM field ORDER BY id");
        var flyway = Flyway.configure().dataSource(source).target("10").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        var after = history(db);
        assertThat(after).hasSize(10);
        assertThat(after.subList(0, before.size())).isEqualTo(before);
        assertThat(db.queryForList("SELECT id,area_mu FROM field ORDER BY id")).isEqualTo(areas);
        counts.forEach((table, count) -> assertThat(db.queryForObject("SELECT count(*) FROM public." + table, Long.class)).isEqualTo(count));
        assertThat(db.queryForObject("SELECT count(*) FROM sys_user", Long.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM auth_refresh_session", Long.class)).isZero();
        flyway.validate();
    }

    private static List<Map<String,Object>> history(JdbcTemplate db) {
        return db.queryForList("SELECT version,script,checksum,success FROM flyway_schema_history ORDER BY installed_rank");
    }
}
