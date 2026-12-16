package com.security.security.ai.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Configuration
@RequiredArgsConstructor
public class ChatMemoryConfig {

    private static final String SCHEMA_INITIALIZER_BEAN_NAME = "jdbcChatMemoryScriptDatabaseInitializer";

    private static final String CHECK_SEQUENCE_ID_SQL = """
            SELECT to_regclass('spring_ai_chat_memory') IS NOT NULL AS table_exists,
                   EXISTS (
                       SELECT 1
                       FROM pg_attribute
                       WHERE attrelid = to_regclass('spring_ai_chat_memory')
                         AND attname = 'sequence_id'
                         AND NOT attisdropped
                   ) AS has_sequence_id
            """;

    private static final String ADD_SEQUENCE_ID_SQL =
            "ALTER TABLE spring_ai_chat_memory ADD COLUMN IF NOT EXISTS sequence_id BIGINT";

    private static final String BACKFILL_SEQUENCE_ID_SQL = """
            WITH numbered AS (
                SELECT ctid,
                       ROW_NUMBER() OVER (
                           PARTITION BY conversation_id
                           ORDER BY "timestamp" ASC, ctid ASC
                       ) - 1 AS seq
                FROM spring_ai_chat_memory
            )
            UPDATE spring_ai_chat_memory t
            SET sequence_id = n.seq
            FROM numbered n
            WHERE t.ctid = n.ctid
              AND t.sequence_id IS NULL
            """;

    private static final String SET_SEQUENCE_ID_NOT_NULL_SQL =
            "ALTER TABLE spring_ai_chat_memory ALTER COLUMN sequence_id SET NOT NULL";

    private static final String CREATE_SEQUENCE_ID_INDEX_SQL =
            "CREATE INDEX IF NOT EXISTS SPRING_AI_CHAT_MEMORY_CONVERSATION_ID_SEQUENCE_ID_IDX "
                    + "ON SPRING_AI_CHAT_MEMORY(conversation_id, sequence_id)";

    @Bean
    public ChatMemory chatMemory(ChatMemoryRepository repository) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(repository)
                .maxMessages(20)
                .build();
    }

    /**
     * Ensures pre-existing Spring AI 1.x {@code SPRING_AI_CHAT_MEMORY} PostgreSQL tables
     * receive and backfill the {@code sequence_id} column introduced in Spring AI 2.1.0
     * before {@code JdbcChatMemoryRepositorySchemaInitializer} creates indexes or queries run.
     */
    @Bean
    static BeanPostProcessor springAiChatMemorySchemaMigrationPostProcessor(BeanFactory beanFactory) {
        return new BeanPostProcessor() {
            private final AtomicBoolean migrated = new AtomicBoolean(false);

            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
                if (isChatMemoryDatabaseBean(bean, beanName) && migrated.compareAndSet(false, true)) {
                    DataSource dataSource = beanFactory.getBeanProvider(DataSource.class).getIfAvailable();
                    migrateLegacyPostgresChatMemorySchema(dataSource);
                }
                return bean;
            }
        };
    }

    private static boolean isChatMemoryDatabaseBean(Object bean, String beanName) {
        return SCHEMA_INITIALIZER_BEAN_NAME.equals(beanName) || bean instanceof JdbcChatMemoryRepository;
    }

    static void migrateLegacyPostgresChatMemorySchema(DataSource dataSource) {
        if (dataSource == null) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            if (!isPostgresConnection(conn)) {
                return;
            }
            if (!needsSequenceIdMigration(conn)) {
                return;
            }
            applySequenceIdMigration(conn);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to migrate legacy SPRING_AI_CHAT_MEMORY table to Spring AI 2.1.0 schema", e);
        }
    }

    private static boolean isPostgresConnection(Connection conn) throws SQLException {
        if (conn == null) {
            return false;
        }
        DatabaseMetaData metaData = conn.getMetaData();
        String product = metaData != null ? metaData.getDatabaseProductName() : null;
        return product != null && product.toLowerCase(Locale.ROOT).contains("postgres");
    }

    private static boolean needsSequenceIdMigration(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(CHECK_SEQUENCE_ID_SQL)) {
            if (rs == null || !rs.next()) {
                return false;
            }
            boolean tableExists = rs.getBoolean("table_exists");
            boolean hasSequenceId = rs.getBoolean("has_sequence_id");
            return tableExists && !hasSequenceId;
        }
    }

    private static void applySequenceIdMigration(Connection conn) throws SQLException {
        boolean previousAutoCommit = conn.getAutoCommit();
        if (previousAutoCommit) {
            conn.setAutoCommit(false);
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(ADD_SEQUENCE_ID_SQL);
            int updatedRows = stmt.executeUpdate(BACKFILL_SEQUENCE_ID_SQL);
            stmt.execute(SET_SEQUENCE_ID_NOT_NULL_SQL);
            stmt.execute(CREATE_SEQUENCE_ID_INDEX_SQL);
            if (previousAutoCommit) {
                conn.commit();
            }
            log.info("[ChatMemoryConfig] Migrated legacy SPRING_AI_CHAT_MEMORY table: added sequence_id and backfilled {} rows",
                    updatedRows);
        } catch (SQLException ex) {
            if (previousAutoCommit) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
            }
            throw ex;
        } finally {
            if (previousAutoCommit) {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {
                    // Best-effort reset before pool return
                }
            }
        }
    }
}
