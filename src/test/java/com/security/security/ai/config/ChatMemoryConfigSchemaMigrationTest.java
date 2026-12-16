package com.security.security.ai.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChatMemoryConfig Legacy Spring AI 1.x -> 2.1.0 Migration Tests")
class ChatMemoryConfigSchemaMigrationTest {

    @Mock
    private DataSource dataSource;

    @Mock
    private Connection connection;

    @Mock
    private DatabaseMetaData metaData;

    @Mock
    private Statement statement;

    @Mock
    private ResultSet resultSet;

    @Test
    @DisplayName("Skips migration safely for non-PostgreSQL databases like H2")
    void skipsMigrationForH2() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("H2");

        ChatMemoryConfig.migrateLegacyPostgresChatMemorySchema(dataSource);

        verify(connection, never()).createStatement();
        verify(connection, never()).setAutoCommit(false);
    }

    @Test
    @DisplayName("Skips migration when SPRING_AI_CHAT_MEMORY does not exist yet")
    void skipsWhenTableAbsent() throws Exception {
        stubPostgresColumnCheck(false, false);

        ChatMemoryConfig.migrateLegacyPostgresChatMemorySchema(dataSource);

        verify(statement, times(1)).executeQuery(anyString());
        verify(statement, never()).execute(anyString());
        verify(statement, never()).executeUpdate(anyString());
    }

    @Test
    @DisplayName("Skips migration when sequence_id column already exists")
    void skipsWhenSequenceIdAlreadyPresent() throws Exception {
        stubPostgresColumnCheck(true, true);

        ChatMemoryConfig.migrateLegacyPostgresChatMemorySchema(dataSource);

        verify(statement, times(1)).executeQuery(anyString());
        verify(statement, never()).execute(anyString());
        verify(statement, never()).executeUpdate(anyString());
    }

    @Test
    @DisplayName("Adds sequence_id, backfills 0-based sequence per conversation, sets NOT NULL, and indexes")
    void migratesLegacyPostgresTableAndCommits() throws Exception {
        stubPostgresColumnCheck(true, false);
        when(connection.getAutoCommit()).thenReturn(true);
        when(statement.executeUpdate(anyString())).thenReturn(350);

        ChatMemoryConfig.migrateLegacyPostgresChatMemorySchema(dataSource);

        InOrder order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(false);
        order.verify(statement).execute(contains("ADD COLUMN IF NOT EXISTS sequence_id BIGINT"));
        order.verify(statement).executeUpdate(contains("ROW_NUMBER() OVER"));
        order.verify(statement).execute(contains("ALTER COLUMN sequence_id SET NOT NULL"));
        order.verify(statement).execute(contains("CREATE INDEX IF NOT EXISTS SPRING_AI_CHAT_MEMORY_CONVERSATION_ID_SEQUENCE_ID_IDX"));
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
    }

    @Test
    @DisplayName("Rolls back transaction and throws IllegalStateException if DDL fails")
    void rollsBackOnSqlError() throws Exception {
        stubPostgresColumnCheck(true, false);
        when(connection.getAutoCommit()).thenReturn(true);
        when(statement.execute(contains("ADD COLUMN"))).thenThrow(new SQLException("lock timeout"));

        assertThatThrownBy(() -> ChatMemoryConfig.migrateLegacyPostgresChatMemorySchema(dataSource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPRING_AI_CHAT_MEMORY");

        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
    }

    @Test
    @DisplayName("BeanPostProcessor runs migration once before jdbcChatMemoryScriptDatabaseInitializer")
    void postProcessorRunsOnceBeforeSchemaInitializer() throws Exception {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        DataSource mockDs = mock(DataSource.class);
        Connection mockConn = mock(Connection.class);
        DatabaseMetaData mockMeta = mock(DatabaseMetaData.class);
        when(mockDs.getConnection()).thenReturn(mockConn);
        when(mockConn.getMetaData()).thenReturn(mockMeta);
        when(mockMeta.getDatabaseProductName()).thenReturn("H2");
        beanFactory.registerSingleton("dataSource", mockDs);

        BeanPostProcessor processor = ChatMemoryConfig.springAiChatMemorySchemaMigrationPostProcessor(beanFactory);

        Object otherBean = new Object();
        processor.postProcessBeforeInitialization(otherBean, "unrelatedBean");
        verifyNoInteractions(mockDs);

        Object initBean = new Object();
        processor.postProcessBeforeInitialization(initBean, "jdbcChatMemoryScriptDatabaseInitializer");
        processor.postProcessBeforeInitialization(initBean, "jdbcChatMemoryScriptDatabaseInitializer");
        verify(mockDs, times(1)).getConnection();
    }

    private void stubPostgresColumnCheck(boolean tableExists, boolean hasSequenceId) throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBoolean("table_exists")).thenReturn(tableExists);
        when(resultSet.getBoolean("has_sequence_id")).thenReturn(hasSequenceId);
    }
}
