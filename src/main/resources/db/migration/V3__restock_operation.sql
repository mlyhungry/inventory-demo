CREATE TABLE inv_operation (
    operation_id VARCHAR(36) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    request_key VARCHAR(80) NOT NULL,
    action_name VARCHAR(48) NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    command_digest VARCHAR(64) NOT NULL,
    snapshot_json TEXT NOT NULL,
    snapshot_digest VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    expire_time TIMESTAMP(6) NOT NULL,
    todo_id BIGINT,
    receipt_json TEXT,
    confirmed_time TIMESTAMP(6),
    created_user VARCHAR(64) NOT NULL,
    created_time TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_time TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_inv_operation_request UNIQUE (project_id, owner_id, request_key),
    CONSTRAINT uk_inv_operation_owner UNIQUE (project_id, owner_id, operation_id),
    CONSTRAINT ck_inv_operation_status CHECK (status IN ('PREPARED','SUCCEEDED','CANCELLED','EXPIRED','STALE','INVALIDATED'))
);
CREATE INDEX idx_inv_operation_session ON inv_operation(project_id, owner_id, session_id, created_time);

CREATE TABLE inv_todo (
    todo_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    operation_id VARCHAR(36) NOT NULL,
    status VARCHAR(24) NOT NULL,
    created_time TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_inv_todo_operation UNIQUE (operation_id),
    CONSTRAINT fk_inv_todo_operation FOREIGN KEY (operation_id) REFERENCES inv_operation(operation_id)
);
CREATE TABLE inv_todo_line (
    todo_id BIGINT NOT NULL,
    stock_id BIGINT NOT NULL,
    qty INT NOT NULL,
    warehouse_code VARCHAR(32) NOT NULL,
    sku VARCHAR(64) NOT NULL,
    PRIMARY KEY (todo_id, stock_id),
    CONSTRAINT fk_inv_todo_line_todo FOREIGN KEY (todo_id) REFERENCES inv_todo(todo_id),
    CONSTRAINT ck_inv_todo_line_qty CHECK (qty > 0 AND qty <= 10000)
);
