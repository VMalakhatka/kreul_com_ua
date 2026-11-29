package org.example.proect.lavka.service.folio;

import org.example.proect.lavka.dao.folio.FolioAccountDao;
import org.example.proect.lavka.dto.folio.CreateFolioAccountItemRequest;
import org.example.proect.lavka.dto.folio.CreateFolioAccountRequest;
import org.example.proect.lavka.property.FolioAccountProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class FolioPreorderCreationTotalTest {
    @Test
    void savingPreorderIncludesItsUnaccountedLinesWithoutReservingStock() {
        var jdbc = mock(JdbcTemplate.class);
        var dao = spy(new FolioAccountDao(jdbc));
        var allocator = mock(FolioNumberAllocator.class);
        var service = spy(new FolioAccountService(dao, allocator, new FolioAccountProperties()));
        var date = LocalDateTime.of(2026, 11, 29, 0, 0);
        var price = new BigDecimal("401.05");
        var item = new CreateFolioAccountItemRequest("SKU", BigDecimal.TEN, price, null, null, null);
        var request = new CreateFolioAccountRequest("test-preorder", "123", date, 7, "СЧЕТ", null,
                null, date.toLocalDate(), "*РАЗОВАЯ", "buyer", "seller", "BUYER", "user", "Woo", "ПРД",
                null, true, false, false, null, null, null, null, null, null, null, List.of(item));
        doReturn(Optional.empty()).when(dao).findDocumentIdByExternalRequestId("test-preorder");
        doReturn(true).when(dao).warehouseExists(7);
        when(allocator.nextDocumentId()).thenReturn(123L);
        var stock = new FolioAccountDao.StockRow("SKU", 7, BigDecimal.ZERO, BigDecimal.ZERO, price, null, null, null, null, null, null, null);
        doReturn(Optional.of(stock)).when(dao).findStock("SKU", 7);
        doReturn(null).when(service).get(123L);
        doReturn(1L).when(dao).insertLine(any());

        service.create(request);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq(123L), eq(1), eq(123L));
        assertThat(sql.getValue()).contains("SUM(SUM_PREDM)", "(? = 1 OR ISNULL(STND_UCHET, 1) <> 0)");
        verify(dao, never()).reserveIfAvailable(anyString(), anyInt(), any());
    }

    @Test
    void subsequentAccountedTotalExcludesDeactivatedLines() {
        var jdbc = mock(JdbcTemplate.class);
        new FolioAccountDao(jdbc).refreshAccountedTotal(123L);
        verify(jdbc).update(contains("(? = 1 OR ISNULL(STND_UCHET, 1) <> 0)"), eq(123L), eq(0), eq(123L));
    }
}
