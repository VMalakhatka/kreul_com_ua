package org.example.proect.lavka.service;

import org.example.proect.lavka.client.*;
import org.example.proect.lavka.dao.CardTovExportDao;
import org.example.proect.lavka.dao.wp.WpProductDao;
import org.example.proect.lavka.dto.*;
import org.example.proect.lavka.property.WooProperties;
import org.example.proect.lavka.service.category.WooCategoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SyncServiceUnitAttributeTest {
    WpProductDao wp; CardTovExportService cards; WooApiClient woo; LavkaLocationsClient locations;
    SyncServiceImpl service;
    static final long UNIT = 87; // synthetic target ID deliberately unrelated to any installation
    List<Map<String,Object>> other;
    @BeforeEach void setup() {
        wp=mock(WpProductDao.class); cards=mock(CardTovExportService.class); woo=mock(WooApiClient.class);
        locations=mock(LavkaLocationsClient.class);
        service=new SyncServiceImpl(wp,cards,woo,locations,new WooProperties());
        other=List.of(attr(15,"Brand",List.of("A","B"),3,false,true),attr(0,"Custom",List.of("X"),8,true,false));
        when(wp.collectSeenWindow(anyInt(),any())).thenReturn(List.of(new SeenItem("KR-79406","same-hash",100L)));
        when(woo.requireUnitAttributeId()).thenReturn(UNIT);
        when(woo.readProductAttributes(List.of(100L))).thenReturn(Map.of(100L,other));
        when(woo.upsertProductsBatch(anyMap())).thenReturn(new WooApiClient.WooBatchResult(1,1,0));
    }
    private void diff(List<CardTovExportOutDto> update,List<CardTovExportOutDto> create) {
        when(cards.diffPage(any(),anyInt(),anyList(),anyBoolean())).thenReturn(
                new CardTovExportService.DiffResult("KR-79406",true,update,List.of(),create));
    }
    @SuppressWarnings("unchecked") Map<String,Object> posted(String section) {
        var capture=org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(woo).upsertProductsBatch(capture.capture());
        return ((List<Map<String,Object>>)capture.getValue().get(section)).get(0);
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> attrs(Map<String,Object> product) {
        return (List<Map<String,Object>>)product.get("attributes");
    }
    @ParameterizedTest @ValueSource(strings={"250мл","125мл","2,5г","2  x  125мл"})
    void changedCardPreservesOtherFieldsAndAttributes(String unit) {
        diff(List.of(dto("KR-79406","  "+unit+"  ")),List.of());
        service.runOneBatch(10,200,null,false);
        var product=posted("update");
        assertThat(attrs(product).subList(0,2)).isEqualTo(other);
        assertThat(attrs(product).get(2)).containsEntry("id",UNIT).containsEntry("options",List.of(unit))
                .containsEntry("visible",true).containsEntry("variation",false).containsEntry("position",9);
        assertThat(product).containsEntry("id",100L).containsEntry("name","Test product")
                .doesNotContainKeys("weight","dimensions").containsEntry("description","source description")
                .containsEntry("status","publish").containsEntry("catalog_visibility","visible")
                .containsEntry("lavka_folio_measurements",Map.of("weight",2d,"length",1d,"width",3d,"height",4d))
                .containsEntry("categories",List.of(Map.of("id",12L)));
        assertThat(product.get("meta_data")).isEqualTo(List.of(
                Map.of("key","_ms_hash","value","same-hash"),Map.of("key","_wc_gtin_code","value","12345"),
                Map.of("key","_edin_izmer","value",unit),Map.of("key","_razm_izmer","value","box"),
                Map.of("key","_ves_edinic","value","2.000")));
        verify(cards,never()).findUnitsForSync(any());
    }
    @Test void newCardUsesTargetGlobalIdAndKeepsLegacyMeta() {
        diff(List.of(),List.of(dto("KR-49602","125мл")));
        when(cards.findUnitsForSync(any())).thenReturn(Map.of());
        service.runOneBatch(10,200,null,false);
        var product=posted("create");
        assertThat(product).containsEntry("sku","KR-49602").doesNotContainKey("id");
        assertThat(product).doesNotContainKeys("weight","dimensions")
                .containsEntry("lavka_folio_measurements",Map.of("weight",2d,"length",1d,"width",3d,"height",4d));
        assertThat(attrs(product)).hasSize(1);
        assertThat(attrs(product).get(0)).containsEntry("id",UNIT).containsEntry("options",List.of("125мл"));
        assertThat((List<?>)product.get("meta_data")).anyMatch(v -> v.equals(Map.of("key","_edin_izmer","value","125мл")));
    }
    @Test void unitOnlyBackfillForHashUnchangedHasNoOtherFieldsAndRepeatSkips() {
        diff(List.of(),List.of());
        when(cards.findUnitsForSync(List.of("KR-79406"))).thenReturn(Map.of("KR-79406","250мл"));
        service.runOneBatch(10,200,null,false);
        var product=posted("update");
        assertThat(product).containsOnlyKeys("id","attributes","meta_data");
        assertThat(product.get("meta_data")).isEqualTo(List.of(Map.of("key","_edin_izmer","value","250мл")));
        assertThat(attrs(product).subList(0,2)).isEqualTo(other);
        verify(cards).diffPage(isNull(),eq(10),eq(List.of(new CardTovExportService.ItemHash("KR-79406","same-hash"))),eq(false));
        verifyNoInteractions(locations);
        clearInvocations(woo,cards);
        when(woo.readProductAttributes(List.of(100L))).thenReturn(Map.of(100L,attrs(product)));
        service.runOneBatch(10,200,null,false);
        verify(woo,never()).upsertProductsBatch(any());
        verify(cards,never()).findUnitsForSync(any());
    }
    @Test void emptyTargetIsFilledWithoutChangingItsFlagsAndPosition() {
        var empty=attr(UNIT,"Одиниця виміру",List.of(),11,false,true);
        when(woo.readProductAttributes(List.of(100L))).thenReturn(Map.of(100L,List.of(other.get(0),empty)));
        diff(List.of(),List.of()); when(cards.findUnitsForSync(any())).thenReturn(Map.of("KR-79406","2,5г"));
        service.runOneBatch(10,200,null,false);
        assertThat(attrs(posted("update")).get(1)).containsEntry("position",11).containsEntry("visible",false)
                .containsEntry("variation",true).containsEntry("options",List.of("2,5г"));
        assertThat(empty.get("options")).isEqualTo(List.of());
    }
    @Test void forceRefreshChangesOnlyUnitOptionsWithinExistingAttributes() {
        when(woo.readProductAttributes(List.of(100L))).thenReturn(Map.of(100L,List.of(
                other.get(0),attr(UNIT,"Одиниця виміру",List.of("125мл"),7,false,false))));
        diff(List.of(dto("KR-79406","250мл")),List.of());
        service.forceRefreshOneBatch(10,200,null,false);
        var updated=attrs(posted("update"));
        assertThat(updated).hasSize(2);
        assertThat(updated.get(1)).containsEntry("options",List.of("250мл"))
                .containsEntry("position",7).containsEntry("visible",false).containsEntry("variation",false);
        verify(cards,never()).findUnitsForSync(any());
        verify(cards).diffPage(any(),anyInt(),anyList(),eq(true));
    }
    @Test void hashUnchangedNonemptyUnitIsNotCorrectedByBackfill() {
        diff(List.of(),List.of());
        when(woo.readProductAttributes(List.of(100L))).thenReturn(Map.of(100L,List.of(
                attr(UNIT,"Одиниця виміру",List.of("125мл"),0,true,false))));
        service.runOneBatch(10,200,null,false);
        verify(cards,never()).findUnitsForSync(any()); verify(woo,never()).upsertProductsBatch(any());
    }
    @ParameterizedTest @NullAndEmptySource @ValueSource(strings={"   "})
    void emptySourceDoesNotSendAttributesOrLegacyUnit(String value) {
        diff(List.of(dto("KR-79406",value)),List.of());
        service.runOneBatch(10,200,null,false);
        var product=posted("update");
        assertThat(product).doesNotContainKey("attributes");
        assertThat(product.get("meta_data").toString()).doesNotContain("_edin_izmer");
    }
    @Test void absentSourceForUnchangedCardAndDryRunDoNotWrite() {
        diff(List.of(),List.of()); when(cards.findUnitsForSync(any())).thenReturn(Map.of());
        service.runOneBatch(10,200,null,false); verify(woo,never()).upsertProductsBatch(any());
        when(cards.findUnitsForSync(any())).thenReturn(Map.of("KR-79406","250мл"));
        service.runOneBatch(10,200,null,true); verify(woo,never()).upsertProductsBatch(any());
    }
    @Test void missingGlobalAttributeFailsBeforeDiffOrMutation() {
        when(woo.requireUnitAttributeId()).thenThrow(new IllegalStateException("WOO_UNIT_ATTRIBUTE_MISSING"));
        assertThatThrownBy(()->service.runOneBatch(10,200,null,false)).hasMessage("WOO_UNIT_ATTRIBUTE_MISSING");
        verifyNoInteractions(cards,locations); verify(woo,never()).upsertProductsBatch(any());
    }
    @Test void unitLookupDoesNotMapCategoriesOrChangeSourceValues() {
        var dao=mock(CardTovExportDao.class); var categories=mock(WooCategoryService.class);
        var real=new CardTovExportService(dao,categories,wp);
        var a=new CardTovExportDto(); a.setSku("KR-79406"); a.setEDIN_IZMER("  2  x  125мл  ");
        var b=new CardTovExportDto(); b.setSku("KR-49602"); b.setEDIN_IZMER(" ");
        when(dao.findBySkus(any())).thenReturn(List.of(a,b));
        assertThat(real.findUnitsForSync(List.of("KR-79406","KR-49602"))).containsExactlyEntriesOf(Map.of("KR-79406","2  x  125мл"));
        verifyNoInteractions(categories);
    }

    @ParameterizedTest
    @ValueSource(strings={"KR-79406 "," KR-79406 ","\u00a0KR-79406\u00a0"})
    void sourceWhitespaceKeepsLegacyMatchAndUsesExistingWooAttributes(String rawSourceSku) {
        var source = dto(rawSourceSku,"250мл");
        diff(List.of(source),List.of());
        service.runOneBatch(10,200,null,false);
        var product=posted("update");
        assertThat(product).containsEntry("id",100L).doesNotContainKey("sku");
        assertThat(attrs(product).subList(0,2)).isEqualTo(other);
        assertThat(attrs(product).get(2)).containsEntry("options",List.of("250мл"));
        assertThat(source.sku()).isEqualTo(rawSourceSku);
        verify(cards,never()).findUnitsForSync(any()); // already-read edinIzmer, no extra Folio read
        verify(cards).diffPage(isNull(),eq(10),eq(List.of(
                new CardTovExportService.ItemHash("KR-79406","same-hash"))),eq(false));
    }

    @Test void targetWhitespaceIsMatchedWithoutRewritingItsSku() {
        when(wp.collectSeenWindow(anyInt(),any())).thenReturn(List.of(new SeenItem("\u00a0KR-79406 ","same-hash",100L)));
        diff(List.of(dto("KR-79406","250мл")),List.of());
        service.forceRefreshOneBatch(10,200,null,false);
        assertThat(posted("update")).containsEntry("id",100L).doesNotContainKey("sku");
        verify(cards).diffPage(isNull(),eq(10),eq(List.of(
                new CardTovExportService.ItemHash("\u00a0KR-79406 ","same-hash"))),eq(true));
    }

    @Test @SuppressWarnings("unchecked")
    void whitespaceVariantProducesExactlySameCompletePayloadAsUnpaddedSource() {
        diff(List.of(dto("KR-79406","250мл")),List.of());
        service.runOneBatch(10,200,null,false);
        diff(List.of(dto(" KR-79406\u00a0","250мл")),List.of());
        service.runOneBatch(10,200,null,false);
        var capture=org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(woo,times(2)).upsertProductsBatch(capture.capture());
        assertThat(capture.getAllValues().get(1)).isEqualTo(capture.getAllValues().get(0));
        verify(cards,never()).findUnitsForSync(any());
    }

    @ParameterizedTest @ValueSource(strings={"KR-79406"," KR-79406 ","KR-79406\u00a0"})
    void genuinelyAmbiguousWooIdsIncludingLookaheadFailBeforeDiffOrWrite(String secondSku) {
        when(wp.collectSeenWindow(anyInt(),any())).thenReturn(List.of(
                new SeenItem("KR-79406","",100L),new SeenItem(secondSku,"",101L)));
        assertThatThrownBy(()->service.runOneBatch(10,1,null,true))
                .hasMessageContaining("WOO_PRODUCT_MATCH_AMBIGUOUS").hasMessageContaining("100,101");
        verifyNoInteractions(cards,woo,locations);
    }

    @Test void identityIndexFoldsRepeatedSpacesButPreservesCaseAndTokenBoundaries() {
        var ids=SyncServiceImpl.indexWooUpdateIds(List.of(new SeenItem(" A ","",100L),
                new SeenItem("\u00a0A","",100L),new SeenItem("a","",101L),new SeenItem("A  B","",102L)));
        assertThat(ids).containsOnlyKeys("A","a","A B")
                .containsEntry("A",100L).containsEntry("a",101L).containsEntry("A B",102L);
        assertThat(ids).doesNotContainKey("AB");
    }

    @Test void missingAttributesStillFailClosedInsteadOfClearingOtherAttributes() {
        diff(List.of(dto(" KR-79406 ","250мл")),List.of());
        when(woo.readProductAttributes(any())).thenReturn(Map.of());
        assertThatThrownBy(()->service.runOneBatch(10,200,null,false))
                .hasMessage("WOO_PRODUCT_ATTRIBUTES_UNAVAILABLE_FOR_UPDATE");
        verify(woo,never()).upsertProductsBatch(any());
    }

    @Test void previewPassesSeveralWhitespaceSkusAndContinuesIntoNextWindow() {
        var first=new SeenItem("ЕВ-СТ-ПАЗ","old",100L);
        var second=new SeenItem("РСУ-5PA-60","old",101L);
        var third=new SeenItem("РСУ-9074766","old",102L);
        when(wp.collectSeenWindow(3,null)).thenReturn(List.of(first,second,third));
        when(wp.collectSeenWindow(3,"РСУ-5PA-60")).thenReturn(List.of(third));
        when(woo.readProductAttributes(List.of(100L,101L))).thenReturn(Map.of(100L,other,101L,other));
        when(woo.readProductAttributes(List.of(102L))).thenReturn(Map.of(102L,other));
        when(cards.diffPage(isNull(),eq(10),anyList(),eq(false))).thenReturn(
                new CardTovExportService.DiffResult("РСУ-5PA-60",true,
                        List.of(dto("ЕВ-СТ-ПАЗ ","250мл"),dto(" РСУ-5PA-60 ","125мл")),List.of(),List.of()));
        when(cards.diffPage(eq("РСУ-5PA-60"),eq(10),anyList(),eq(false))).thenReturn(
                new CardTovExportService.DiffResult("РСУ-9074766",true,
                        List.of(dto("РСУ-9074766\u00a0","125мл")),List.of(),List.of()));
        var result=service.runOneBatch(10,2,null,true);
        assertThat(result.ok()).isTrue();
        assertThat(result.processed()).isEqualTo(3);
        assertThat(result.updated()).isEqualTo(3);
        assertThat(result.errors()).isEmpty();
        assertThat(result.nextAfter()).isEqualTo("РСУ-9074766");
        verify(woo,never()).upsertProductsBatch(any());
        verify(cards,never()).findUnitsForSync(any());
        verifyNoInteractions(locations);
    }

    @Test void realDiffKeepsOriginalFolioDtoAndLegacyNormalizedMatch() {
        var dao=mock(CardTovExportDao.class); var categories=mock(WooCategoryService.class);
        var real=new CardTovExportService(dao,categories,wp);
        var source=new CardTovExportDto(); source.setSku(" РСУ-50051225\u00a0"); source.setEDIN_IZMER("125мл");
        when(dao.findBySkus(List.of("РСУ-50051225"))).thenReturn(List.of(source));
        var result=real.diffPage(null,10,List.of(new CardTovExportService.ItemHash("РСУ-50051225","old")));
        assertThat(result.toDelete()).isEmpty();
        assertThat(result.toCreateFull()).isEmpty();
        assertThat(result.toUpdateFull()).hasSize(1);
        assertThat(result.toUpdateFull().get(0).sku()).isEqualTo(" РСУ-50051225\u00a0");
        assertThat(result.toUpdateFull().get(0).edinIzmer()).isEqualTo("125мл");
        verify(dao).findBySkus(List.of("РСУ-50051225"));
    }
    static Map<String,Object> attr(long id,String name,List<String> options,int position,boolean visible,boolean variation) {
        return Map.of("id",id,"name",name,"options",options,"position",position,"visible",visible,"variation",variation);
    }
    @ParameterizedTest @ValueSource(strings={"Pebeo France","Other supplier",""})
    void supplierIsIncludedInCreateAndUpdateWithoutVisibilitySettings(String supplier) throws Exception {
        var source = FullSyncHashTest.change(dto("KR-79406","80ml"), "supplier", supplier);
        diff(List.of(source),List.of(source));
        service.runOneBatch(10,200,null,false);
        assertThat(posted("update")).containsEntry("lavka_supplier",supplier).doesNotContainKeys("psu_catalog_suppliers","brands");
        assertThat(posted("create")).containsEntry("lavka_supplier",supplier);
        verify(woo).requireFullSyncSupplierSupport();
    }

    @Test void incompatibleTargetStopsBeforeDiffOrProductWrites() {
        doThrow(new IllegalStateException("WOO_FULL_SYNC_SUPPLIER_UNSUPPORTED")).when(woo).requireFullSyncSupplierSupport();
        assertThatThrownBy(()->service.runOneBatch(10,200,null,false)).hasMessageContaining("WOO_FULL_SYNC_SUPPLIER_UNSUPPORTED");
        verifyNoInteractions(cards,locations);
        verify(woo,never()).upsertProductsBatch(any());
    }

    @Test void supplierDryRunDoesNotWriteProducts() {
        diff(List.of(dto("KR-79406","80ml")),List.of());
        service.runOneBatch(10,200,null,true);
        verify(woo,never()).upsertProductsBatch(any());
    }
    @Test void knownPerItemFailureReachesReportWithoutRepostingSuccessfulItems() {
        diff(List.of(dto("KR-79406","80ml")),List.of());
        when(woo.upsertProductsBatch(any())).thenReturn(new WooApiClient.WooBatchResult(0,0,0,
                List.of("WOO_BATCH_ITEM_FAILED: update[0] lts_supplier_save_failed")));
        var result=service.runOneBatch(10,200,null,false);
        assertThat(result.errors()).containsExactly("WOO_BATCH_ITEM_FAILED: update[0] lts_supplier_save_failed");
        assertThat(result.updated()).isZero();
        verify(woo,times(1)).upsertProductsBatch(any());
    }
    static CardTovExportOutDto dto(String sku,String unit) {
        return new CardTovExportOutDto(sku," Test product ",null,unit," 12345 ",2d,1d,3d,4d,
                1,2d,"source description"," box ",null,12L,"","same-hash");
    }
}
