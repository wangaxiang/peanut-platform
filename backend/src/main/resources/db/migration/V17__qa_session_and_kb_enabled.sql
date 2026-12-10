ALTER TABLE qa_log ADD COLUMN session_id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE qa_log ADD COLUMN user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE;
ALTER TABLE qa_log ADD COLUMN grounded BOOLEAN;
ALTER TABLE qa_log ADD COLUMN truncated BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX idx_qa_log_user_session ON qa_log(user_id, session_id, id DESC);

ALTER TABLE knowledge_document ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE knowledge_chunk ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;
