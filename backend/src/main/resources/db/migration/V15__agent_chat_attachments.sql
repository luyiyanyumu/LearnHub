-- Keep prepared attachment text with its user turn in the same atomic insert.
SET @learnhub_column_exists := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_event' AND COLUMN_NAME = 'attachments_json');
SET @learnhub_ddl := IF(@learnhub_column_exists = 0,
  'ALTER TABLE agent_event ADD COLUMN attachments_json MEDIUMTEXT NULL AFTER content', 'DO 0');
PREPARE learnhub_stmt FROM @learnhub_ddl;
EXECUTE learnhub_stmt;
DEALLOCATE PREPARE learnhub_stmt;
