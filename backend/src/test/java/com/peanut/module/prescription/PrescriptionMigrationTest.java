package com.peanut.module.prescription;

import static org.assertj.core.api.Assertions.assertThat;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named="SPRING_DATASOURCE_URL",matches=".+/peanut_prescription_integration$")
class PrescriptionMigrationTest {
    @Test
    void validatesFreshAndIncrementalFlywayMigrations() {
        var clean=Flyway.configure().dataSource(source("peanut_prescription_clean")).target("18").load();
        assertThat(clean.migrate().migrationsExecuted).isEqualTo(18);
        clean.validate();
        var upgrade=source("peanut_prescription_upgrade");
        Flyway.configure().dataSource(upgrade).target("17").load().migrate();
        var db=new JdbcTemplate(upgrade);
        String history="SELECT version,checksum FROM flyway_schema_history ORDER BY installed_rank";
        var before=db.queryForList(history);
        long field=db.queryForObject("""
                INSERT INTO field(name,geometry,area_mu) VALUES ('Legacy',ST_MakeEnvelope(116,34,116.01,34.01,4326),20)
                RETURNING id
                """,Long.class);
        db.update("INSERT INTO prescription_map(field_id,map_type,zones) VALUES (?,'spray','{\"legacy\":true}')",field);
        var flyway=Flyway.configure().dataSource(upgrade).target("18").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(db.queryForList(history).subList(0,17)).isEqualTo(before);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM prescription_map WHERE zones='{"legacy":true}' AND source_mode='ndvi_soil'
                   AND execution_progress=0 AND grid_size_m=15
                """,Long.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM iot_device_type WHERE category='applicator'",Long.class)).isEqualTo(2);
        flyway.validate();
    }

    private DriverManagerDataSource source(String database) {
        String base=System.getenv("SPRING_DATASOURCE_URL");
        return new DriverManagerDataSource(base.substring(0,base.lastIndexOf('/')+1)+database,
                System.getenv("DB_USER"),System.getenv("DB_PASS"));
    }
}
