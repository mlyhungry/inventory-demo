CREATE TABLE inv_session (
    session_id VARCHAR(36) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    result_version BIGINT NOT NULL DEFAULT 0,
    request_generation BIGINT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_inv_session_owner UNIQUE (project_id, owner_id, session_id),
    CONSTRAINT ck_inv_session_versions CHECK (result_version >= 0 AND request_generation >= 0)
);

CREATE TABLE inv_message (
    message_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    client_message_id VARCHAR(80) NOT NULL,
    direction VARCHAR(16) NOT NULL,
    request_digest VARCHAR(64),
    status VARCHAR(32) NOT NULL,
    display_json TEXT,
    operation_id VARCHAR(36),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_inv_message_request UNIQUE (project_id, owner_id, client_message_id, direction),
    CONSTRAINT fk_inv_message_session FOREIGN KEY (project_id, owner_id, session_id)
        REFERENCES inv_session(project_id, owner_id, session_id),
    CONSTRAINT ck_inv_message_direction CHECK (direction IN ('USER', 'ASSISTANT'))
);
CREATE INDEX idx_inv_message_session ON inv_message(project_id, owner_id, session_id, message_id);
