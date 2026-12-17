package org.example.proect.lavka.dao.folio;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;

import javax.sql.DataSource;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FolioCustomerBalanceRetryTest {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 17);
    private final DataSource source = mock(DataSource.class);
    private final List<Long> pauses = new ArrayList<>();
    private final FolioCustomerBalanceDao dao = new FolioCustomerBalanceDao(source) {
        @Override void pauseBeforeRetry(long delay) { pauses.add(delay); }
    };

    private Connection session(CallableStatement call) throws SQLException {
        var connection = mock(Connection.class);
        var lookup = mock(PreparedStatement.class);
        var clients = mock(ResultSet.class);
        when(connection.prepareStatement(contains("dbo._PARTNER"))).thenReturn(lookup);
        when(lookup.executeQuery()).thenReturn(clients);
        when(clients.next()).thenReturn(true, true, true, false);
        when(clients.getString(1)).thenReturn("A", "B", "C");
        when(connection.prepareCall(anyString())).thenReturn(call);
        when(call.getUpdateCount()).thenReturn(-1);
        var orders = mock(PreparedStatement.class);
        var empty = mock(ResultSet.class);
        when(connection.prepareStatement(contains("dbo.SCL_NAKL"))).thenReturn(orders);
        when(orders.executeQuery()).thenReturn(empty);
        return connection;
    }

    @Test void deadlockRetriesOnlyCurrentClientInFreshSessionAndDoesNotReplayConsumer() throws Exception {
        var call = mock(CallableStatement.class);
        var chained = new SQLException("driver");
        chained.setNextException(new SQLException("synthetic", "40001", 1205));
        when(call.execute()).thenReturn(false).thenThrow(chained);
        var next = mock(CallableStatement.class);
        var first = session(call);
        var second = session(next);
        when(source.getConnection()).thenReturn(first, second);
        var accepted = new ArrayList<String>();
        assertThat(dao.forEachPartnerBalance(null, List.of(), DATE, DATE, true,
                r -> accepted.add(r.partner().shortName()))).isEqualTo(3);
        assertThat(accepted).containsExactly("A", "B", "C");
        assertThat(pauses).containsExactly(500L);
        verify(call).setString(5, "B");
        verify(next).setString(5, "B");
        verify(next, never()).setString(5, "A");
        verify(first).close();
        verify(second).close();
    }

    @Test void persistentDeadlockStopsAfterThreeRetries() throws Exception {
        var call = mock(CallableStatement.class);
        when(call.execute()).thenThrow(new SQLException("synthetic", "40001", 1205));
        var sessions = List.of(session(call), session(call), session(call), session(call));
        when(source.getConnection()).thenReturn(sessions.get(0), sessions.get(1), sessions.get(2), sessions.get(3));
        assertThatThrownBy(() -> dao.loadForPartners(null, List.of(), DATE, DATE, true))
                .isInstanceOf(UncategorizedSQLException.class);
        verify(source, times(4)).getConnection();
        assertThat(pauses).containsExactly(500L, 1500L, 4000L);
    }

    @Test void anotherSqlErrorIsNeverRetried() throws Exception {
        var call = mock(CallableStatement.class);
        when(call.execute()).thenThrow(new SQLException("synthetic", "40001", 1222));
        var connection = session(call);
        when(source.getConnection()).thenReturn(connection);
        assertThatThrownBy(() -> dao.loadForPartners(null, List.of(), DATE, DATE, true))
                .isInstanceOf(UncategorizedSQLException.class);
        verify(source).getConnection();
        assertThat(pauses).isEmpty();
    }
}
