package org.example.proect.lavka.service.stock;

import org.example.proect.lavka.dao.SclArtcDao;
import org.example.proect.lavka.dao.SclArtcDaoImpl;
import org.example.proect.lavka.dto.stock.StockQueryRequest;
import org.example.proect.lavka.dto.stock.StockQueryRequest.LocationCodes;
import org.example.proect.lavka.dto.stock.StockQueryResponse.LocQty;
import org.example.proect.lavka.dto.stock.StockQueryResponse.SkuStock;
import org.example.proect.lavka.dto.stock.StockRow;
import org.example.proect.lavka.property.LavkaApiProperties;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StockQueryQuantytiServiceTest {
    private final SclArtcDao dao = mock(SclArtcDao.class);
    private final StockQueryQuantytiService service = new StockQueryQuantytiService(dao);
    private final LocationCodes north = new LocationCodes(100L, List.of(1, 7));
    private final LocationCodes south = new LocationCodes(200L, List.of(5, 15, 20));

    @Test void matchesPaddingOnEitherSideAndKeepsCallerOrderAndLocationQuantities() {
        var keys = List.of("A", "B", "C");
        when(dao.findFreeBySkus(Set.of(1, 7), keys))
                .thenReturn(List.of(new StockRow("B   ", 7), new StockRow("A", 2)));
        when(dao.findFreeBySkus(Set.of(5, 15, 20), keys))
                .thenReturn(List.of(new StockRow("  A  ", -1), new StockRow("B", 3)));
        var request = new StockQueryRequest(List.of(" A  ", "B", "C", " A  "), List.of(south, north));
        var a = new SkuStock(" A  ", List.of(new LocQty(200, -1), new LocQty(100, 2)), 1);
        assertThat(service.resolve(request).items()).containsExactly(
                a, new SkuStock("B", List.of(new LocQty(200, 3), new LocQty(100, 7)), 10),
                new SkuStock("C", List.of(new LocQty(200, 0), new LocQty(100, 0)), 0), a);
    }

    @Test void doesNotRewriteInternalSpacesCaseOrOtherWhitespace() {
        var keys = List.of("x  x", "x x", "X X", "x x\u00a0", "\tx x");
        when(dao.findFreeBySkus(Set.of(1, 7), keys)).thenReturn(List.of(
                new StockRow("x  x", 1), new StockRow("x x", 2), new StockRow("X X", 3),
                new StockRow("x x\u00a0", 4), new StockRow("\tx x", 5)));
        assertThat(service.resolve(new StockQueryRequest(keys, List.of(north))).items())
                .extracting(SkuStock::total).containsExactly(1, 2, 3, 4, 5);
    }

    @Test void rejectsDifferentRequestAliasesAndEmptyKeysBeforeReading() {
        assertThatThrownBy(() -> service.resolve(new StockQueryRequest(List.of("A ", "B", "A"), List.of(north))))
                .hasMessageContaining("STOCK_SKU_AMBIGUOUS");
        assertThatThrownBy(() -> service.resolve(new StockQueryRequest(List.of("   "), List.of(north))))
                .hasMessageContaining("STOCK_SKU_EMPTY");
        verifyNoInteractions(dao);
    }

    @Test void neverPublishesAPartialResultOnAliasCollisionOrRepeatedAggregate() {
        var request = new StockQueryRequest(List.of("A"), List.of(north, south));
        when(dao.findFreeBySkus(Set.of(1, 7), request.skus())).thenReturn(List.of(new StockRow("A", 2)));
        when(dao.findFreeBySkus(Set.of(5, 15, 20), request.skus()))
                .thenReturn(List.of(new StockRow("A ", 0), new StockRow("A", 9)))
                .thenReturn(List.of(new StockRow("A", 9), new StockRow("A", 9)));
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> service.resolve(request))
                    .hasMessageContaining("STOCK_SKU_AMBIGUOUS").hasMessageContaining("location=200");
        }
    }

    @Test void conflictResponseContainsOnlyOffsetsAcrossBothGroupsAndRepeatedInputs() {
        var request = new StockQueryRequest(List.of("A","B","C","A"), List.of(north, south));
        when(dao.findFreeBySkus(eq(Set.of(1,7)), any())).thenReturn(List.of(
                new StockRow("A", 0), new StockRow("A ", 3), new StockRow("B", 8)));
        when(dao.findFreeBySkus(eq(Set.of(5,15,20)), any())).thenReturn(List.of(
                new StockRow("C", 2), new StockRow(" C", 2)));
        var err = catchThrowableOfType(() -> service.resolve(request), StockQueryQuantytiService.AmbiguousStock.class);
        assertThat(err.indexes()).containsExactly(0, 2, 3);
        var controller = new org.example.proect.lavka.controller.StockController(service, null, null, null);
        var response = controller.ambiguousStock(err);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat((Object)response.getBody()).isEqualTo(java.util.Map.of(
                "code", "STOCK_SKU_AMBIGUOUS", "indexes", List.of(0, 2, 3)));
    }

    @Test void unexpectedDatabaseAliasDoesNotTurnIntoZeroAndDuplicateLocationsCannotDoubleTotals() {
        when(dao.findFreeBySkus(Set.of(1, 7), List.of("A"))).thenReturn(List.of(new StockRow("a", 9)));
        assertThatThrownBy(() -> service.resolve(new StockQueryRequest(List.of("A"), List.of(north))))
                .hasMessageContaining("STOCK_SKU_UNEXPECTED");
        assertThatThrownBy(() -> service.resolve(new StockQueryRequest(List.of("B"), List.of(north, north))))
                .hasMessageContaining("STOCK_LOCATION_AMBIGUOUS");
    }

    @Test void partitionsDistinctLookupKeysAndKeepsRawAggregatesVisibleToTheService() {
        var props = new LavkaApiProperties();
        props.setSkuChunkSize(2);
        var jdbc = mock(NamedParameterJdbcTemplate.class);
        var actual = new StockQueryQuantytiService(new SclArtcDaoImpl(null, jdbc, props));
        List<List<String>> chunks = new ArrayList<>();
        when(jdbc.query(anyString(), any(MapSqlParameterSource.class), anyRowMapper())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            assertThat(sql).contains("a.COD_ARTIC AS sku", "LTRIM(RTRIM(a.COD_ARTIC)) IN (:skus)",
                    "GROUP BY a.COD_ARTIC, DATALENGTH(a.COD_ARTIC), CONVERT(VARBINARY(255), a.COD_ARTIC)");
            MapSqlParameterSource params = call.getArgument(1);
            @SuppressWarnings("unchecked")
            var chunk = (List<String>) params.getValue("skus");
            chunks.add(chunk);
            RowMapper<StockRow> mapper = call.getArgument(2);
            ResultSet rs = mock(ResultSet.class);
            String raw = "  " + chunk.get(0) + " ";
            when(rs.getString("sku")).thenReturn(raw);
            when(rs.getInt("free_qty")).thenReturn(7);
            StockRow row = mapper.mapRow(rs, 0);
            assertThat(row).isEqualTo(new StockRow(raw, 7));
            return List.of(row);
        });
        var request = new StockQueryRequest(List.of(" A ", "B", "C ", " A "), List.of(north));
        assertThat(actual.resolve(request).items()).extracting(SkuStock::total).containsExactly(7, 0, 7, 7);
        assertThat(chunks).containsExactly(List.of("A", "B"), List.of("C"));
    }

    @SuppressWarnings("unchecked")
    private static RowMapper<StockRow> anyRowMapper() {
        return any(RowMapper.class);
    }
}
