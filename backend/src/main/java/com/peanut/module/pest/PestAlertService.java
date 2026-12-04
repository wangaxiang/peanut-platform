package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
class PestAlertService {
    private static final Logger LOG = LoggerFactory.getLogger(PestAlertService.class);
    private final JdbcClient jdbc;

    PestAlertService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(long field, long detection, JsonNode boxes, String severity, boolean simulated) {
        if (boxes.isEmpty()) return;
        // Serialize check-and-insert for concurrent scans of this field.
        jdbc.sql("SELECT id FROM field WHERE id=:id FOR NO KEY UPDATE").param("id", field).query(Long.class).single();
        var types = new TreeMap<String, String>();
        boxes.forEach(box -> types.put(box.required("name").asText(), box.required("type").asText()));
        types.forEach((name, type) -> {
            int inserted = jdbc.sql("""
                    INSERT INTO pest_alert_log(field_id,detection_id,pest_name,pest_type,severity,is_simulated,message,created_at)
                    SELECT :field,:detection,:name,:type,:severity,:simulated,:message,clock_timestamp()
                    WHERE NOT EXISTS (
                        SELECT 1 FROM pest_alert_log
                        WHERE field_id=:field AND pest_name=:name AND created_at>=clock_timestamp()-interval '24 hours'
                    )
                    """).param("field", field).param("detection", detection).param("name", name)
                    .param("type", type).param("severity", severity).param("simulated", simulated)
                    .param("message", (simulated ? "演示识别：" : "病虫害检出：") + name).update();
            if (inserted == 0) return;
            jdbc.sql("UPDATE pest_detection SET alert_sent=true WHERE id=:id").param("id", detection).update();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    LOG.info("pest_alert fieldId={} detectionId={} pestName={} severity={} simulated={}",
                            field, detection, name, severity, simulated);
                    // TODO: replace with wechat push
                }
            });
        });
    }
}
