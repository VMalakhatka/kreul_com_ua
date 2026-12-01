package org.example.proect.lavka.dao.folio;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FolioAssortmentSupplementDaoTest {
    @Test
    void netsSalesAndReturnsAcrossTheUnpublishedWarehousesBeforeReturningRows() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("SELECT DB_NAME()", String.class)).thenReturn("Paint_Ua");
        LocalDate start = LocalDate.of(2026, 9, 2);
        LocalDate end = LocalDate.of(2026, 11, 30);
        doAnswer(call -> {
            PreparedStatementCreator query = call.getArgument(0);
            Connection db = mock(Connection.class);
            PreparedStatement stmt = mock(PreparedStatement.class);
            when(db.prepareStatement(contains("m.ID_SCLAD NOT IN (?,?)"))).thenReturn(stmt);
            assertSame(stmt, query.createPreparedStatement(db));
            verify(stmt).setTimestamp(1, Timestamp.valueOf(start.atStartOfDay()));
            verify(stmt).setTimestamp(2, Timestamp.valueOf(end.plusDays(1).atStartOfDay()));
            verify(stmt).setInt(3, 5);
            verify(stmt).setInt(4, 7);

            RowCallbackHandler rows = call.getArgument(1);
            rows.processRow(line("A", "BUYER", "Р", "*ПРЕДОПЛАТ", "3.75", "60", false));
            rows.processRow(line("A", "BUYER", "П", "*ВОЗВРАТ", "1.25", "15", true));
            rows.processRow(line("A", "SECOND", "П", "*ВОЗВРАТ", "1", "25", true));
            rows.processRow(line("A", "BUYER", "Р", "*ПЕРЕМЕЩЕНИЕ", "6", "19", false));
            rows.processRow(line("B", "BUYER", "Р", "*ПРЕДОПЛАТ", "4", "40", false));
            rows.processRow(line("B", "BUYER", "П", "*ВОЗВРАТ", "4", "35", true));
            return null;
        }).when(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        var rows = new FolioAssortmentSupplementDao(jdbc).read(start, end, List.of(5, 7));
        assertEquals(List.of(new FolioAssortmentSupplementDao.Row("A", "BUYER", "2.5", "45"),
                new FolioAssortmentSupplementDao.Row("A", "SECOND", "-1", "-25"),
                new FolioAssortmentSupplementDao.Row("B", "BUYER", "0", "5")), rows);
    }

    private static ResultSet line(String sku, String org, String kind, String operation, String units, String amount, boolean returned)
            throws SQLException {
        var line = mock(ResultSet.class);
        when(line.getString("sku")).thenReturn(sku);
        when(line.getString("org")).thenReturn(org);
        when(line.getString("kind")).thenReturn(kind);
        when(line.getString("op")).thenReturn(operation);
        when(line.getString("org_type")).thenReturn("Д");
        when(line.getBigDecimal("units")).thenReturn(new BigDecimal(units));
        when(line.getBigDecimal("sale_amount")).thenReturn(new BigDecimal(amount));
        when(line.getBoolean("ret")).thenReturn(returned);
        return line;
    }
}
