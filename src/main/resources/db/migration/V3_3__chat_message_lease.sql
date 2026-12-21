ALTER TABLE inv_session ADD COLUMN active_message_id VARCHAR(80) NULL;
ALTER TABLE inv_session ADD COLUMN message_lease_until TIMESTAMP(6) NULL;
ALTER TABLE inv_session ADD COLUMN message_generation BIGINT NOT NULL DEFAULT 0;
