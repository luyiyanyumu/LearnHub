-- NULL preserves existing profiles whose image capability has not been declared.
SET @learnhub_column_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_profile' AND COLUMN_NAME = 'supports_images');
SET @learnhub_ddl := IF(@learnhub_column_exists = 0,
  'ALTER TABLE model_profile ADD COLUMN supports_images TINYINT(1) NULL COMMENT ''支持图片输入；NULL 为未声明'' AFTER model', 'DO 0');
PREPARE learnhub_stmt FROM @learnhub_ddl;
EXECUTE learnhub_stmt;
DEALLOCATE PREPARE learnhub_stmt;
