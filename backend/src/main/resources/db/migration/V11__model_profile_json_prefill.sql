-- Assistant JSON continuation is optional and off for existing profiles.
SET @learnhub_column_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_profile' AND COLUMN_NAME = 'json_prefill');
SET @learnhub_ddl := IF(@learnhub_column_exists = 0,
  'ALTER TABLE model_profile ADD COLUMN json_prefill TINYINT(1) NULL COMMENT ''原文自动核对助手 JSON 续写兼容'' AFTER supports_images', 'DO 0');
PREPARE learnhub_stmt FROM @learnhub_ddl;
EXECUTE learnhub_stmt;
DEALLOCATE PREPARE learnhub_stmt;
