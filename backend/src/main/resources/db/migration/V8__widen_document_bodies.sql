-- Store a fully extracted document and its optional training snapshot without the MEDIUMTEXT ceiling.
SET @learnhub_file_body_needs_longtext := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'file_info' AND COLUMN_NAME = 'text_content'
    AND DATA_TYPE IN ('tinytext', 'text', 'mediumtext'));
SET @learnhub_ddl := IF(@learnhub_file_body_needs_longtext > 0,
  'ALTER TABLE file_info MODIFY COLUMN text_content LONGTEXT NULL COMMENT ''抽取出的正文（文本/PDF/Office）''', 'DO 0');
PREPARE learnhub_stmt FROM @learnhub_ddl;
EXECUTE learnhub_stmt;
DEALLOCATE PREPARE learnhub_stmt;

SET @learnhub_outbox_body_needs_longtext := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_model_outbox' AND COLUMN_NAME = 'text_content'
    AND DATA_TYPE IN ('tinytext', 'text', 'mediumtext'));
SET @learnhub_ddl := IF(@learnhub_outbox_body_needs_longtext > 0,
  'ALTER TABLE knowledge_model_outbox MODIFY COLUMN text_content LONGTEXT NOT NULL', 'DO 0');
PREPARE learnhub_stmt FROM @learnhub_ddl;
EXECUTE learnhub_stmt;
DEALLOCATE PREPARE learnhub_stmt;
