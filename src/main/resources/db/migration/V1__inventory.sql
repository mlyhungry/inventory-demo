CREATE TABLE inv_stock (
    stock_id BIGINT PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    warehouse_code VARCHAR(32) NOT NULL,
    sku VARCHAR(64) NOT NULL,
    on_hand INT NOT NULL,
    reserved INT NOT NULL,
    safety_qty INT NOT NULL,
    target_qty INT NOT NULL,
    enabled BOOLEAN NOT NULL,
    version BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_inv_stock_sku UNIQUE (project_id, warehouse_code, sku),
    CONSTRAINT ck_inv_stock_counts CHECK (on_hand >= 0 AND reserved >= 0 AND reserved <= on_hand
        AND safety_qty >= 0 AND target_qty >= safety_qty AND version > 0)
);
CREATE INDEX idx_inv_stock_scope ON inv_stock(project_id, warehouse_code, enabled);

CREATE TABLE inv_grant (
    grant_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    warehouse_code VARCHAR(32) NOT NULL,
    role_name VARCHAR(32) NOT NULL,
    active BOOLEAN NOT NULL,
    auth_version BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_inv_grant UNIQUE (project_id, user_id, warehouse_code, role_name),
    CONSTRAINT ck_inv_grant_role CHECK (role_name IN ('stock_planner', 'stock_viewer')),
    CONSTRAINT ck_inv_grant_version CHECK (auth_version > 0)
);
CREATE INDEX idx_inv_grant_user ON inv_grant(project_id, user_id, active);
