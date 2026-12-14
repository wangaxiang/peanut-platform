package com.peanut.module.iot;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class TelemetryDedupeCleanup {
    private final JdbcClient jdbc;

    TelemetryDedupeCleanup(JdbcClient jdbc) {
        this.jdbc=jdbc;
    }

    @Scheduled(cron="0 15 3 * * *",zone="Asia/Shanghai")
    void prune() {
        jdbc.sql("""
                WITH latest AS (
                    SELECT DISTINCT ON (device_id) id FROM iot_telemetry_dedupe
                    ORDER BY device_id,COALESCE(sampled_at,received_at) DESC,id DESC
                )
                DELETE FROM iot_telemetry_dedupe d
                WHERE d.received_at<now()-interval '30 days'
                  AND (d.sampled_at IS NULL OR d.sampled_at<now()-interval '30 days')
                  AND NOT EXISTS (SELECT 1 FROM latest WHERE latest.id=d.id)
                """).update();
    }
}
