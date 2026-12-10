package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named = "PEANUT_V14_TEST_URL", matches = ".+/peanut_v14_upgrade$")
class PestMigrationTest {
    @Test
    void migratesExistingV13RowsWithoutChangingHistory() {
        var source = new DriverManagerDataSource(System.getenv("PEANUT_V14_TEST_URL"),
                System.getenv("DB_USER"), System.getenv("DB_PASS"));
        var jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).target("13").load().migrate();
        String history = "SELECT version, script, checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank";
        var before = jdbc.queryForList(history);
        assertThat(before).hasSize(13);
        long field = jdbc.queryForObject("""
                INSERT INTO field(name,geometry,area_mu)
                VALUES ('v13-fixture',ST_GeomFromText('POLYGON((117 36,118 36,118 37,117 37,117 36))',4326),10)
                RETURNING id
                """, Long.class);
        try {
            long id = jdbc.queryForObject("""
                    INSERT INTO pest_detection(field_id,source,image_url,detections)
                    VALUES (?,'manual_upload','old-image','[]') RETURNING id
                    """, Long.class, field);
            String keys = """
                    SELECT conname,pg_get_constraintdef(oid) FROM pg_constraint
                    WHERE conrelid='pest_detection'::regclass AND contype='f'
                    """;
            var originalKeys = jdbc.queryForList(keys);
            var flyway = Flyway.configure().dataSource(source).target("14").load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            flyway.validate();
            var after = jdbc.queryForList(history);
            assertThat(after).hasSize(14);
            assertThat(after.subList(0, 13)).isEqualTo(before);
            assertThat(jdbc.queryForList(keys)).containsAll(originalKeys);
            assertThat(jdbc.queryForMap("SELECT * FROM pest_detection WHERE id=?", id))
                    .containsEntry("image_url", "old-image").containsEntry("severity", "low")
                    .containsEntry("handling_status", "pending").containsEntry("is_simulated", false)
                    .containsEntry("expert_status", "unreviewed").containsEntry("location_lat", null);
            var enhancements = Flyway.configure().dataSource(source).target("15").load();
            assertThat(enhancements.migrate().migrationsExecuted).isEqualTo(1);
            enhancements.validate();
            assertThat(jdbc.queryForList(history).subList(0, 14)).isEqualTo(after);
            assertThat(jdbc.queryForMap("""
                    SELECT image_url, env_snapshot, fusion_result, suspected_detections::text AS suspected,
                           priority_reasons::text AS reasons FROM pest_detection WHERE id=?
                    """, id)).containsEntry("image_url", "old-image").containsEntry("env_snapshot", null)
                    .containsEntry("fusion_result", null).containsEntry("suspected", "[]").containsEntry("reasons", "[]");
            jdbc.update("UPDATE pest_detection SET source='iot_trap' WHERE id=?", id);
            jdbc.update("UPDATE pest_detection SET source='video_patrol' WHERE id=?", id);
            assertThat(jdbc.queryForList(keys)).containsAll(originalKeys);
        } finally {
            jdbc.update("DELETE FROM pest_detection WHERE field_id=?", field);
            jdbc.update("DELETE FROM field WHERE id=?", field);
        }
    }
}
