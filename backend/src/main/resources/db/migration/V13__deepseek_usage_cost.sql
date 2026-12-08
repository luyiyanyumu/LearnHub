-- Keep existing Token counters. Costs begin with calls whose billing inputs are captured.
SET @learnhub_cost_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_usage_daily' AND COLUMN_NAME = 'cost_cny');
SET @learnhub_ddl := IF(@learnhub_cost_exists = 0,
    'ALTER TABLE model_usage_daily ADD COLUMN cost_cny DECIMAL(30,8) NOT NULL DEFAULT 0, ADD COLUMN priced_calls BIGINT NOT NULL DEFAULT 0, ADD COLUMN unpriced_deepseek_calls BIGINT NOT NULL DEFAULT 0',
    'DO 0');
PREPARE learnhub_stmt FROM @learnhub_ddl;
EXECUTE learnhub_stmt;
DEALLOCATE PREPARE learnhub_stmt;
