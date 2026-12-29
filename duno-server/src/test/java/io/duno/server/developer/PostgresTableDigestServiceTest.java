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
        verify(rowQuery).setQueryTimeout(1800);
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


    @Test
    void rejectsUnsafeResourceLimitsBeforeOpeningDatabaseStatements() throws Exception {
        Connection connection = mock(Connection.class);
        PostgresTableDigestService service = new PostgresTableDigestService();
        var fetchSize = PostgresTableDigestService.class.getDeclaredField("fetchSize");
        fetchSize.setAccessible(true);
        fetchSize.setInt(service, 0);
        assertThrows(IllegalStateException.class, () -> service.digest(connection, "duno_user"));
        verifyNoInteractions(connection);

        fetchSize.setInt(service, 1000);
        var timeout = PostgresTableDigestService.class.getDeclaredField("timeoutSeconds");
        timeout.setAccessible(true);
        timeout.setInt(service, 86_401);
        assertThrows(IllegalStateException.class, () -> service.digest(connection, "duno_user"));
        verifyNoInteractions(connection);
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

    @Test
    void refusesAutocommitBecauseFetchSizeWouldNotGuaranteeStreaming() throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);
        var failure = assertThrows(java.sql.SQLException.class,
                () -> new PostgresTableDigestService().digest(connection, "duno_user"));
        assertTrue(failure.getMessage().contains("open transaction"));
        verify(connection).getAutoCommit();
        verify(connection, never()).prepareStatement(anyString());
    }
}
