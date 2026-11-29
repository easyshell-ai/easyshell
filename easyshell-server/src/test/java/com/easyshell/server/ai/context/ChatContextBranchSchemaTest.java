package com.easyshell.server.ai.context;

import db.support.ChatContextBranchSchema;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Statement;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Mock JDBC contract only; dialect execution is deliberately reserved for the main agent. */
class ChatContextBranchSchemaTest {
    @Test void historicalAndFinalChainsInstallIdenticalNonDestructiveSchema() throws Exception {
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        var statement = mock(Statement.class);
        var context = mock(Context.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        when(connection.createStatement()).thenReturn(statement);
        new db.migration.V1_2_31__chat_context_branches().migrate(context);
        new db.finalmigration.V1_2_1__chat_context_branches().migrate(context);
        for (String ddl : ChatContextBranchSchema.DDL) {
            verify(statement, times(2)).execute(ddl);
            assertTrue(ddl.startsWith("CREATE "));
            assertFalse(ddl.contains("CASCADE"));
        }
        assertTrue(ChatContextBranchSchema.DDL.stream().anyMatch(sql -> sql.contains("FOREIGN KEY(source_message_id)")));
    }
}
