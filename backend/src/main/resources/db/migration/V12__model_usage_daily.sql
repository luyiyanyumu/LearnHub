CREATE TABLE IF NOT EXISTS model_usage_daily (
    usage_date DATE NOT NULL,
    operation_name VARCHAR(128) NOT NULL,
    profile_name VARCHAR(128) NOT NULL,
    model_name VARCHAR(255) NOT NULL,
    calls BIGINT NOT NULL DEFAULT 0,
    reported_calls BIGINT NOT NULL DEFAULT 0,
    prompt_reported_calls BIGINT NOT NULL DEFAULT 0,
    completion_reported_calls BIGINT NOT NULL DEFAULT 0,
    prompt_tokens BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    total_tokens BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (usage_date, operation_name, profile_name, model_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型用量日汇总';
