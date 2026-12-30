package org.example.proect.lavka.service;

import org.example.proect.lavka.client.LavkaLocationsClient;
import org.example.proect.lavka.client.WooApiClient;
import org.example.proect.lavka.dao.CardTovExportDao;
import org.example.proect.lavka.dao.wp.WpProductDao;
import org.example.proect.lavka.dto.CardTovExportDto;
import org.example.proect.lavka.dto.CardTovExportOutDto;
import org.example.proect.lavka.dto.SeenItem;
import org.example.proect.lavka.property.WooProperties;
import org.example.proect.lavka.service.category.WooCategoryService;
import org.example.proect.lavka.utils.FullSyncSku;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FullSyncSkuWhitespaceTest {
    static final String F7 = "ЯЯЖ-НАБОР НД №  7", F8 = "ЯЯЖ-НАБОР НД №  8";
    static final String W7 = "ЯЯЖ-НАБОР НД № 7", W8 = "ЯЯЖ-НАБОР НД № 8";
    final CardTovExportDao folio = mock(CardTovExportDao.class);
    final WpProductDao wp = mock(WpProductDao.class);
    final WooApiClient woo = mock(WooApiClient.class);
    final CardTovExportService cards = new CardTovExportService(folio, mock(WooCategoryService.class), wp);
    final SyncServiceImpl sync = new SyncServiceImpl(wp, cards, woo, mock(LavkaLocationsClient.class), new WooProperties());
    final List<String> source = new ArrayList<>(List.of(F7, F8));
    final List<SeenItem> target = new ArrayList<>(List.of(new SeenItem(W7, "old", 119576L, "publish", null)));

    static CardTovExportDto card(String sku) {
        var dto = new CardTovExportDto();
        dto.setSku(sku); dto.setName("Roubloff"); dto.setSupplier(""); dto.setStatus(1);
        return dto;
    }

    @BeforeEach void setup() {
        when(folio.listExportSkusForDraftGuard()).thenAnswer(i -> List.of("OTHER"));
        when(wp.listManagedSkusForDraftGuard()).thenReturn(List.of("OTHER", W7));
        when(wp.findPublicationTargets(any())).thenAnswer(i -> List.copyOf(target));
        when(folio.findBySkus(any())).thenAnswer(i -> source.stream()
                .filter(i.<Collection<String>>getArgument(0)::contains).map(FullSyncSkuWhitespaceTest::card).toList());
        when(folio.findFullSyncSkuAliases(any())).thenAnswer(i -> source.stream()
                .filter(s -> i.<Collection<String>>getArgument(0).contains(FullSyncSku.compact(s))).toList());
        when(wp.findFullSyncSkuAliases(any())).thenAnswer(i -> target.stream()
                .filter(s -> i.<Collection<String>>getArgument(0).contains(FullSyncSku.compact(s.sku()))).toList());
        when(wp.collectById(anyInt(),anyLong())).thenAnswer(i -> List.copyOf(target));
        when(wp.collectSeenWindow(anyInt(),any())).thenAnswer(i -> List.copyOf(target));
        when(wp.inventoryForSync()).thenAnswer(i -> List.copyOf(target));
        when(woo.withoutWriteRetries(any())).thenAnswer(i -> ((Supplier<?>)i.getArgument(0)).get());
        when(woo.upsertProductsBatchOnce(any())).thenReturn(new WooApiClient.WooBatchResult(1,1,0));
        when(woo.requireUnitAttributeId()).thenReturn(87L);
        when(woo.readProductAttributes(any())).thenReturn(Map.of(119576L, List.of()));
    }

    @Test @SuppressWarnings("unchecked")
    void nightlyChunkUpdatesOriginalWooIdAndCreatesOnlyTheOtherSet() {
        when(folio.listExportSkusForDraftGuard()).thenAnswer(i -> List.copyOf(source));
        var firstPage = sync.runDurableChunk(50,"!",false,false);
        assertThat(firstPage.nextAfter()).isEqualTo("A1");
        assertThat(sync.runDurableChunk(50,firstPage.nextAfter(),false,false).exhausted()).isTrue();
        var payload = ArgumentCaptor.forClass(Map.class);
        verify(woo,times(2)).upsertProductsBatchOnce(payload.capture());
        assertThat(payload.getAllValues().get(0).keySet()).containsExactly("update");
        assertThat(payload.getAllValues().get(1).keySet()).containsExactly("create");
        var updates = (List<Map<String,Object>>)payload.getAllValues().get(0).get("update");
        var creates = (List<Map<String,Object>>)payload.getAllValues().get(1).get("create");
        assertThat(updates).singleElement().satisfies(u -> assertThat(u)
                .containsEntry("id",119576L).doesNotContainKey("sku").doesNotContainValue("trash"));
        assertThat(creates).singleElement().satisfies(c -> assertThat(c).containsEntry("sku",W8));

        target.add(new SeenItem(W8,"old",119577L));
        var first = cards.diffPage("!",50,List.of(new CardTovExportService.ItemHash(W7,"old"),
                new CardTovExportService.ItemHash(W8,"old")));
        assertThat(first.toUpdateFull()).extracting(CardTovExportOutDto::sku).containsExactly(F7,F8);
        var again = cards.diffPage("!",50,first.toUpdateFull().stream().map(d ->
                new CardTovExportService.ItemHash(FullSyncSku.key(d.sku()),d.hash())).toList());
        assertThat(again.toUpdateFull()).isEmpty();
        assertThat(again.toDelete()).isEmpty();
        assertThat(again.toCreateFull()).isEmpty();
    }

    @Test void emptyWooTailDoesNotDuplicateAnAliasOutsideTheWindowAndKeepsRawCursor() {
        when(folio.findPage("!",1)).thenReturn(List.of(card(F7)));
        var diff = cards.diffPage("!",1,List.of());
        assertThat(diff.toCreateFull()).isEmpty();
        assertThat(diff.nextAfter()).isEqualTo(F7);
        assertThat(diff.last()).isFalse();
    }

    @Test void fullPageOfFilteredAliasesDoesNotSkipALaterRealCreation() {
        when(folio.findBetweenExcluding(eq("!"),any(),any(),anyInt())).thenReturn(List.of(card(F7),card(F8)));
        var seen = List.of(new CardTovExportService.ItemHash(W7,"old"));
        var diff = cards.diffPage("!",1,seen);
        assertThat(diff.toCreateFull()).isEmpty();
        assertThat(diff.last()).isFalse();
        assertThat(diff.nextAfter()).isEqualTo(F7);
        when(folio.findBetweenExcluding(eq(F7),any(),any(),anyInt())).thenReturn(List.of(card(F8)));
        assertThat(cards.diffPage(diff.nextAfter(),1,seen).toCreateFull())
                .extracting(CardTovExportOutDto::sku).containsExactly(F8);
    }

    @Test void twoRawFolioSkusOrTwoWooIdsAreNotSilentlyMerged() {
        source.add(W7);
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false)).hasMessageContaining("SKU_AMBIGUOUS");
        source.remove(W7);
        target.add(new SeenItem(F7,"",234L));
        when(wp.collectById(anyInt(),anyLong())).thenReturn(List.of(target.get(0)));
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false)).hasMessageContaining("SKU_AMBIGUOUS");
        verify(woo,never()).upsertProductsBatchOnce(any());
    }

    @Test void missingWordBoundaryIsNotAMatchButVetoesDeletion() {
        String compact = FullSyncSku.compact(W7);
        assertThat(FullSyncSku.key(compact)).isNotEqualTo(FullSyncSku.key(F7));
        assertThatThrownBy(() -> cards.diffPage("!",50,List.of(new CardTovExportService.ItemHash(compact,""))))
                .hasMessageContaining("DELETE_BLOCKED");
        assertThat(cards.diffPage("!",50,List.of(new CardTovExportService.ItemHash("REMOVED-1","")))
                .toDelete()).containsExactly("REMOVED-1");
        assertThat(FullSyncSku.key(" \t" + W8.replace("№ ", "№\u00a0\t") + "\r\n")).isEqualTo(W8);
    }

    @Test void sourceReappearanceOrReadFailureAtFinalCheckSendsNoBatch() {
        source.clear();
        // First resolve missing IDs, then check the diff, then recheck the outgoing payload.
        when(folio.findFullSyncSkuAliases(any())).thenReturn(List.of(),List.of(),List.of(F7));
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false)).hasMessageContaining("DELETE_BLOCKED");
        when(folio.findFullSyncSkuAliases(any())).thenThrow(new IllegalStateException("source offline"));
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false)).hasMessage("source offline");
        verify(woo,never()).upsertProductsBatchOnce(any());
    }

    @Test @SuppressWarnings("unchecked")
    void genuinelyAbsentSkuBecomesAnOwnedDraftWithNoOtherFieldChanges() {
        source.clear();
        when(woo.upsertProductsBatchOnce(any())).thenReturn(new WooApiClient.WooBatchResult(0,0,1));
        var result = sync.runDurableChunk(50,"!",false,false);
        assertThat(result.drafted()).isOne();
        assertThat(result.updated()).isZero();
        var payload = ArgumentCaptor.forClass(Map.class);
        verify(woo).upsertProductsBatchOnce(payload.capture());
        assertThat(payload.getValue()).containsOnlyKeys("update");
        assertThat((List<Map<String,Object>>)payload.getValue().get("update"))
                .containsExactly(Map.of("id",119576L,"status","draft","meta_data",List.of(
                        Map.of("key","_lavka_folio_auto_draft","value","v1:119576:"+W7))));
    }

    @Test @SuppressWarnings("unchecked")
    void disappearanceRepeatReturnAndRepeatKeepIdEvenWhenHashDidNotChange() {
        String hash = cards.diffPage("!",50,List.of(new CardTovExportService.ItemHash(W7, "old")))
                .toUpdateFull().get(0).hash();
        target.set(0,new SeenItem(W7, hash, 119576L, "publish", null));
        source.clear();
        assertThat(sync.runDurableChunk(50,"!",true,false).drafted()).isOne();
        verify(woo,never()).upsertProductsBatchOnce(any());
        sync.runDurableChunk(50,"!",false,false);
        target.set(0,new SeenItem(W7, hash, 119576L, "draft", "v1:119576:"+W7));
        assertThat(sync.runDurableChunk(50,"!",false,false).drafted()).isZero();
        source.add(F7);
        sync.runDurableChunk(50,"!",false,false);
        target.set(0,new SeenItem(W7, hash, 119576L, "publish", "0"));
        sync.runDurableChunk(50,"!",false,false);
        var sent = ArgumentCaptor.forClass(Map.class);
        verify(woo,times(2)).upsertProductsBatchOnce(sent.capture());
        assertThat(sent.getAllValues().get(1)).isEqualTo(Map.of("update",List.of(Map.of(
                "id",119576L,"status","publish","meta_data",List.of(Map.of("key","_lavka_folio_auto_draft","value","0"))))));
    }

    @Test @SuppressWarnings("unchecked")
    void manualDraftAndWrongOwnerAreNotPublishedEvenOnForce() {
        for (String marker : List.of("", "v1:888:"+W7, "v1:119576:OTHER")) {
            target.set(0,new SeenItem(W7,"old",119576L,"draft",marker));
            sync.runDurableChunk(50,"!",false,true);
        }
        var sent = ArgumentCaptor.forClass(Map.class);
        verify(woo,times(3)).upsertProductsBatchOnce(sent.capture());
        for (Map batch : sent.getAllValues()) {
            var update = ((List<Map<String,Object>>)batch.get("update")).get(0);
            assertThat(update).containsEntry("id",119576L).doesNotContainKeys("status","images","sku");
        }
    }

    @Test void incompleteCatalogAcrossPagesAbortsBeforeFirstWithdrawal() {
        source.clear();
        when(wp.listManagedSkusForDraftGuard()).thenReturn(List.of("OTHER",W7,"OTHER-PAGE"));
        assertThatThrownBy(() -> sync.runDurableChunk(1,"!",false,false))
                .hasMessageContaining("FULL_SYNC_DRAFT_LIMIT_EXCEEDED");
        when(folio.listExportSkusForDraftGuard()).thenReturn(List.of());
        assertThatThrownBy(() -> sync.runDurableChunk(1,"!",false,false))
                .hasMessageContaining("FULL_SYNC_DRAFT_LIMIT_EXCEEDED");
        verify(woo,never()).upsertProductsBatchOnce(any());
    }

    @Test void manualChangeDuringPreparationVetoesStatusWrite() {
        source.clear();
        when(wp.findPublicationTargets(any())).thenReturn(List.of(new SeenItem(W7,"old",119576L,"private",null)));
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false))
                .hasMessageContaining("FULL_SYNC_PUBLICATION_CHANGED");
        verify(woo,never()).upsertProductsBatchOnce(any());
    }

    @Test void legacyPathUsesOneStatusWriteAndDoesNotBisectUnknownOutcome() {
        source.clear();
        assertThat(sync.runOneBatch(10,50,"!",true).drafted()).isOne();
        when(woo.upsertProductsBatchOnce(any())).thenThrow(new IllegalStateException("response lost"));
        assertThatThrownBy(() -> sync.runOneBatch(10,50,"!",false)).hasMessageContaining("response lost");
        verify(woo, times(1)).upsertProductsBatchOnce(any());
        verify(woo, never()).upsertProductsBatch(any());
    }

    @Test void draftGuardCountsRealMissingKeysNotCountDeltaAndCapsLargeWithdrawals() {
        var all = java.util.stream.IntStream.range(0, 5000).mapToObj(i -> "SKU-" + i).toList();
        when(wp.listManagedSkusForDraftGuard()).thenReturn(all);
        when(folio.listExportSkusForDraftGuard()).thenReturn(all.subList(25,all.size()));
        cards.checkDraftCoverage();
        List<String> replaced = new ArrayList<>(all.subList(26,all.size()));
        for(int i=0;i<26;i++)replaced.add("NEW-" + i);
        when(folio.listExportSkusForDraftGuard()).thenReturn(replaced);
        assertThatThrownBy(cards::checkDraftCoverage).hasMessageContaining("FULL_SYNC_DRAFT_LIMIT_EXCEEDED");
        when(folio.listExportSkusForDraftGuard()).thenReturn(List.of("SKU-1", "SKU-1 "));
        assertThatThrownBy(cards::checkDraftCoverage).hasMessageContaining("FULL_SYNC_SKU_AMBIGUOUS");
    }

    @Test void additionsUseImmutablePositionsEvenWhenPreviousCreatesAreNowVisible() {
        target.clear();
        when(folio.listExportSkusForDraftGuard()).thenAnswer(i -> List.copyOf(source));
        var page = cards.diffAdditions("A1", 1);
        assertThat(page.last()).isFalse();
        assertThat(page.toCreateFull()).extracting(CardTovExportOutDto::sku).containsExactly(F7);
        target.add(new SeenItem(W7, "", 70L));
        Collections.reverse(source);
        var last = cards.diffAdditions(page.nextAfter(), 1);
        assertThat(last.last()).isTrue();
        assertThat(last.toCreateFull()).extracting(CardTovExportOutDto::sku).containsExactly(F8);
        source.remove(F8);
        assertThatThrownBy(() -> cards.diffAdditions(page.nextAfter(), 1)).hasMessageContaining("SOURCE_CHANGED");
        source.clear();
        assertThatThrownBy(() -> cards.diffAdditions("A1", 1)).hasMessageContaining("EMPTY_SOURCE");
    }

    @Test void boundaryOnlyWooAliasOutsideThePageIsNotCreatedOrSilentlyLinked() {
        target.clear();
        target.add(new SeenItem(FullSyncSku.compact(F7),"",99L));
        when(folio.findPage("!",1)).thenReturn(List.of(card(F7)));
        assertThatThrownBy(() -> cards.diffPage("!",1,List.of())).hasMessageContaining("SKU_AMBIGUOUS");
    }

    @Test void changedWooIdOrAnotherSpellingOutsideTheWindowVetoesEvenAnAbsentFolioSku() {
        source.clear();
        when(wp.collectById(anyInt(),anyLong())).thenReturn(List.of(target.get(0)));
        when(wp.inventoryForSync()).thenReturn(List.copyOf(target)); // concurrent change after snapshot
        target.set(0,new SeenItem(W7,"old",333L));
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false)).hasMessageContaining("DELETE_BLOCKED");
        target.set(0,new SeenItem(W7,"old",119576L));
        target.add(new SeenItem(F7,"old",333L));
        assertThatThrownBy(() -> sync.runDurableChunk(50,"!",false,false)).hasMessageContaining("DELETE_BLOCKED");
        verify(woo,never()).upsertProductsBatchOnce(any());
    }
}
