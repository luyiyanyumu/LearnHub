package org.dyh.learnhub.config;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import org.mybatis.spring.annotation.MapperScan;
import org.dyh.learnhub.ai.ModelUsageRun;
import org.dyh.learnhub.dto.FolderMoveRequest;
import org.dyh.learnhub.dto.FolderRequest;
import org.dyh.learnhub.mapper.ContentFolderMapper;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.dyh.learnhub.mapper.NoteMapper;
import org.dyh.learnhub.service.FolderService;
import org.dyh.learnhub.service.EntityLinker;
import org.dyh.learnhub.service.ModelUsageService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real MySQL migration tests. Only disposable databases in a dedicated container
 * are accessed; no application.yml database URL or existing LearnHub data is used.
 */
@EnabledIfEnvironmentVariable(named = "LEARNHUB_MIGRATION_TESTS", matches = "true")
class DatabaseMigrationTest {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(
            DockerImageName.parse(System.getenv().getOrDefault("LEARNHUB_MIGRATION_TEST_IMAGE", "mysql:8.4"))
                    .asCompatibleSubstituteFor("mysql"))
            .withDatabaseName("migration_test")
            .withUsername("migration_test")
            .withPassword("migration-test-password");
    private static final List<String> CREATED = new ArrayList<>();

    @BeforeAll
    static void startDisposableMySql() {
        MYSQL.start();
    }

    @AfterAll
    static void removeOnlyDisposableDatabases() {
        try {
            JdbcTemplate admin = jdbc(MYSQL.getJdbcUrl());
            for (String database : CREATED) {
                admin.execute("DROP DATABASE `" + database + "`");
            }
        } finally {
            MYSQL.stop();
        }
    }

    private static String emptyDatabase() {
        String database = "learnhub_migration_" + UUID.randomUUID().toString().replace("-", "");
        jdbc(MYSQL.getJdbcUrl()).execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        CREATED.add(database);
        return MYSQL.getJdbcUrl().replace("/migration_test", "/" + database);
    }

    private static JdbcTemplate jdbc(String url) {
        return new JdbcTemplate(new DriverManagerDataSource(url, "root", MYSQL.getPassword()));
    }

    private static ApplicationContextRunner application(String url, String... properties) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                        FlywayAutoConfiguration.class, SqlInitializationAutoConfiguration.class))
                .withUserConfiguration(DatabaseMigrationConfiguration.class)
                .withInitializer(context -> {
                    try {
                        for (var source : new YamlPropertySourceLoader().load("application",
                                new ClassPathResource("application.yml"))) {
                            context.getEnvironment().getPropertySources().addLast(source);
                        }
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })
                .withPropertyValues("spring.datasource.url=" + url, "spring.datasource.username=root",
                        "spring.datasource.password=" + MYSQL.getPassword())
                .withPropertyValues(properties);
    }

    private static void migrate(String url) {
        application(url).run(context -> assertThat(context).hasNotFailed().hasSingleBean(Flyway.class));
    }

    private static List<Map<String, Object>> structure(String url) {
        return jdbc(url).queryForList("""
                SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA
                FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME != 'flyway_schema_history'
                ORDER BY TABLE_NAME, COLUMN_NAME
                """);
    }

    private static List<Map<String, Object>> indexes(String url) {
        return jdbc(url).queryForList("""
                SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME != 'flyway_schema_history'
                ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX
                """);
    }

    private static void assertEveryPersistentEntityColumnExists(String url) throws Exception {
        JdbcTemplate db = jdbc(url);
        try (var sources = Files.list(Path.of("src/main/java/org/dyh/learnhub/entity"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                Class<?> entity = Class.forName("org.dyh.learnhub.entity."
                        + source.getFileName().toString().replace(".java", ""));
                TableName annotation = entity.getAnnotation(TableName.class);
                String table = annotation == null ? snake(entity.getSimpleName()) : annotation.value();
                List<String> actual = db.queryForList("SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?", String.class, table);
                assertThat(actual).as("table for %s", entity.getSimpleName()).isNotEmpty();
                for (var field : entity.getDeclaredFields()) {
                    TableField mapped = field.getAnnotation(TableField.class);
                    if (Modifier.isStatic(field.getModifiers()) || (mapped != null && !mapped.exist())) {
                        continue;
                    }
                    TableId id = field.getAnnotation(TableId.class);
                    String column = mapped != null && !mapped.value().isEmpty() ? mapped.value()
                            : id != null && !id.value().isEmpty() ? id.value() : snake(field.getName());
                    assertThat(actual).as("%s.%s", table, column).contains(column);
                }
            }
        }
    }

    private static String snake(String camel) {
        return camel.replaceAll("(?<=[a-z0-9])([A-Z])", "_$1").toLowerCase(Locale.ROOT);
    }

    @Test
    void freshDatabaseHasAllTablesIndexesAndSeedsExactlyOnce() throws Exception {
        String url = emptyDatabase();
        migrate(url);
        JdbcTemplate db = jdbc(url);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()",
                Integer.class)).isEqualTo(33); // 32 application tables and Flyway history
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15");
        assertThat(cloudOcrRoute(db)).isEmpty();
        assertThat(db.queryForObject("SELECT DATA_TYPE FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_chunk' AND COLUMN_NAME = 'chunk_text'", String.class))
                .isEqualTo("mediumtext");
        assertThat(db.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kg_node' AND COLUMN_NAME = 'norm'", String.class))
                .isEqualTo("utf8mb4_bin");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM note", Integer.class)).isEqualTo(2);
        assertEveryPersistentEntityColumnExists(url);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS "
                + "WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'fk_wiki_dependency_page'",
                Integer.class)).isEqualTo(1);

        db.update("DELETE FROM note_tag");
        db.update("DELETE FROM note");
        insertOcrMigrationProfile(db, "first-chat", "chat", "https://api.deepseek.com", "synthetic-key");
        migrate(url);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM note", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM flyway_schema_history", Integer.class)).isEqualTo(15);
        assertThat(cloudOcrRoute(db)).isEmpty();
    }

    @Test
    void legacyDatabaseIsBaselinedAtZeroAndUpgradesToTheSameStructureWithoutLosingContent() throws Exception {
        String freshUrl = emptyDatabase();
        migrate(freshUrl);
        String url = emptyDatabase();
        try (Connection connection = jdbc(url).getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/legacy/learnhub_before_flyway.sql"));
        }
        migrate(url);
        JdbcTemplate db = jdbc(url);
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15");
        assertThat(structure(url)).containsExactlyElementsOf(structure(freshUrl));
        assertThat(indexes(url)).containsExactlyElementsOf(indexes(freshUrl));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM note", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT content FROM note WHERE id = 9001", String.class)).isEqualTo("# 用户自己的正文");
        assertThat(db.queryForObject("SELECT api_key FROM model_profile WHERE id = 'keep-profile'", String.class))
                .isEqualTo("synthetic-test-key");
        assertThat(db.queryForObject("SELECT setting_value FROM app_setting WHERE setting_key = 'custom.setting'", String.class))
                .isEqualTo("keep-me");
        assertThat(db.queryForObject("SELECT content_md FROM wiki_page WHERE id = 9001", String.class)).isEqualTo("用户 Wiki 正文");
        assertThat(db.queryForObject("SELECT text_status FROM file_info WHERE id = 9001", String.class)).isEqualTo("pending");
        assertThat(db.queryForObject("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rag_eval' AND COLUMN_NAME = 'note'", Integer.class))
                .isEqualTo(1000);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM learning_activity WHERE source_type = 'note' AND source_id = 9001",
                Integer.class)).isEqualTo(2);
        migrate(url);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM note", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM flyway_schema_history", Integer.class)).isEqualTo(16);
    }

    @Test
    void versionTwoUpgradePreservesProfilesContentAndVectorsUntilExplicitRebuild() {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=2")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(Flyway.class));
        JdbcTemplate db = jdbc(url);
        db.update("INSERT INTO model_profile (id, name, provider, base_url, api_key, model) "
                + "VALUES ('old-chat', '原有档案', 'custom', 'http://127.0.0.1:9/v1', 'synthetic-key', 'chat-model')");
        db.update("INSERT INTO note (id, title, content) VALUES (92001, '保留笔记', '用户原有正文')");
        byte[] oldVector = new byte[] {0, 0, (byte) 128, 63, 0, 0, 0, 64};
        db.update("INSERT INTO kb_chunk (source_type, source_id, seq, chunk_text, vec, dim, model) "
                + "VALUES ('note', 92001, 0, '原有分块', ?, 2, 'old-embed')", oldVector);
        db.update("INSERT INTO kb_index_state (id, source_type, source_id, content_hash, chunks) "
                + "VALUES ('note:92001', 'note', 92001, 'original-content-hash', 1)");
        db.update("INSERT INTO kg_node (id, name, norm, embedding) "
                + "VALUES ('e-old', '原有实体', '原有实体', ?)", oldVector);

        migrate(url);
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15");
        assertThat(db.queryForObject("SELECT purpose FROM model_profile WHERE id = 'old-chat'", String.class))
                .isEqualTo("chat");
        assertThat(db.queryForObject("SELECT api_key FROM model_profile WHERE id = 'old-chat'", String.class))
                .isEqualTo("synthetic-key");
        assertThat(db.queryForObject("SELECT json_prefill FROM model_profile WHERE id = 'old-chat'", Boolean.class))
                .isNull();
        assertThat(db.queryForObject("SELECT content FROM note WHERE id = 92001", String.class))
                .isEqualTo("用户原有正文");
        assertThat(db.queryForObject("SELECT vec FROM kb_chunk WHERE source_id = 92001", byte[].class))
                .containsExactly(oldVector);
        assertThat(db.queryForObject("SELECT embedding FROM kg_node WHERE id = 'e-old'", byte[].class))
                .containsExactly(oldVector);
        assertThat(db.queryForObject("SELECT embedding_space FROM kb_chunk WHERE source_id = 92001", String.class))
                .isNull();
        assertThat(db.queryForObject("SELECT embedding_space FROM kb_index_state WHERE id = 'note:92001'", String.class))
                .isNull();
        assertThat(db.queryForObject("SELECT embedding_space FROM kg_node WHERE id = 'e-old'", String.class))
                .isNull();
        assertThat(db.queryForObject("SELECT content_hash FROM kb_index_state WHERE id = 'note:92001'", String.class))
                .isEqualTo("original-content-hash");
        migrate(url);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM flyway_schema_history", Integer.class)).isEqualTo(15);
    }

    @Test
    void versionThreeUpgradeAddsUnfiledFoldersWithoutChangingExistingNotesFilesOrCategories() {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=3").run(context -> assertThat(context).hasNotFailed());
        JdbcTemplate db = jdbc(url);
        db.update("INSERT INTO category (id, name) VALUES (93000, '原有知识分类')");
        db.update("INSERT INTO note (id, title, content, category_id) VALUES (93001, '旧笔记', '保留原文与公式', 93000)");
        db.update("INSERT INTO file_info (id, origin_name, store_name, size, category_id, summary, text_content, text_status) "
                + "VALUES (93001, '旧论文.pdf', 'original-random-name.pdf', 1024, 93000, '说明', '抽取正文', 'ok')");
        migrate(url);
        assertThat(db.queryForObject("SELECT folder_id FROM note WHERE id=93001", Long.class)).isNull();
        assertThat(db.queryForObject("SELECT folder_id FROM file_info WHERE id=93001", Long.class)).isNull();
        assertThat(db.queryForObject("SELECT content FROM note WHERE id=93001", String.class)).isEqualTo("保留原文与公式");
        assertThat(db.queryForObject("SELECT category_id FROM note WHERE id=93001", Long.class)).isEqualTo(93000);
        assertThat(db.queryForObject("SELECT store_name FROM file_info WHERE id=93001", String.class)).isEqualTo("original-random-name.pdf");
        assertThat(db.queryForObject("SELECT text_content FROM file_info WHERE id=93001", String.class)).isEqualTo("抽取正文");
        assertThat(db.queryForObject("SELECT category_id FROM file_info WHERE id=93001", Long.class)).isEqualTo(93000);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM content_folder", Integer.class)).isZero();
    }

    @Test
    void schemaSqlAdoptionPreservesExistingFoldersAndItemLocations() throws Exception {
        String url = emptyDatabase();
        JdbcTemplate db = jdbc(url);
        try (Connection connection = db.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("schema.sql"));
        }
        assertThat(db.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kg_node' AND COLUMN_NAME = 'norm'", String.class))
                .isEqualTo("utf8mb4_bin");
        db.update("INSERT INTO content_folder (id, kind, name, parent_id) VALUES (96001, 'note', '已收纳', 0), (96002, 'file', '资料', 0)");
        db.update("INSERT INTO note (id, title, content, folder_id) VALUES (96001, '保留笔记', '正文', 96001)");
        db.update("INSERT INTO file_info (id, origin_name, store_name, folder_id) VALUES (96001, 'demo.md', 'kept.md', 96002)");
        migrate(url);
        assertThat(db.queryForObject("SELECT folder_id FROM note WHERE id=96001", Long.class)).isEqualTo(96001);
        assertThat(db.queryForObject("SELECT folder_id FROM file_info WHERE id=96001", Long.class)).isEqualTo(96002);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM content_folder", Integer.class)).isEqualTo(2);
        assertThat(db.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15");
        migrate(url);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM content_folder", Integer.class)).isEqualTo(2);
    }

    @Test
    void versionFiveUpgradePreservesGraphAndPartialProgressWhileKeepingDistinctNormalizedNamesSeparate() throws Exception {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=5").run(context -> assertThat(context).hasNotFailed());
        JdbcTemplate db = jdbc(url);
        String firstName = "SyntheticCafe";
        String secondName = "SyntheticCafé";
        String firstNorm = EntityLinker.normalize(firstName);
        String secondNorm = EntityLinker.normalize(secondName);
        String firstId = EntityLinker.id(firstName);
        String secondId = EntityLinker.id(secondName);
        String targetId = EntityLinker.id("SyntheticTarget");
        assertThat(secondNorm).isNotEqualTo(firstNorm);
        assertThat(secondId).isNotEqualTo(firstId);
        byte[] oldVector = new byte[] {0, 0, (byte) 128, 63};
        db.update("INSERT INTO kg_node (id, name, norm, aliases, brief, wiki_key, source_count, embedding, "
                        + "embedding_space, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 7, ?, "
                        + "'synthetic-space', '2025-01-01 10:00:00', '2025-01-02 10:00:00')",
                firstId, firstName, firstNorm, "SyntheticAlias", "合成节点说明", "entity:synthetic", oldVector);
        db.update("INSERT INTO kg_node (id, name, norm) VALUES (?, ?, ?)",
                targetId, "SyntheticTarget", EntityLinker.normalize("SyntheticTarget"));
        db.update("INSERT INTO kg_relation (head_id, relation, tail_id, evidence, sources, weight, origin, model) "
                        + "VALUES (?, 'part_of', ?, '合成的手工证据。', '笔记#99001', 0.75, 'manual', 'synthetic-model')",
                firstId, targetId);
        String progressKey = "internal.kg_maintenance.v1.source.资料.99001";
        String progress = "{\"version\":1,\"fingerprint\":\"synthetic-revision\",\"nextBatch\":2,"
                + "\"model\":\"synthetic-model\",\"triples\":[]}";
        db.update("INSERT INTO app_setting (setting_key, setting_value) VALUES (?, ?)", progressKey, progress);
        String nodeSnapshot = "SELECT id, name, norm, type, aliases, brief, wiki_key, source_count, "
                + "HEX(embedding) AS vector_hex, embedding_space, created_at, updated_at FROM kg_node ORDER BY id";
        var nodesBefore = db.queryForList(nodeSnapshot);
        var edgesBefore = db.queryForList("SELECT * FROM kg_relation ORDER BY id");

        // A different Java identity was rejected by the old accent-insensitive database key.
        assertThatThrownBy(() -> db.update("INSERT INTO kg_node (id, name, norm) VALUES (?, ?, ?)",
                secondId, secondName, secondNorm)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        migrate(url);
        assertThat(db.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kg_node' AND COLUMN_NAME = 'norm'", String.class))
                .isEqualTo("utf8mb4_bin");
        assertThat(db.queryForList(nodeSnapshot)).containsExactlyElementsOf(nodesBefore);
        assertThat(db.queryForList("SELECT * FROM kg_relation ORDER BY id")).containsExactlyElementsOf(edgesBefore);
        assertThat(db.queryForObject("SELECT setting_value FROM app_setting WHERE setting_key = ?", String.class, progressKey))
                .isEqualTo(progress);

        db.update("INSERT INTO kg_node (id, name, norm) VALUES (?, ?, ?)", secondId, secondName, secondNorm);
        assertThat(db.queryForObject("SELECT id FROM kg_node WHERE norm = ?", String.class, firstNorm)).isEqualTo(firstId);
        assertThat(db.queryForObject("SELECT id FROM kg_node WHERE norm = ?", String.class, secondNorm)).isEqualTo(secondId);
        assertThatThrownBy(() -> db.update("INSERT INTO kg_node (id, name, norm) VALUES ('e-duplicate', ?, ?)",
                secondName, secondNorm)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        var upgradedNodes = db.queryForList(nodeSnapshot);
        // Both the migration SQL itself and subsequent application startup can be repeated safely.
        try (Connection connection = db.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V6__exact_knowledge_graph_identity.sql"));
        }
        migrate(url);
        assertThat(db.queryForList(nodeSnapshot)).containsExactlyElementsOf(upgradedNodes);
        assertThat(db.queryForList("SELECT * FROM kg_relation ORDER BY id")).containsExactlyElementsOf(edgesBefore);
        assertThat(db.queryForObject("SELECT setting_value FROM app_setting WHERE setting_key = ?", String.class, progressKey))
                .isEqualTo(progress);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version='6'", Integer.class)).isEqualTo(1);
    }

    @Test
    void versionSixUpgradePreservesExistingVectorsAndStoresAtomicCodeLargerThanTextLimit() throws Exception {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=6").run(context -> assertThat(context).hasNotFailed());
        JdbcTemplate db = jdbc(url);
        assertThat(db.queryForObject("SELECT DATA_TYPE FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_chunk' AND COLUMN_NAME = 'chunk_text'", String.class))
                .isEqualTo("text");
        String original = "```java\nfinal class SyntheticOriginal {}\n```";
        byte[] vector = new byte[] {0, 0, (byte) 128, 63, 0, 0, 0, 64};
        db.update("INSERT INTO kb_chunk (source_type, source_id, seq, title, heading, chunk_text, char_len, vec, dim, model, embedding_space) "
                        + "VALUES ('file', 97001, 0, '合成原有资料', '完整代码', ?, ?, ?, 2, 'synthetic-embed', 'synthetic-space')",
                original, original.length(), vector);
        db.update("INSERT INTO kb_index_state (id, source_type, source_id, content_hash, embedding_space, chunks) "
                + "VALUES ('file:97001', 'file', 97001, 'preserve-synthetic-hash', 'synthetic-space', 1)");
        var before = db.queryForList("SELECT id, source_type, source_id, seq, title, heading, chunk_text, char_len, "
                + "HEX(vec) AS vector_hex, dim, model, embedding_space, created_at, updated_at FROM kb_chunk WHERE source_id=97001");
        var stateBefore = db.queryForList("SELECT * FROM kb_index_state WHERE id='file:97001'");

        migrate(url);
        assertThat(db.queryForObject("SELECT DATA_TYPE FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_chunk' AND COLUMN_NAME = 'chunk_text'", String.class))
                .isEqualTo("mediumtext");
        assertThat(db.queryForList("SELECT id, source_type, source_id, seq, title, heading, chunk_text, char_len, "
                + "HEX(vec) AS vector_hex, dim, model, embedding_space, created_at, updated_at FROM kb_chunk WHERE source_id=97001"))
                .containsExactlyElementsOf(before);
        assertThat(db.queryForList("SELECT * FROM kb_index_state WHERE id='file:97001'"))
                .containsExactlyElementsOf(stateBefore);

        String longCode = "```java\nfinal class SyntheticLargeExample {\n"
                + "    // 合成注释：用于验证知识库结构块完整存储。\n".repeat(3000) + "}\n```";
        assertThat(longCode.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(65_535);
        db.update("INSERT INTO kb_chunk (source_type, source_id, seq, title, heading, chunk_text, char_len, vec, dim, model, embedding_space) "
                        + "VALUES ('file', 97002, 0, '合成长代码资料', '完整代码', ?, ?, ?, 2, 'synthetic-embed', 'synthetic-space')",
                longCode, longCode.length(), vector);
        assertThat(db.queryForObject("SELECT chunk_text FROM kb_chunk WHERE source_id=97002", String.class)).isEqualTo(longCode);
        assertThat(db.queryForObject("SELECT OCTET_LENGTH(chunk_text) FROM kb_chunk WHERE source_id=97002", Integer.class))
                .isEqualTo(longCode.getBytes(StandardCharsets.UTF_8).length);
        try (Connection connection = db.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection,
                    new ClassPathResource("db/migration/V7__preserve_atomic_knowledge_chunks.sql"));
        }
        migrate(url);
        assertThat(db.queryForObject("SELECT chunk_text FROM kb_chunk WHERE source_id=97002", String.class)).isEqualTo(longCode);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version='7'", Integer.class)).isEqualTo(1);
    }

    @Test
    void versionSevenUpgradePreservesBodiesAndAcceptsDocumentsBeyondMediumtext() {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=7").run(context -> assertThat(context).hasNotFailed());
        JdbcTemplate db = jdbc(url);
        db.update("INSERT INTO file_info (id, origin_name, store_name, text_content) VALUES (98001, 'Synthetic', 'synthetic.pdf', 'prior body')");
        db.update("INSERT INTO knowledge_model_outbox (file_id, title, revision, text_content) VALUES (98001, 'Synthetic', REPEAT('a', 64), 'prior training body')");

        migrate(url);

        assertThat(db.queryForObject("SELECT text_content FROM file_info WHERE id=98001", String.class)).isEqualTo("prior body");
        assertThat(db.queryForObject("SELECT text_content FROM knowledge_model_outbox WHERE file_id=98001", String.class)).isEqualTo("prior training body");
        assertThat(db.queryForList("SELECT DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME IN ('file_info', 'knowledge_model_outbox') AND COLUMN_NAME = 'text_content'", String.class))
                .containsExactlyInAnyOrder("longtext", "longtext");
        db.execute("SET GLOBAL max_allowed_packet=67108864");
        db.update("UPDATE file_info SET text_content=CONCAT(REPEAT('x', 16777216), 'tail') WHERE id=98001");
        db.update("UPDATE knowledge_model_outbox SET text_content=(SELECT text_content FROM file_info WHERE id=98001) WHERE file_id=98001");
        assertThat(db.queryForObject("SELECT OCTET_LENGTH(text_content) FROM knowledge_model_outbox WHERE file_id=98001", Long.class))
                .isEqualTo(16777220L);
        assertThat(db.queryForObject("SELECT RIGHT(text_content, 4) FROM file_info WHERE id=98001", String.class)).isEqualTo("tail");
    }

    @Test
    void versionEightUpgradeKeepsLegacyCloudOcrOnlyForEligibleOfficialChatProfiles() throws Exception {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=8").run(context -> assertThat(context).hasNotFailed());
        JdbcTemplate db = jdbc(url);
        var migration = new ClassPathResource("db/migration/V9__preserve_legacy_cloud_ocr_route.sql");
        insertOcrMigrationProfile(db, "gateway", "chat", "https://api.deepseek.com.example.test", "synthetic-key");
        insertOcrMigrationProfile(db, "no-key", "chat", "https://api.deepseek.com", " ");
        insertOcrMigrationProfile(db, "vector", "embedding", "https://api.deepseek.com", "synthetic-key");
        try (Connection connection = db.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, migration);
        }
        assertThat(cloudOcrRoute(db)).isEmpty();

        insertOcrMigrationProfile(db, "official", "chat", "https://api.deepseek.com:443/v1", "synthetic-official-key");
        migrate(url);
        assertThat(cloudOcrRoute(db)).containsExactly("builtin");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM model_profile", Integer.class)).isEqualTo(4);
        assertThat(db.queryForObject("SELECT api_key FROM model_profile WHERE id = 'official'", String.class))
                .isEqualTo("synthetic-official-key");

        for (String selection : List.of("disabled", "custom-ocr")) {
            db.update("UPDATE app_setting SET setting_value = ? WHERE setting_key = 'ai.model_for_ocr_cloud'", selection);
            try (Connection connection = db.getDataSource().getConnection()) {
                ScriptUtils.executeSqlScript(connection, migration);
            }
            assertThat(cloudOcrRoute(db)).containsExactly(selection);
        }
    }

    private static List<String> cloudOcrRoute(JdbcTemplate db) {
        return db.queryForList("SELECT setting_value FROM app_setting WHERE setting_key = 'ai.model_for_ocr_cloud'", String.class);
    }

    private static void insertOcrMigrationProfile(JdbcTemplate db, String id, String purpose, String url, String key) {
        db.update("INSERT INTO model_profile (id, name, purpose, base_url, api_key, model) VALUES (?, ?, ?, ?, ?, 'synthetic')",
                id, id, purpose, url, key);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @MapperScan("org.dyh.learnhub.mapper")
    static class FolderTestConfiguration {
        @Bean FolderService folderService(ContentFolderMapper folders, NoteMapper notes, FileInfoMapper files) {
            return new FolderService(folders, notes, files);
        }
    }

    private static ApplicationContextRunner folderApplication(String url) {
        return application(url)
                .withConfiguration(AutoConfigurations.of(MybatisPlusAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class))
                .withUserConfiguration(FolderTestConfiguration.class);
    }

    @Test
    void folderTransactionsValidateWholeBatchesAndDeletingLeavesPreservesContent() {
        String url = emptyDatabase();
        folderApplication(url).run(context -> {
            assertThat(context).hasNotFailed();
            var service = context.getBean(FolderService.class);
            JdbcTemplate db = jdbc(url);
            db.update("INSERT INTO note (id, title, content) VALUES (94001, 'A', '正文 A'), (94002, 'B', '正文 B')");
            db.update("UPDATE note SET updated_at='2024-01-01 10:00:00' WHERE id IN (94001, 94002)");
            db.update("INSERT INTO file_info (id, origin_name, store_name) VALUES (94001, 'demo.pdf', 'preserve-random.pdf')");
            var parent = service.create(new FolderRequest("note", "笔记根", null));
            var leaf = service.create(new FolderRequest("note", "子目录", parent.id()));
            var fileFolder = service.create(new FolderRequest("file", "论文", null));
            assertThatThrownBy(() -> service.moveItems(new FolderMoveRequest("note", List.of(94001L, 999999L), leaf.id())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(db.queryForObject("SELECT folder_id FROM note WHERE id=94001", Long.class)).isNull();
            assertThatThrownBy(() -> service.moveItems(new FolderMoveRequest("note", List.of(94001L), fileFolder.id())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(service.moveItems(new FolderMoveRequest("note", List.of(94002L, 94001L), leaf.id()))).isEqualTo(2);
            assertThat(db.queryForObject("SELECT DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') FROM note WHERE id=94001", String.class))
                    .isEqualTo("2024-01-01 10:00:00");
            assertThat(service.list("note").stream().filter(folder -> folder.id().equals(leaf.id())).findFirst().orElseThrow().itemCount())
                    .isEqualTo(2);
            assertThatThrownBy(() -> service.delete(parent.id())).isInstanceOf(IllegalArgumentException.class);
            assertThat(service.delete(leaf.id())).isEqualTo(2);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM note WHERE id IN (94001, 94002) AND folder_id IS NULL", Integer.class)).isEqualTo(2);
            assertThat(db.queryForObject("SELECT content FROM note WHERE id=94001", String.class)).isEqualTo("正文 A");
            assertThat(db.queryForObject("SELECT DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') FROM note WHERE id=94001", String.class))
                    .isEqualTo("2024-01-01 10:00:00");
            service.moveItems(new FolderMoveRequest("file", List.of(94001L), fileFolder.id()));
            var file = context.getBean(FileInfoMapper.class).selectById(94001L);
            // 模拟读取旧快照后并发移动：普通元数据保存必须忽略旧目录值。
            file.setFolderId(999999L); file.setSummary("新的说明");
            context.getBean(FileInfoMapper.class).updateById(file);
            assertThat(db.queryForObject("SELECT folder_id FROM file_info WHERE id=94001", Long.class)).isEqualTo(fileFolder.id());
            assertThat(service.delete(fileFolder.id())).isEqualTo(1);
            assertThat(db.queryForObject("SELECT store_name FROM file_info WHERE id=94001", String.class)).isEqualTo("preserve-random.pdf");
        });
    }

    @Test
    void concurrentOppositeFolderMovesCannotCreateACycle() {
        String url = emptyDatabase();
        folderApplication(url).run(context -> {
            assertThat(context).hasNotFailed();
            var service = context.getBean(FolderService.class);
            var a = service.create(new FolderRequest("note", "A", null));
            var b = service.create(new FolderRequest("note", "B", null));
            var gate = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var moveA = pool.submit(() -> attemptMove(service, a.id(), b.id(), gate));
                var moveB = pool.submit(() -> attemptMove(service, b.id(), a.id(), gate));
                gate.countDown();
                assertThat(List.of(moveA.get(15, TimeUnit.SECONDS), moveB.get(15, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(true, false);
            }
            var rows = service.list("note");
            assertThat(rows.stream().filter(folder -> folder.parentId() == 0).count()).isEqualTo(1);
        });
    }

    private static boolean attemptMove(FolderService service, Long self, Long parent, CountDownLatch gate) throws Exception {
        gate.await(10, TimeUnit.SECONDS);
        try {
            service.update(self, new FolderRequest(null, null, parent));
            return true;
        } catch (IllegalArgumentException rejectedCycle) {
            return false;
        }
    }

    @Test
    void unrelatedNonEmptyDatabaseFailsBeforeAnySchemaChanges() {
        String url = emptyDatabase();
        JdbcTemplate db = jdbc(url);
        db.execute("CREATE TABLE unrelated (id INT PRIMARY KEY, content TEXT)");
        db.update("INSERT INTO unrelated VALUES (1, 'keep')");
        application(url).run(context -> assertThat(context).hasFailed());
        assertThat(db.queryForList("SHOW TABLES", String.class)).containsExactly("unrelated");
        assertThat(db.queryForObject("SELECT content FROM unrelated WHERE id = 1", String.class)).isEqualTo("keep");
    }

    @Test
    void baselineOneCannotSkipLegacyCompatibilityUpgrade() throws Exception {
        String url = emptyDatabase();
        JdbcTemplate db = jdbc(url);
        try (Connection connection = db.getDataSource().getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/legacy/learnhub_before_flyway.sql"));
        }
        application(url, "spring.flyway.baseline-version=1").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage(
                    "Legacy LearnHub databases must be baselined at version 0 so V1 compatibility upgrades are not skipped.");
        });
        assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME = 'flyway_schema_history'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM note", Integer.class)).isEqualTo(1);
    }

    @Test
    void checksumsAreValidatedAndChangedHistoryBlocksStartup() {
        String url = emptyDatabase();
        migrate(url);
        jdbc(url).update("UPDATE flyway_schema_history SET checksum = checksum + 1 WHERE version = '1'");
        application(url).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void newerDatabaseBlocksOlderApplicationStartup() {
        String url = emptyDatabase();
        migrate(url);
        jdbc(url).update("""
                INSERT INTO flyway_schema_history
                (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
                SELECT MAX(installed_rank) + 1, '999', 'future release', 'SQL', 'V999__future.sql', 1, 'root', 0, true
                FROM flyway_schema_history
                """);
        application(url).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void modelUsageUpgradeCountsConcurrentSamplesAndSurvivesCallerRollback() throws Exception {
        String url = emptyDatabase();
        application(url, "spring.flyway.target=12").run(context -> assertThat(context).hasNotFailed());
        JdbcTemplate db = jdbc(url);
        db.update("""
                INSERT INTO model_usage_daily (usage_date, operation_name, profile_name, model_name,
                    calls, reported_calls, prompt_reported_calls, completion_reported_calls,
                    prompt_tokens, completion_tokens, total_tokens)
                VALUES (?, '合成问答', '合成档案', 'Synthetic-Model', 1, 1, 1, 1, 10, 5, 15)
                """, java.sql.Date.valueOf(LocalDate.now(ZoneId.of("Asia/Shanghai"))));
        migrate(url);
        var transactions = new DataSourceTransactionManager(db.getDataSource());
        var usage = new ModelUsageService(db, transactions);
        var previous = usage.summary(7).overview();
        assertThat(previous.totalTokens()).isEqualTo(15);
        assertThat(previous.pricedCalls()).isZero();
        assertThat(previous.unpricedDeepSeekCalls()).isZero();
        assertThat(usage.calls(7, null, null, null, null, null, null, 20).rows()).isEmpty();
        assertThat(usage.operations(7, null, null, null, null, null, 20).rows()).isEmpty();

        try (var workers = Executors.newFixedThreadPool(4)) {
            var writes = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 12; i++) {
                writes.add(workers.submit(() -> usage.record("合成问答", "合成档案", "Synthetic-Model",
                        4L, 2L, null, true, new BigDecimal("0.00000002"))));
            }
            for (var write : writes) write.get(20, TimeUnit.SECONDS);
        }
        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            usage.record("合成问答", "合成档案", "Synthetic-Model", null, null, 12L, true, null);
            transaction.setRollbackOnly();
        });
        usage.record("合成问答", "合成档案", "synthetic-model", null, null, null);

        var summary = usage.summary(7);
        assertThat(summary.overview()).isEqualTo(new ModelUsageService.Totals(15, 14, 13, 13, 58, 29, 99,
                new BigDecimal("0.00000024"), 12, 1));
        assertThat(summary.rows()).containsExactly(
                new ModelUsageService.Row("合成问答", "Synthetic-Model", "合成档案", 14, 14, 13, 13, 58, 29, 99,
                        new BigDecimal("0.00000024"), 12, 1),
                new ModelUsageService.Row("合成问答", "synthetic-model", "合成档案", 1, 0, 0, 0, 0, 0, 0,
                        new BigDecimal("0.00000000"), 0, 0));
        assertThat(summary.daily().getLast().totals()).isEqualTo(summary.overview());
        var calls = usage.calls(7, null, null, null, null, null, null, 100);
        assertThat(calls.rows()).hasSize(14);
        assertThat(calls.rows()).extracting(ModelUsageService.Call::operationId).doesNotHaveDuplicates();
        assertThat(calls.rows().getFirst().promptTokens()).isNull();
        assertThat(calls.rows().getFirst().costCny()).isNull();
        assertThat(calls.rows().get(1).unpricedDeepSeek()).isTrue();
        assertThat(calls.rows().get(1).totalTokens()).isEqualTo(12L);
        assertThat(calls.rows().get(2).costCny()).isEqualByComparingTo("0.00000002");

        // A rejected detail insert must roll back the daily increment in the same independent transaction.
        db.execute("ALTER TABLE model_usage_call ADD CONSTRAINT chk_test_model CHECK (model_name <> 'rejected')");
        usage.record("合成问答", "合成档案", "rejected", 1L, 2L, 3L);
        assertThat(usage.summary(7).overview()).isEqualTo(summary.overview());
        assertThat(usage.calls(7, null, null, null, null, null, null, 100).rows()).hasSize(14);
    }

    @Test
    void usageOperationFiltersSelectWholeRunsAndPageByStableIds() {
        String url = emptyDatabase();
        migrate(url);
        var db = jdbc(url);
        var usage = new ModelUsageService(db, new DataSourceTransactionManager(db.getDataSource()));
        var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var older = today.minusDays(100);
        var operationId = UUID.randomUUID();
        try (var run = ModelUsageRun.resume(operationId, "合成任务")) {
            usage.record("准备", "另一档案", "应用模型", 5L, 1L, null, true, new BigDecimal("0.10"));
            db.update("UPDATE model_usage_call SET occurred_at = ? WHERE operation_id = ?", older.atTime(23, 59), operationId.toString());
            db.update("UPDATE model_usage_daily SET usage_date = ? WHERE operation_name = '准备'", java.sql.Date.valueOf(older));
            usage.record("抽取", "", "合成模型", 7L, 0L, null, true, BigDecimal.ZERO);
        }
        usage.record("抽取", "", "合成模型", 2L, 0L, null, true, new BigDecimal("0.01"));
        var page = usage.operations(7, today, "抽取", "合成模型", "", null, 1);
        assertThat(page.rows()).singleElement().satisfies(run -> {
            assertThat(run.operationId()).isNotEqualTo(operationId.toString());
            assertThat(run.operationLabel()).isEqualTo("抽取");
            assertThat(run.totals().calls()).isEqualTo(1);
        });
        assertThat(page.nextBeforeId()).isNotNull();
        try (var run = ModelUsageRun.resume(operationId, "合成任务")) {
            usage.record("收尾", "另一档案", "其他模型", null, null, null, true, null);
        }
        var remaining = usage.operations(7, today, "抽取", "合成模型", "", page.nextBeforeId(), 1);
        assertThat(remaining.rows()).singleElement().satisfies(run -> {
            assertThat(run.operationId()).isEqualTo(operationId.toString());
            assertThat(run.operationLabel()).isEqualTo("合成任务");
            assertThat(run.startedAt().toLocalDate()).isEqualTo(older);
            assertThat(run.endedAt().toLocalDate()).isEqualTo(today);
            assertThat(run.endedAt().getOffset().getTotalSeconds()).isEqualTo(8 * 3600);
            assertThat(run.totals()).isEqualTo(new ModelUsageService.Totals(3, 2, 2, 2, 12, 1, 13,
                    new BigDecimal("0.10000000"), 2, 1));
        });
        assertThat(remaining.nextBeforeId()).isNull();
        var children = usage.calls(7, null, null, null, null, operationId, null, 2);
        assertThat(children.rows()).extracting(ModelUsageService.Call::operation).containsExactly("收尾", "抽取");
        assertThat(children.rows().get(1).costCny()).isEqualByComparingTo("0");
        assertThat(children.nextBeforeId()).isNotNull();
        var last = usage.calls(7, null, null, null, null, operationId, children.nextBeforeId(), 2);
        assertThat(last.rows()).singleElement().satisfies(call -> {
            assertThat(call.operation()).isEqualTo("准备");
            assertThat(call.occurredAt().toLocalDate()).isEqualTo(older);
        });
        assertThat(last.nextBeforeId()).isNull();
        assertThat(usage.calls(7, today, null, null, "", null, null, 100).rows()).hasSize(2);
        assertThat(usage.calls(7, today, null, null, null, null, null, 100).rows()).hasSize(3);
    }

    @Test
    void migrationSqlErrorsBlockStartupAndRemainRecordedAsFailures() {
        String url = emptyDatabase();
        application(url, "spring.flyway.locations=classpath:db/migration,classpath:db/intentional-failure")
                .run(context -> assertThat(context).hasFailed());
        assertThat(jdbc(url).queryForObject("SELECT success FROM flyway_schema_history WHERE version = '9999'", Boolean.class))
                .isFalse();
    }
}
