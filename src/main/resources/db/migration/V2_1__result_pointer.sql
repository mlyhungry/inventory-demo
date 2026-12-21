ALTER TABLE inv_session ADD COLUMN selection_json TEXT NULL;
ALTER TABLE inv_session ADD COLUMN snapshot_json TEXT NULL;
ALTER TABLE inv_session ADD COLUMN authorization_version VARCHAR(64) NULL;
ALTER TABLE inv_session ADD COLUMN result_expires_at TIMESTAMP(6) NULL;

ALTER TABLE inv_message ADD COLUMN authorization_version VARCHAR(64) NULL;
