package org.example.proect.lavka.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.proect.lavka.property.WooProperties;
import org.slf4j.MDC;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import org.example.proect.lavka.client.LavkaLocationsClient;
import org.example.proect.lavka.client.WooApiClient;
import org.example.proect.lavka.dao.wp.WpProductDao;
import org.example.proect.lavka.dto.CardTovExportOutDto;
import org.example.proect.lavka.dto.SeenItem;
import org.example.proect.lavka.dto.sync.SyncRunResponse;
import org.example.proect.lavka.utils.FullSyncSku;
import org.example.proect.lavka.service.sync.AutoDraft;
import static org.example.proect.lavka.service.sync.FullSyncDiagnostic.at;
import static org.example.proect.lavka.service.sync.FullSyncDiagnostic.Stage.*;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SyncServiceImpl implements SyncService {

    public record AttachTask
            (String sku, Long knownId, String fileName
                    , String s3Key, String url, String mime) {}

    private final WpProductDao wpProductDao;
    private final CardTovExportService cardTovExportService;
    private final WooApiClient wooApiClient;
    private final LavkaLocationsClient lavkaLocationsClient;
    private final WooProperties props;

    private static final Marker OPS = MarkerFactory.getMarker("OPS");
    private static final Marker MISMATCH = MarkerFactory.getMarker("MISMATCH");

    @Override
    public org.example.proect.lavka.dto.sync.SyncChunkResult runDurableChunk(
            int size, String after, boolean dry, boolean force) {
        if (size < 1 || size > 100) throw new IllegalArgumentException("INVALID_CHUNK_SIZE");
        boolean adding = CatalogCursor.additions(after);
        List<SeenItem> raw = adding ? List.of() : at(READ_WOO_WINDOW,
                () -> wpProductDao.collectById(size + 1, CatalogCursor.afterId(after)));
        Map<String, Long> updateIdsBySku = indexWooUpdateIds(raw);
        List<SeenItem> seen = raw.stream().limit(size).toList();
        String checkpoint = adding ? after : at(READ_WOO_WINDOW, () ->
                CatalogCursor.advance(after, seen, raw.size() > size, wpProductDao::inventoryForSync));
        long unitId = at(CHECK_WOO_SCHEMA, () -> {
            wooApiClient.requireFullSyncSupplierSupport();
            return wooApiClient.requireUnitAttributeId();
        });
        var attributes = at(READ_WOO_ATTRIBUTES, () -> wooApiClient.readProductAttributes(
                seen.stream().map(SeenItem::postId).toList()));
        var diff = at(COMPARE_CATALOG, () -> wooApiClient.withoutWriteRetries(() ->
                seen.isEmpty() ? cardTovExportService.diffAdditions(checkpoint, size)
                        : cardTovExportService.compareExisting(seen.stream()
                .map(SyncServiceImpl::comparisonItem).toList(), force)));
        List<CardTovExportOutDto> updates = nzList(diff.toUpdateFull());
        List<CardTovExportOutDto> creates = nzList(diff.toCreateFull());
        List<String> deletes = nzList(diff.toDelete());
        Map<String, Long> ids = new LinkedHashMap<>();
        for (SeenItem item : seen) {
            Long previous = ids.putIfAbsent(item.sku(), item.postId());
            if (previous != null && !previous.equals(item.postId())) throw new IllegalStateException("WOO_PRODUCT_MATCH_AMBIGUOUS");
            previous = ids.putIfAbsent(FullSyncSku.key(item.sku()), item.postId());
            if (previous != null && !previous.equals(item.postId())) throw new IllegalStateException("WOO_PRODUCT_MATCH_AMBIGUOUS");
        }
        for (CardTovExportOutDto update : updates) {
            Long id = ids.get(FullSyncSku.key(update.sku()));
            if (id == null) throw new IllegalStateException("WOO_PRODUCT_MATCH_MISSING");
            ids.put(update.sku(), id);
        }
        Map<String, Object> payload = at(BUILD_WOO_BATCH, () ->
                buildWooBatchPayload(updates, creates, deletes, ids, updateIdsBySku, attributes, unitId, seen));
        if (!force) {
            var unitUpdates = at(READ_UNIT_BACKFILL, () -> unitOnlyUpdates(seen, updates, deletes, attributes, unitId));
            if (!unitUpdates.isEmpty()) {
                @SuppressWarnings("unchecked")
                var merged = new ArrayList<>((List<Map<String, Object>>)payload.getOrDefault("update", List.of()));
                merged.addAll(unitUpdates);
                payload.put("update", merged);
            }
        }
        int created = 0, updated = 0, drafted = 0;
        List<String> errors = new ArrayList<>();
        for (Map<String, Object> part : splitBatchPayload(payload, Math.min(25, props.getMaxBatchSize()))) {
            if (dry) {
                created += ((List<?>)part.getOrDefault("create", List.of())).size();
                drafted += AutoDraft.draftCount(part);
                updated += ((List<?>)part.getOrDefault("update", List.of())).size() - AutoDraft.draftCount(part);
                continue;
            }
            at(BUILD_WOO_BATCH, () -> verifyTransitions(part, seen));
            try {
                var result = wooApiClient.upsertProductsBatchOnce(part);
                if (result.errors().stream().anyMatch(e -> e.startsWith("WOO_BATCH_RESPONSE")))
                    throw new org.example.proect.lavka.service.sync.SyncOutcomeUnknownException(READ_BATCH_RECEIPT, null);
                created += result.createdCount(); updated += result.updatedCount(); drafted += result.draftedCount();
                errors.addAll(result.errors());
            } catch (org.example.proect.lavka.service.sync.SyncOutcomeUnknownException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new org.example.proect.lavka.service.sync.SyncOutcomeUnknownException(WRITE_WOO_PRODUCTS, e);
            }
        }
        if (!dry) {
            Map<Long, String> descriptions = new HashMap<>();
            updates.forEach(d -> collectCategoryDesc(descriptions, d.groupId(), d.grDescr()));
            creates.forEach(d -> collectCategoryDesc(descriptions, d.groupId(), d.grDescr()));
            if (!descriptions.isEmpty()) {
                try { lavkaLocationsClient.pushCategoryDescriptionsBatchOnce(descriptions); }
                catch (RuntimeException e) { throw new org.example.proect.lavka.service.sync.SyncOutcomeUnknownException(WRITE_CATEGORY_DESCRIPTIONS, e); }
            }
        }
        // An empty Woo window still needs the Folio tail, including a completely empty Woo catalogue.
        boolean exhausted = seen.isEmpty() && diff.last();
        return new org.example.proect.lavka.dto.sync.SyncChunkResult(seen.size() + creates.size(),
                created, updated, drafted, seen.isEmpty() ? diff.nextAfter() : checkpoint, exhausted, List.copyOf(errors));
    }

    @Override
    public SyncRunResponse runOneBatch(
            Integer limit,
            Integer pageSizeWoo,
            String startCursorAfter,
            Boolean dryRun
    ) {
        return runOneBatchInternal(limit, pageSizeWoo, startCursorAfter, dryRun, false);
    }

    @Override
    public SyncRunResponse forceRefreshOneBatch(
            Integer limit,
            Integer pageSizeWoo,
            String startCursorAfter,
            Boolean dryRun
    ) {
        return runOneBatchInternal(limit, pageSizeWoo, startCursorAfter, dryRun, true);
    }

    private SyncRunResponse runOneBatchInternal(
            Integer limit,
            Integer pageSizeWoo,
            String startCursorAfter,
            Boolean dryRun,
            boolean forceRefresh
    ) {
        final String reqId = java.util.UUID.randomUUID().toString();
        MDC.put("reqId", reqId);
        MDC.put("forceRefresh", String.valueOf(forceRefresh));
        // === 0. Входные параметры ===
        final int runLimit = (limit == null || limit < 1)
                ? 1_000_000_000 // условно бесконечно
                : limit;

        // это максимум, сколько diffPage за РАЗ имеет право нам вернуть,
        // не больше 1000 — как мы сами ограничиваем в diffPage

        final int diffChunkLimit = Math.min(runLimit, 1000);

        // сколько SKU Woo попадает в одно "окно сравнения"
        final int wooWindowSize = (pageSizeWoo == null || pageSizeWoo < 1)
                ? 200
                : Math.min(pageSizeWoo, 1000);

        final boolean isDry = (dryRun != null && dryRun);
        MDC.put("dry", String.valueOf(isDry));
        Map<Long, String> categoryDescMap = new HashMap<>();
        Long unitAttributeId = null; // run-local: never reuse a target Woo ID across environments/runs

        // === 1. Счётчики результата ===
        int totalProcessed = 0;
        int totalCreated   = 0;
        int totalUpdated   = 0;
        int totalDrafted   = 0;
        final List<String> allErrors = new ArrayList<>();

        // === 2. Глобальный курсор (переходит между окнами Woo)
        String globalCursorAfter = (startCursorAfter == null || startCursorAfter.isBlank())
                ? null
                : startCursorAfter;

        boolean stopeedByLimit = false;
        try {
            // ===== ВНЕШНИЙ ЦИКЛ =====
            while (true) {

                // Снимок перед началом обработки этого окна Woo
                final String windowStartCursor = globalCursorAfter;
                MDC.put("windowCursor", String.valueOf(windowStartCursor));

                // 2.1 Берём окно Woo начиная сразу после globalCursorAfter
                //     +1 чтобы понять "есть ли ещё дальше"
                List<SeenItem> windowRaw =
                        wpProductDao.collectSeenWindow(wooWindowSize + 1, globalCursorAfter);

                // Если вообще ничего нет -> Woo кончился, выходим полностью
                if (windowRaw.isEmpty()) {
                    break;
                }
                // Match the diff's SKU normalization without choosing between two Woo IDs.
                Map<String, Long> updateIdsBySku = indexWooUpdateIds(windowRaw);
                if (unitAttributeId == null) {
                    wooApiClient.requireFullSyncSupplierSupport();
                    unitAttributeId = wooApiClient.requireUnitAttributeId();
                }
                Map<Long, List<Map<String, Object>>> attributeSnapshot = wooApiClient.readProductAttributes(
                        windowRaw.stream().limit(wooWindowSize).map(SeenItem::postId).toList());

                // есть ли "хвост" дальше этого окна?
                boolean wooAlmostAtEnd = (windowRaw.size() <= wooWindowSize);

                // 3. готовим окно для diff (только sku + hash)
                List<CardTovExportService.ItemHash> windowForDiff = windowRaw.stream()
                        .limit(wooWindowSize)
                        .map(SyncServiceImpl::comparisonItem)
                        .toList();

                totalProcessed += windowForDiff.size();

                Map<String, Long> existingIdsBySku = windowRaw.stream()
                        .collect(Collectors.toMap(SeenItem::sku, SeenItem::postId, (a, b)->a));

                // invert to id->sku for logging
                Map<Long,String> id2sku = existingIdsBySku.entrySet().stream()
                        .filter(e -> e.getKey()!=null && e.getValue()!=null)
                        .collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey, (a,b)->a));
                org.example.proect.lavka.utils.LogCtx.ID2SKU.set(id2sku);

                // 2.2 В этом окне Woo мы будем крутить ВНУТРЕННИЙ ЦИКЛ,
                //     пока diffPage говорит, что есть ещё create'ов
                String innerAfterSku = globalCursorAfter;   // локальный курсор для diffPage
                boolean firstIterationForThisWindow = true; // чтобы не дублировать update/delete
                boolean windowFinished = false;             // станет true когда diff.last()==true
                // ===== ВНУТРЕННИЙ ЦИКЛ =====
                while (!windowFinished) {

                    MDC.put("innerAfter", String.valueOf(innerAfterSku));
                    // 2.2.1 Получаем дифф
                    CardTovExportService.DiffResult diff =
                            cardTovExportService.diffPage(
                                    innerAfterSku,
                                    diffChunkLimit,
                                    windowForDiff,
                                    forceRefresh
                            );

                    // разбор результата
                    List<String> toDelete = firstIterationForThisWindow ? nzList(diff.toDelete()): List.of();
                    List<CardTovExportOutDto> toUpdateFull = firstIterationForThisWindow ? nzList(diff.toUpdateFull()):List.of();
                    List<CardTovExportOutDto> toCreateFull = nzList(diff.toCreateFull());
                    List<Map<String, Object>> unitOnly = firstIterationForThisWindow && !forceRefresh
                            ? unitOnlyUpdates(windowRaw.stream().limit(wooWindowSize).toList(), toUpdateFull,
                                    toDelete, attributeSnapshot, unitAttributeId) : List.of();

                    // считаем, сколько всего штук в этой порции
                    int batchDel = firstIterationForThisWindow ? toDelete.size() : 0;
                    int batchUpd = firstIterationForThisWindow ? toUpdateFull.size() : 0;
                    int batchAdd = toCreateFull.size();
                    int batchProcessed = batchDel + batchUpd + batchAdd + unitOnly.size();

                    if (batchProcessed != 0) {
                        if (!isDry) {
                            for (CardTovExportOutDto dto : toUpdateFull) {
                                collectCategoryDesc(categoryDescMap, dto.groupId(), dto.grDescr());
                            }
                            for (CardTovExportOutDto dto : toCreateFull) {
                                collectCategoryDesc(categoryDescMap, dto.groupId(), dto.grDescr());
                            }
                        }

                        Map<String, Object> batchPayload = buildWooBatchPayload(
                                toUpdateFull, toCreateFull, toDelete, existingIdsBySku, updateIdsBySku,
                                attributeSnapshot, unitAttributeId, windowRaw.stream().limit(wooWindowSize).toList()
                        );
                        if (!unitOnly.isEmpty()) {
                            @SuppressWarnings("unchecked")
                            var updates = new ArrayList<>((List<Map<String, Object>>) batchPayload.getOrDefault("update", List.of()));
                            updates.addAll(unitOnly);
                            batchPayload.put("update", updates);
                        }
                        List<Map<String, Object>> subPayloads = splitBatchPayload(batchPayload, props.getMaxBatchSize());
                        if (isDry) {
                            totalCreated += batchAdd;
                            totalUpdated += batchUpd + unitOnly.size();
                            totalDrafted += AutoDraft.draftCount(batchPayload);
                        } else {
                            final AtomicInteger batchNo = new AtomicInteger(0);
                            int createdNow = 0, updatedNow = 0, draftedNow = 0;
                            for (Map<String, Object> sub : subPayloads) {
                                int no = batchNo.incrementAndGet();
                                MDC.put("batchNo", String.valueOf(no));

                                String skus = extractSkusFromBatch(sub);
                                log.info(OPS, "[sync.ops] upsert batch start size={} skus={}", countItems(sub), skus);

                                verifyTransitions(sub, windowRaw);
                                var res = postWithBisect(sub, 1, allErrors);

                                String skusCreated = extractSkusFromSection(sub, "create");
                                String skusUpdated = extractSkusFromSection(sub, "update");

                                log.info(OPS,
                                        "[sync.ops] upsert batch done created={} [{}] updated={} [{}] drafted={} size={}",
                                        res.createdCount(), skusCreated,
                                        res.updatedCount(), skusUpdated,
                                        res.draftedCount(),
                                        countItems(sub));

                                if (log.isDebugEnabled()) {
                                    debugListOps(sub);
                                }

                                createdNow += res.createdCount();
                                updatedNow += res.updatedCount();
                                draftedNow += res.draftedCount();
                            }
                            totalUpdated += updatedNow;
                            totalDrafted += draftedNow;
                            totalCreated += createdNow;

                            MDC.remove("batchNo"); // очистим ключ после подпакетов
                        }
                    }

                    // 2.2.3 Двигаем локальный курсор и смотрим флаги
                    innerAfterSku = diff.nextAfter();   // может стать последний созданный SKU
                    windowFinished = diff.last();       // true => мы ДОКОНЧАЛИ все create для этого окна
                    firstIterationForThisWindow = false;

                    MDC.remove("innerAfter");

                    // 2.2.4 Стоперы безопасности

                    // Если достигли общий лимит по запросу runLimit — выходим полностью
                    if (totalProcessed >= runLimit) {
                        stopeedByLimit = true;
                        break;
                    }

                    // Если diff не дал nextAfter (или не сдвинул):
                    // это значит мы застряли, смысла продолжать нет
                    if (innerAfterSku == null || innerAfterSku.isBlank()) {
                        windowFinished = true;
                    }
                    if (innerAfterSku != null
                            && innerAfterSku.equals(globalCursorAfter)) {
                        // это прям патологический случай - nextAfter не продвинуло нас от старта
                        windowFinished = true;
                    }
                } // конец внутреннего цикла по одному окну Woo

                // 2.3 После того как ДОГРУЗИЛИ ВСЕ create'ы в рамках этого окна Woo,
                //     мы должны сдвинуть глобальный курсор дальше,
                //     но чем? Ответ: innerAfterSku после последнего diff.
                //
                // Почему не maxSKU из windowRaw? Потому что diff.nextAfter, когда last=true,
                // сам делает "якорение" на originalMaxWoo.
                //
                // Т.е. innerAfterSku уже корректно указывает позицию, с которой следующее окно должно начинаться.
                globalCursorAfter = innerAfterSku;

                org.example.proect.lavka.utils.LogCtx.ID2SKU.remove();

                MDC.remove("windowCursor");

                // условия полного выхода:
                if (stopeedByLimit) {
                    break;
                }
                if (globalCursorAfter == null || globalCursorAfter.isBlank()) {
                    break;
                }
                if (Objects.equals(windowStartCursor, globalCursorAfter)) {
                    // курсор глобально не сдвинулся -> мы в тупике (ничего больше не отгружается)
                    break;
                }
                if (wooAlmostAtEnd) {
                    // Woo за этим окном уже практически пуст, некуда двигаться дальше
                    break;
                }
            } // конец внешнего цикла по окнам Woo
        } finally {
            log.info(OPS, "[sync.ops] summary processed={} created={} updated={} drafted={} nextAfter={} stoppedByLimit={}",
                    totalProcessed, totalCreated, totalUpdated, totalDrafted, globalCursorAfter, stopeedByLimit);

            MDC.clear();
        }
        if (!isDry && !categoryDescMap.isEmpty()) {
            try {
                lavkaLocationsClient.pushCategoryDescriptionsBatch(categoryDescMap);
            } catch (Exception e) {
                allErrors.add("catdesc_sync_failed: " + e.getMessage());
            }
        }
        // === 3. Ответ
        return new SyncRunResponse(
                true,
                totalProcessed,
                totalCreated,
                totalUpdated,
                totalDrafted,
                globalCursorAfter,
                stopeedByLimit, // "мы остановились по лимиту, то есть всё что могли"
                allErrors
        );
    }

    // чтобы не дублировать
    private static <T> List<T> nzList(List<T> in) {
        return (in == null) ? List.of() : in;
    }

    /**
     * Готовит тело для /wp-json/wc/v3/products/batch
     *
     *  {
     *    "create": [ {...}, {...} ],
     *    "update": [ {...}, {...} ]
     *  }
     *
     *  - toAdd    -> create[]
     *  - toUpd    -> update[]  (id если знаем; иначе sku)
     *  - toDelete -> update[]  (id/sku + status:"draft")
     *
     *  existingIdsBySku: карта sku -> product_id из Woo,
     *  собранная заранее из окна seen (wpProductDao.collectSeenWindowExtended).
     */
    private Map<String, Object> buildWooBatchPayload(
            List<CardTovExportOutDto> toUpd,
            List<CardTovExportOutDto> toAdd,
            List<String> toDelete,
            Map<String, Long> existingIdsBySku,
            Map<String, Long> updateIdsBySku,
            Map<Long, List<Map<String, Object>>> attributeSnapshot,
            long unitAttributeId,
            List<SeenItem> seen
    ) {

        toUpd    = (toUpd    == null) ? List.of() : toUpd;
        toAdd    = (toAdd    == null) ? List.of() : toAdd;
        toDelete = (toDelete == null) ? List.of() : toDelete;
        existingIdsBySku = (existingIdsBySku == null) ? java.util.Map.of() : existingIdsBySku;
        if (!toDelete.isEmpty()) cardTovExportService.verifyDeletionTargets(toDelete, existingIdsBySku);
        Map<Long, SeenItem> byId = new LinkedHashMap<>();
        for (SeenItem item : seen) byId.put(item.postId(), item);
        List<SeenItem> withdrawals = new ArrayList<>();
        for (String sku : toDelete) {
            SeenItem item = byId.get(existingIdsBySku.get(sku));
            if (item == null || !Objects.equals(sku, item.sku()) || item.postStatus() == null)
                throw new FullSyncSku.Conflict("FULL_SYNC_DRAFT_TARGET_UNKNOWN", sku);
            if ("publish".equals(item.postStatus())) withdrawals.add(item);
        }
        if (!withdrawals.isEmpty()) cardTovExportService.checkDraftCoverage();

        // ---------- create ----------
        java.util.List<java.util.Map<String,Object>> createList = new java.util.ArrayList<>();
        for (CardTovExportOutDto dto : toAdd) {
            if (dto == null) continue;

            Long knownId = null; // новых товаров в Woo ещё нет => id нет
            java.util.Map<String,Object> prod =
                    mapDtoToWooProduct(dto, false, knownId);
            addUnitAttribute(prod, dto.edinIzmer(), List.of(), unitAttributeId);

            // для create не указываем "id", Woo сам создаст
            createList.add(prod);
        }

        // ---------- update ----------
        java.util.List<java.util.Map<String,Object>> updateList = new java.util.ArrayList<>();

        // 2a. нормальные апдейты
        for (CardTovExportOutDto dto : toUpd) {
            if (dto == null) continue;

            Long knownId = null;
            if (dto.sku() != null) {
                knownId = updateIdsBySku.get(unitSkuKey(dto.sku()));
            }

            SeenItem item = byId.get(knownId);
            if (item == null) throw new IllegalStateException("WOO_PRODUCT_MATCH_MISSING");
            if (AutoDraft.owned(item) && dto.hash() != null && dto.hash().equals(item.hash())) {
                Map<String,Object> restore = new LinkedHashMap<>();
                restore.put("id", knownId);
                AutoDraft.restore(restore);
                updateList.add(restore);
                continue;
            }
            java.util.Map<String,Object> prod = mapDtoToWooProduct(dto, true, knownId);
            if (AutoDraft.owned(item)) AutoDraft.restore(prod);
            if (dto.edinIzmer() != null && !dto.edinIzmer().isBlank()) {
                var attributes = attributeSnapshot.get(knownId);
                if (attributes == null) throw new IllegalStateException("WOO_PRODUCT_ATTRIBUTES_UNAVAILABLE_FOR_UPDATE");
                addUnitAttribute(prod, dto.edinIzmer(), attributes, unitAttributeId);
            }

            updateList.add(prod);
        }

        for (SeenItem item : withdrawals) updateList.add(AutoDraft.withdraw(item));

        java.util.Map<String,Object> payload = new java.util.HashMap<>();
        if (!createList.isEmpty()) payload.put("create", createList);
        if (!updateList.isEmpty()) payload.put("update", updateList);

        return payload;
    }

    private List<Map<String, Object>> unitOnlyUpdates(List<SeenItem> window, List<CardTovExportOutDto> fullUpdates,
            List<String> deletes, Map<Long, List<Map<String, Object>>> attributes, long attributeId) {
        Set<String> handled = fullUpdates.stream().map(dto -> unitSkuKey(dto.sku())).collect(Collectors.toSet());
        deletes.forEach(sku -> handled.add(unitSkuKey(sku)));
        var candidates = window.stream().filter(item -> !handled.contains(unitSkuKey(item.sku())))
                .filter(item -> !WooUnitAttribute.hasValue(Objects.requireNonNull(attributes.get(item.postId()),
                        "WOO_PRODUCT_ATTRIBUTES_UNAVAILABLE"), attributeId)).toList();
        if (candidates.isEmpty()) return List.of();
        var units = cardTovExportService.findUnitsForSync(candidates.stream().map(SeenItem::sku).toList());
        var result = new ArrayList<Map<String, Object>>();
        for (var item : candidates) {
            String unit = units.get(unitSkuKey(item.sku()));
            if (unit == null || unit.isBlank()) continue;
            Map<String, Object> update = new LinkedHashMap<>();
            update.put("id", item.postId());
            addUnitAttribute(update, unit, attributes.get(item.postId()), attributeId);
            update.put("meta_data", List.of(Map.of("key", "_edin_izmer", "value", unit.trim())));
            result.add(update);
        }
        return result;
    }

    // Re-read only status transitions: a manual edit since the scan must veto the write.
    private boolean verifyTransitions(Map<String,Object> batch, List<SeenItem> seen) {
        if (!AutoDraft.hasTransition(batch)) return true;
        var ids = new HashSet<Long>();
        var withdrawals = new HashSet<Long>();
        for (Object value : (List<?>)batch.get("update")) {
            if (value instanceof Map<?,?> row && row.containsKey("status")) {
                long id = ((Number)row.get("id")).longValue();
                if (!ids.add(id)) throw new IllegalStateException("WOO_PRODUCT_MATCH_AMBIGUOUS");
                if ("draft".equals(row.get("status"))) withdrawals.add(id);
            }
        }
        var expected = seen.stream().filter(s -> ids.contains(s.postId())).toList();
        var current = wpProductDao.findPublicationTargets(ids);
        if (expected.size() != ids.size() || current.size() != ids.size()
                || !new HashSet<>(expected).equals(new HashSet<>(current))) {
            throw new IllegalStateException("FULL_SYNC_PUBLICATION_CHANGED");
        }
        if (!withdrawals.isEmpty()) cardTovExportService.assertAbsentBeforeDeletion(current.stream()
                .filter(s -> withdrawals.contains(s.postId())).map(SeenItem::sku).toList());
        return true;
    }

    // A reappearing card may have an unchanged _ms_hash. Force a fresh source match in that case.
    private static CardTovExportService.ItemHash comparisonItem(SeenItem item) {
        return new CardTovExportService.ItemHash(item.sku(),
                AutoDraft.owned(item) || item.hash() == null ? "" : item.hash());
    }

    private static String unitSkuKey(String sku) { return FullSyncSku.key(sku); }

    static Map<String, Long> indexWooUpdateIds(List<SeenItem> window) {
        Map<String, Long> ids = new LinkedHashMap<>();
        for (var item : window) {
            if (item.sku() == null || item.postId() == null) continue;
            String key = unitSkuKey(item.sku());
            Long previous = ids.putIfAbsent(key, item.postId());
            if (previous != null && !previous.equals(item.postId())) {
                throw new IllegalStateException("WOO_PRODUCT_MATCH_AMBIGUOUS: sku=" + key
                        + "; productIds=" + previous + "," + item.postId());
            }
        }
        return ids;
    }
    private static void addUnitAttribute(Map<String, Object> product, String unit,
            List<Map<String, Object>> attributes, long attributeId) {
        if (unit != null && !unit.isBlank())
            product.put("attributes", WooUnitAttribute.merge(attributes, attributeId, unit.trim()));
    }

    /**
     * Преобразует нашу карточку (DTO из MSSQL) в структуру товара WooCommerce.
     *
     * knownId   - если товар уже существует в Woo, это его product_id.
     *             Если не null -> кладём "id": knownId, чтобы Woo понял что это update.
     *
     * forUpdate  - просто флажок для логики, если вдруг потом захочешь вести себя по-разному
     *              при create vs update (например картинки не трогать на update).
     */
    private java.util.Map<String,Object> mapDtoToWooProduct(
            CardTovExportOutDto dto,
            boolean forUpdate,
            Long knownId
    ) {
        java.util.Map<String,Object> m = new java.util.HashMap<>();

        if (dto.supplier() == null) throw new IllegalStateException("FOLIO_SUPPLIER_UNAVAILABLE");
        m.put("lavka_supplier", dto.supplier());

        // Если знаем id товара в Woo - ставим
        if (knownId != null && knownId > 0) {
            m.put("id", knownId);
        } else {
            // иначе Woo будет матчить по sku
            if (dto.sku() != null && !dto.sku().isBlank()) {
                m.put("sku", FullSyncSku.key(dto.sku()));
            }
        }

        // Название
        if (dto.name() != null && !dto.name().isBlank()) {
            m.put("name", dto.name().trim());
        }

        // Контент (описание)
        if (dto.description() != null && !dto.description().isBlank()) {
            m.put("description", dto.description());
        }

        // Статус публикации и видимость каталога Woo.
        // post_status не используем как признак скрытия: DEPARTAM управляет catalog_visibility.
        {
            Integer srcStatus = dto.status();
            if (!forUpdate) m.put("status", "publish");
            m.put("catalog_visibility",
                    srcStatus != null && srcStatus.intValue() == 1 ? "visible" : "hidden");
        }

        // Woo's standard fields use target-store units. Send the original g/mm separately.
        Map<String,Double> measurements = new LinkedHashMap<>();
        if (dto.weight() != null) measurements.put("weight", dto.weight());
        if (dto.length() != null) measurements.put("length", dto.length());
        if (dto.width() != null) measurements.put("width", dto.width());
        if (dto.height() != null) measurements.put("height", dto.height());
        if (!measurements.isEmpty()) m.put("lavka_folio_measurements", measurements);

        // Категория
        if (dto.groupId() != null && dto.groupId() > 0) {
            java.util.List<java.util.Map<String,Object>> cats = new java.util.ArrayList<>();
            java.util.Map<String,Object> catObj = new java.util.HashMap<>();
            catObj.put("id", dto.groupId());
            cats.add(catObj);
            m.put("categories", cats);
        }
        // --- meta_data ---
        java.util.List<java.util.Map<String,Object>> meta = new java.util.ArrayList<>();

        // 1) контрольная сумма карточки, чтобы Woo-side плагин мог понять что мы уже налили
        if (dto.hash() != null && !dto.hash().isBlank()) {
            java.util.Map<String,Object> md = new java.util.HashMap<>();
            md.put("key", "_ms_hash");
            md.put("value", dto.hash());
            meta.add(md);
        }

        // 2) GTIN (штрихкод) -> _wc_gtin_code
        if (dto.globalUniqueId() != null && !dto.globalUniqueId().isBlank()) {
            java.util.Map<String,Object> md = new java.util.HashMap<>();
            md.put("key", "_wc_gtin_code");
            md.put("value", dto.globalUniqueId().trim());
            meta.add(md);
        }

        // 3) Размеры/упаковка
        if (dto.edinIzmer() != null && !dto.edinIzmer().isBlank()) {
            java.util.Map<String,Object> md = new java.util.HashMap<>();
            md.put("key", "_edin_izmer");
            md.put("value", dto.edinIzmer().trim());
            meta.add(md);
        }
        if (dto.razmIzmer() != null && !dto.razmIzmer().isBlank()) {
            java.util.Map<String,Object> md = new java.util.HashMap<>();
            md.put("key", "_razm_izmer");
            md.put("value", dto.razmIzmer().trim());
            meta.add(md);
        }
        if (dto.vesEdinic() != null) {
            java.util.Map<String, Object> md = new java.util.HashMap<>();
            md.put("key", "_ves_edinic");
            md.put("value", String.format(java.util.Locale.US, "%.3f", dto.vesEdinic()));
            meta.add(md);
        }

        if (!meta.isEmpty()) {
            m.put("meta_data", meta);
        }

        return m;
    }

    private static void collectCategoryDesc(
            Map<Long,String> acc,
            Long groupId,
            String grDescr
    ) {
        if (groupId == null || groupId <= 0) return;
        if (grDescr == null || grDescr.isBlank()) return;
        acc.put(groupId, grDescr);
    }


    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
    /**
     * Разбивает большой batch-пакет WooCommerce (/products/batch)
     * на подсписки не более maxBatchSize элементов (create+update).
     *
     * Пример:
     *   payload = { "create":[...120 шт...], "update":[...30 шт...] }
     *   splitBatchPayload(payload, 100)
     *   → вернёт список из 2 подпакаетов (100 и 50 элементов)
     */
    private List<Map<String, Object>> splitBatchPayload(Map<String, Object> payload, int maxBatchSize) {
        if (payload == null || payload.isEmpty()) return List.of();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> createList = (List<Map<String, Object>>) payload.getOrDefault("create", List.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> updateList = (List<Map<String, Object>>) payload.getOrDefault("update", List.of());
        if (payload.containsKey("delete")) throw new IllegalArgumentException("FULL_SYNC_DELETE_FORBIDDEN");

        List<Map<String, Object>> result = new ArrayList<>();

        // объединяем всё в единую очередь с пометкой типа
        List<Map.Entry<String, Map<String, Object>>> all = new ArrayList<>();
        createList.forEach(m -> all.add(Map.entry("create", m)));
        updateList.forEach(m -> all.add(Map.entry("update", m)));

        for (int i = 0; i < all.size(); i += maxBatchSize) {
            int end = Math.min(i + maxBatchSize, all.size());
            List<Map.Entry<String, Map<String, Object>>> sub = all.subList(i, end);

            Map<String, Object> subPayload = new HashMap<>();
            List<Map<String, Object>> subCreate = new ArrayList<>();
            List<Map<String, Object>> subUpdate = new ArrayList<>();

            for (var e : sub) {
                switch (e.getKey()) {
                    case "create" -> subCreate.add(e.getValue());
                    case "update" -> subUpdate.add(e.getValue());
                }
            }

            if (!subCreate.isEmpty()) subPayload.put("create", subCreate);
            if (!subUpdate.isEmpty()) subPayload.put("update", subUpdate);

            result.add(subPayload);
        }

        return result;
    }


    private WooApiClient.WooBatchResult postWithBisect(Map<String,Object> sub, int minSize,
                                                       List<String> allErrors) {
        if (AutoDraft.hasTransition(sub)) {
            // A transport failure may follow a committed status change. Do not retry or bisect.
            var result = wooApiClient.upsertProductsBatchOnce(sub);
            if (result.errors().stream().anyMatch(e -> e.startsWith("WOO_BATCH_RESPONSE")))
                throw new org.example.proect.lavka.service.sync.SyncOutcomeUnknownException(READ_BATCH_RECEIPT, null);
            allErrors.addAll(result.errors());
            return result;
        }
        try {
            var result = wooApiClient.upsertProductsBatch(sub);
            // HTTP 200 can contain individual Woo errors. Do not retry confirmed successes.
            allErrors.addAll(result.errors());
            return result;
        } catch (Exception e) {
            // соберём список sku/id для лога
            String skus = extractSkusFromBatch(sub);
            // если уже слишком мелко — логируем и сдаёмся
            int total = countItems(sub);
            log.warn(MISMATCH, "[sync.mismatch] woo_batch_failed size={} skus={} msg={}", total, skus);
            if (total <= minSize) {
                allErrors.add("woo_batch_failed(final "+total+"): " + e.getMessage()
                        + " skus=[" + skus + "]");
                log.warn(MISMATCH, "[sync.mismatch] final-fail size={} skus={} err", total, skus);
                return new WooApiClient.WooBatchResult(0,0,0);
            }
            // делим пополам
            var halves = splitInHalf(sub);
            var r1 = postWithBisect(halves.get(0), minSize, allErrors);
            var r2 = postWithBisect(halves.get(1), minSize, allErrors);
            return new WooApiClient.WooBatchResult(r1.createdCount()+r2.createdCount(),
                    r1.updatedCount()+r2.updatedCount(), r1.draftedCount()+ r2.draftedCount());
        }
    }

    @SuppressWarnings("unchecked")
    private String extractSkusFromBatch(Map<String,Object> payload){
        List<Map<String,Object>> c = (List<Map<String,Object>>) payload.getOrDefault("create", List.of());
        List<Map<String,Object>> u = (List<Map<String,Object>>) payload.getOrDefault("update", List.of());
        List<String> out = new ArrayList<>();

        Map<Long,String> id2sku = org.example.proect.lavka.utils.LogCtx.ID2SKU.get();

        for (var m: c) {
            String sku = valAsString(m.get("sku"));
            if (sku == null) sku = skuFromIdMap(m.get("id"), id2sku);
            out.add(sku != null ? sku : valAsString(m.get("id")));
        }
        for (var m: u) {
            String sku = valAsString(m.get("sku"));
            if (sku == null) sku = skuFromIdMap(m.get("id"), id2sku);
            out.add(sku != null ? sku : valAsString(m.get("id")));
        }
        return String.join(",", out);
    }

    @SuppressWarnings("unchecked")
    private String extractSkusFromSection(Map<String, Object> payload, String section) {
        List<Map<String, Object>> list = (List<Map<String, Object>>) payload.getOrDefault(section, List.of());
        List<String> out = new ArrayList<>();
        Map<Long, String> id2sku = org.example.proect.lavka.utils.LogCtx.ID2SKU.get();
        for (var m : list) {
            String sku = valAsString(m.get("sku"));
            if (sku == null) sku = skuFromIdMap(m.get("id"), id2sku);
            out.add(sku != null ? sku : valAsString(m.get("id")));
        }
        return String.join(",", out);
    }


    private static String valAsString(Object o){
        return (o == null) ? null : String.valueOf(o);
    }
    private static String skuFromIdMap(Object idObj, Map<Long,String> id2sku){
        if (idObj == null || id2sku == null) return null;
        try {
            long id = Long.parseLong(String.valueOf(idObj));
            return id2sku.get(id);
        } catch (NumberFormatException ignore) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private int countItems(Map<String,Object> payload){
        return ((List<?>)payload.getOrDefault("create", List.of())).size()
                + ((List<?>)payload.getOrDefault("update", List.of())).size();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String,Object>> splitInHalf(Map<String,Object> payload){
        List<Map.Entry<String, Map<String,Object>>> all = new ArrayList<>();
        ((List<Map<String,Object>>)payload.getOrDefault("create", List.of()))
                .forEach(m -> all.add(Map.entry("create", m)));
        ((List<Map<String,Object>>)payload.getOrDefault("update", List.of()))
                .forEach(m -> all.add(Map.entry("update", m)));

        int mid = Math.max(1, all.size()/2);
        return List.of(rebuildPayload(all.subList(0, mid)),
                rebuildPayload(all.subList(mid, all.size())));
    }

    private Map<String,Object> rebuildPayload(List<Map.Entry<String, Map<String,Object>>> items){
        Map<String,Object> p = new HashMap<>();
        List<Map<String,Object>> c = new ArrayList<>(), u = new ArrayList<>();
        for (var e: items) {
            switch (e.getKey()) {
                case "create" -> c.add(e.getValue());
                case "update" -> u.add(e.getValue());
            }
        }
        if (!c.isEmpty()) p.put("create", c);
        if (!u.isEmpty()) p.put("update", u);
        return p;
    }

    @SuppressWarnings("unchecked")
    private void debugListOps(Map<String,Object> sub){
        try {
            List<Map<String,Object>> c = (List<Map<String,Object>>) sub.getOrDefault("create", List.of());
            List<Map<String,Object>> u = (List<Map<String,Object>>) sub.getOrDefault("update", List.of());
            for (var m: c) log.debug(OPS, "[sync.ops] CREATE sku={} id?={}", m.get("sku"), m.get("id"));
            for (var m: u) {
                String st = String.valueOf(m.getOrDefault("status", ""));
                if ("draft".equals(st)) log.debug(OPS, "[sync.ops] DRAFT  sku/id={}/{}", m.get("sku"), m.get("id"));
                else if ("trash".equals(st)) log.debug(OPS, "[sync.ops] TRASH  sku/id={}/{}", m.get("sku"), m.get("id"));
                else                         log.debug(OPS, "[sync.ops] UPDATE sku/id={}/{}", m.get("sku"), m.get("id"));
            }
        } catch (Exception ignore) {}
    }
}
