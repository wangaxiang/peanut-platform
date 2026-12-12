package com.peanut.module.irrigation;

import static org.assertj.core.api.Assertions.assertThat;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named="PEANUT_TEST_IRRIGATION",matches="true")
class IrrigationMigrationTest {
    @Test
    void freshAndV18ThroughV20DatabasesUpgradeWithoutChangingPriorRowsOrChecksums() {
        var fresh = Flyway.configure().dataSource(source("peanut_irrigation_fresh")).target("20").load();
        assertThat(fresh.migrate().migrationsExecuted).isEqualTo(20);
        fresh.validate();

        var upgrade = source("peanut_irrigation_upgrade");
        assertThat(Flyway.configure().dataSource(upgrade).target("18").load().migrate().migrationsExecuted).isEqualTo(18);
        var db = new JdbcTemplate(upgrade);
        String history = "SELECT version,checksum FROM flyway_schema_history ORDER BY installed_rank";
        var before = db.queryForList(history);
        long field = db.queryForObject("""
                INSERT INTO field(name,geometry,area_mu) VALUES ('V18 留存地块',ST_MakeEnvelope(116,34,116.01,34.01,4326),20)
                RETURNING id
                """,Long.class);
        long device = db.queryForObject("""
                INSERT INTO irrigation_device(field_id,device_sn,zone_count,online) VALUES (?,'legacy-controller',3,false)
                RETURNING id
                """,Long.class,field);
        long task = db.queryForObject("""
                INSERT INTO irrigation_task(field_id,device_id,zone_ids,trigger_type,status,actual_water_m3)
                VALUES (?,?,ARRAY[1,2],'manual','done',1.25) RETURNING id
                """,Long.class,field,device);
        var flyway = Flyway.configure().dataSource(upgrade).target("19").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        flyway.validate();
        assertThat(db.queryForList(history).subList(0,18)).isEqualTo(before);
        assertThat(db.queryForObject("SELECT count(*) FROM irrigation_device WHERE id=? AND zone_count=3 AND access_mode='real'",Long.class,device))
                .isEqualTo(1);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM irrigation_task WHERE id=? AND status='done' AND actual_water_m3=1.25 AND mode='water_only'
                """,Long.class,task)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT auto_irrigation_rain_skip FROM field WHERE id=?",Boolean.class,field)).isTrue();
        assertThat(db.update("UPDATE irrigation_task SET status='paused' WHERE id=?",task)).isEqualTo(1);
        assertThat(db.update("UPDATE irrigation_task SET status='cancelled' WHERE id=?",task)).isEqualTo(1);
        var through19=db.queryForList(history);
        var version20=Flyway.configure().dataSource(upgrade).target("20").load();
        assertThat(version20.migrate().migrationsExecuted).isEqualTo(1);
        version20.validate();
        assertThat(db.queryForList(history).subList(0,19)).isEqualTo(through19);
        assertThat(db.queryForObject("SELECT count(*) FROM field_economics_profile",Long.class)).isZero();
        assertThat(db.queryForObject("SELECT actual_water_m3 FROM irrigation_task WHERE id=?",java.math.BigDecimal.class,task))
                .isEqualByComparingTo("1.25");
        var through20 = db.queryForList(history);
        var version22 = Flyway.configure().dataSource(upgrade).target("22").load();
        assertThat(version22.migrate().migrationsExecuted).isEqualTo(2);
        version22.validate();
        assertThat(db.queryForList(history).subList(0,20)).isEqualTo(through20);
        assertThat(db.queryForObject("SELECT count(*) FROM pg_tables WHERE schemaname='public' AND tablename LIKE 'agent_%'",
                Long.class)).isEqualTo(6);
    }

    private DriverManagerDataSource source(String database) {
        String base = System.getenv("SPRING_DATASOURCE_URL");
        return new DriverManagerDataSource(base.substring(0,base.lastIndexOf('/')+1)+database,
                System.getenv("DB_USER"),System.getenv("DB_PASS"));
    }
}
