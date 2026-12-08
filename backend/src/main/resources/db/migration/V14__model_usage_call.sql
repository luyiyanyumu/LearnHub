-- Historical daily aggregates contain no individual request IDs or timestamps.
CREATE TABLE IF NOT EXISTS model_usage_call (
    id BIGINT NOT NULL AUTO_INCREMENT,
    occurred_at DATETIME(6) NOT NULL COMMENT '北京时间',
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_label VARCHAR(128) NOT NULL,
    operation_name VARCHAR(128) NOT NULL,
    profile_name VARCHAR(128) NOT NULL,
    model_name VARCHAR(255) NOT NULL,
    prompt_tokens BIGINT NULL,
    completion_tokens BIGINT NULL,
    total_tokens BIGINT NULL,
    cost_cny DECIMAL(30,8) NULL,
    unpriced_deepseek BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (id),
    KEY idx_usage_call_time (occurred_at),
    KEY idx_usage_call_operation (operation_id, id),
    KEY idx_usage_call_dimensions (operation_name, model_name, profile_name, occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型调用用量明细';
