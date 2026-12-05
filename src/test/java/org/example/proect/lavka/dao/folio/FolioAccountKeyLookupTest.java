package org.example.proect.lavka.dao.folio;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FolioAccountKeyLookupTest {
    private static final String STOCK_KEY = "COD_ARTIC = CONVERT(varchar(20), ?) AND COD_ARTIC = ?";
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final FolioAccountDao dao = new FolioAccountDao(jdbc);

    @Test
    void stockReadsAndReservationsUseTheIndexAndCompareTheOriginalSku() {
        // This would collide with a stored 20-byte SKU if only the converted key were checked.
        String sku = "12345678901234567890-extra";
        int warehouse = 7;
        var quantity = BigDecimal.ONE;
        var otherFree = BigDecimal.TEN;

        dao.findStock(sku, warehouse);
        dao.lockStock(sku, warehouse);
        verify(jdbc, times(2)).queryForObject(contains(STOCK_KEY), anyStockMapper(),
                eq(sku), eq(sku), eq(warehouse));
        verify(jdbc).queryForObject(contains("WITH (UPDLOCK, HOLDLOCK)"), anyStockMapper(),
                eq(sku), eq(sku), eq(warehouse));

        dao.reserveIfAvailable(sku, warehouse, quantity);
        dao.reserveUsingPool(sku, warehouse, quantity, otherFree);
        dao.release(sku, warehouse, quantity);
        verify(jdbc).update(contains(STOCK_KEY), eq(quantity), eq(sku), eq(sku), eq(warehouse), eq(quantity));
        verify(jdbc).update(contains(STOCK_KEY), eq(quantity), eq(sku), eq(sku), eq(warehouse), eq(otherFree), eq(quantity));
        verify(jdbc).update(contains(STOCK_KEY), eq(quantity), eq(sku), eq(sku), eq(warehouse));
    }

    @Test
    void operationLookupRetainsTheFullExternalKey() {
        String key = "a".repeat(64) + ":wh:7";
        dao.findDocumentIdByExternalRequestId(key);
        verify(jdbc).queryForObject(contains("EXTERNAL_REQUEST_ID = CONVERT(varchar(64), ?) AND EXTERNAL_REQUEST_ID = ?"),
                eq(Long.class), eq(key), eq(key));
    }

    private static RowMapper<FolioAccountDao.StockRow> anyStockMapper() {
        return any();
    }
}
