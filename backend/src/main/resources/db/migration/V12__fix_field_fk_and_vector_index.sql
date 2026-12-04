ALTER TABLE qa_log DROP CONSTRAINT qa_log_field_id_fkey,
    ADD CONSTRAINT qa_log_field_id_fkey FOREIGN KEY (field_id) REFERENCES field(id) ON DELETE SET NULL;
ALTER TABLE pest_detection DROP CONSTRAINT pest_detection_field_id_fkey,
    ADD CONSTRAINT pest_detection_field_id_fkey FOREIGN KEY (field_id) REFERENCES field(id) ON DELETE CASCADE;
ALTER TABLE prescription_map DROP CONSTRAINT prescription_map_field_id_fkey,
    ADD CONSTRAINT prescription_map_field_id_fkey FOREIGN KEY (field_id) REFERENCES field(id) ON DELETE CASCADE;
ALTER TABLE irrigation_task DROP CONSTRAINT irrigation_task_field_id_fkey,
    ADD CONSTRAINT irrigation_task_field_id_fkey FOREIGN KEY (field_id) REFERENCES field(id) ON DELETE CASCADE;
ALTER TABLE irrigation_device DROP CONSTRAINT irrigation_device_field_id_fkey,
    ADD CONSTRAINT irrigation_device_field_id_fkey FOREIGN KEY (field_id) REFERENCES field(id) ON DELETE CASCADE;
ALTER TABLE irrigation_task DROP CONSTRAINT irrigation_task_device_id_fkey,
    ADD CONSTRAINT irrigation_task_device_id_fkey FOREIGN KEY (device_id) REFERENCES irrigation_device(id) ON DELETE CASCADE;

CREATE INDEX idx_qa_log_field ON qa_log(field_id);
CREATE INDEX idx_prescription_map_field ON prescription_map(field_id);
CREATE INDEX idx_irrigation_task_field ON irrigation_task(field_id);
CREATE INDEX idx_irrigation_task_device ON irrigation_task(device_id);
CREATE INDEX idx_irrigation_device_field ON irrigation_device(field_id);
CREATE INDEX idx_patrol_flight_latest_ndvi ON patrol_flight(field_id, (coalesce(end_time, created_at)) DESC, id DESC)
    WHERE status = 'done' AND ndvi_stats IS NOT NULL;

-- Build serially so deployments with Docker's default shared-memory limit can migrate.
SET LOCAL max_parallel_maintenance_workers = 0;
-- HNSW supports cosine search without training an IVFFlat index against an empty table.
CREATE INDEX idx_knowledge_embedding_hnsw ON knowledge_chunk USING hnsw (embedding vector_cosine_ops);
DROP INDEX idx_knowledge_embedding;
ALTER INDEX idx_knowledge_embedding_hnsw RENAME TO idx_knowledge_embedding;
