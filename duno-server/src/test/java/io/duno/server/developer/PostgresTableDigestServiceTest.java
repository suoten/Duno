package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostgresTableDigestServiceTest {
    @Test
    void streamsCanonicalRowsInPrimaryKeyOrderWithBoundedFetchSize() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement primaryKeyQuery = mock(PreparedStatement.class);
        PreparedStatement rowQuery = mock(PreparedStatement.class);
        ResultSet primaryKeys = mock(ResultSet.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenAnswer(call ->
                call.getArgument(0, String.class).contains("pg_index") ? primaryKeyQuery : rowQuery);
        when(primaryKeyQuery.executeQuery()).thenReturn(primaryKeys);
        when(primaryKeys.next()).thenReturn(true, false);
        when(primaryKeys.getString(1)).thenReturn("id");
        when(rowQuery.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("{\"id\":1,\"name\":\"alpha\"}", "{\"id\":2,\"name\":\"beta\"}");

        var result = new PostgresTableDigestService().digest(connection, "duno_user");

        assertEquals(2, result.rowCount());
        assertTrue(result.sha256().matches("[0-9a-f]{64}"));
        verify(rowQuery).setFetchSize(1000);
        verify(primaryKeyQuery).setString(1, "public." + '"' + "duno_user" + '"');
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().get(1).contains("ORDER BY t." + '"' + "id" + '"'));
    }

    @Test
    void rejectsUntrustedTableIdentifiersBeforeBuildingSql() throws Exception {
        Connection connection = mock(Connection.class);
        assertThrows(IllegalArgumentException.class,
                () -> new PostgresTableDigestService().digest(connection, "duno_user; DROP TABLE duno_user"));
        verifyNoInteractions(connection);
    }

    @Test
    void digestChangesWhenCanonicalRowContentChanges() throws Exception {
        var first = digestWithRows("{\"id\":1,\"status\":\"ACTIVE\"}");
        var changed = digestWithRows("{\"id\":1,\"status\":\"DISABLED\"}");
        assertNotEquals(first.sha256(), changed.sha256());
    }

    private static PostgresTableDigestService.TableDigest digestWithRows(String rowJson) throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement primaryKeyQuery = mock(PreparedStatement.class);
        PreparedStatement rowQuery = mock(PreparedStatement.class);
        ResultSet primaryKeys = mock(ResultSet.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenAnswer(call ->
                call.getArgument(0, String.class).contains("pg_index") ? primaryKeyQuery : rowQuery);
        when(primaryKeyQuery.executeQuery()).thenReturn(primaryKeys);
        when(primaryKeys.next()).thenReturn(true, false);
        when(primaryKeys.getString(1)).thenReturn("id");
        when(rowQuery.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn(rowJson);
        return new PostgresTableDigestService().digest(connection, "duno_user");
    }
}
