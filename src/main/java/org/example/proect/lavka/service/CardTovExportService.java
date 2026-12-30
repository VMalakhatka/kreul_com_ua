package org.example.proect.lavka.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.proect.lavka.dao.CardTovExportDao;
import org.example.proect.lavka.dao.wp.WpProductDao;
import org.example.proect.lavka.dto.CardTovExportDto;
import org.example.proect.lavka.dto.CardTovExportOutDto;
import org.example.proect.lavka.service.category.WooCategoryService;
import org.example.proect.lavka.utils.category.CatPathUtil;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import org.slf4j.Marker;
import org.slf4j.MarkerFactory;

import org.example.proect.lavka.utils.FullSyncHash;
import org.example.proect.lavka.utils.OrderedWork;
import org.example.proect.lavka.utils.FullSyncSku;
import org.example.proect.lavka.dto.SeenItem;
import org.example.proect.lavka.service.sync.FullSyncDiagnostic;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class CardTovExportService {

    private final CardTovExportDao dao;
    private final WooCategoryService wooCategoryService;
    private final WpProductDao wpProductDao;
    private OrderedWork.Lane cardWorkers = new OrderedWork.Lane("catalog-compute", 1, 8);

    @org.springframework.beans.factory.annotation.Value("${lavka.catalog.compute-workers:1}")
    void setCardWorkers(int workers) {
        cardWorkers = new OrderedWork.Lane("catalog-compute", workers, 8);
    }

    private List<CardTovExportOutDto> mapCards(List<CardTovExportDto> cards, Map<String, Long> ids) {
        // Categories are already resolved on the owner thread. No Woo/JDBC operations in the pool.
        if (cards.size() < 32) return cards.stream().map(d -> withHash(mapWithGroupCached(d, ids))).toList();
        return cardWorkers.run(work -> List.copyOf(work.map(cards, d -> withHash(mapWithGroupCached(d, ids)))));
    }

    private static final Marker OPS = MarkerFactory.getMarker("OPS");
    private static final Marker MISMATCH = MarkerFactory.getMarker("MISMATCH");

    // ====== вход от фронта (без изменений) ======
    public record ItemHash(String sku, @Nullable String hash) {}

    // 🔁 НОВЫЙ ответ: только полный список карточек + пагинация
    public record DiffResult(
            String nextAfter,
            boolean last,
            List<CardTovExportOutDto> toUpdateFull,
            List<String> toDelete,
            List<CardTovExportOutDto> toCreateFull
    ) {}

    // ====== Публичные методы ======

    /** Read units for the current sync window only, without category mapping or hash changes. */
    public Map<String, String> findUnitsForSync(Collection<String> skus) {
        if (skus.isEmpty()) return Map.of();
        if (skus.size() > 1000) throw new IllegalArgumentException("Unit lookup exceeds sync window");
        Map<String, String> units = new LinkedHashMap<>();
        for (CardTovExportDto dto : matchedSourceCards(skus)) {
            if (dto.getEDIN_IZMER() != null && !dto.getEDIN_IZMER().isBlank())
                units.put(FullSyncSku.key(dto.getSku()), dto.getEDIN_IZMER().trim());
        }
        checkUpdateAliases(units.keySet());
        return units;
    }

    /** Старая страничная выдача — без изменений (только добавьте hash в out DTO) */
    public PageResult page(String afterSku, int limit) {
        long t0 = System.currentTimeMillis();
        log.info(OPS, "[export.page] req afterSku={} limit={}", afterSku, limit);
        try {
            List<CardTovExportDto> items = dao.findPage(afterSku, limit);
            Map<String, Long> idsByHash = ensureCategoriesForDtos(items);
            log.debug(OPS, "[export.page] ensuredCategories paths={} ids={}", items.stream().filter(d -> !levelsOf(d).isEmpty()).count(), idsByHash.size());

            List<CardTovExportOutDto> mapped = mapCards(items, idsByHash);

            String nextAfter = mapped.isEmpty() ? null : mapped.get(mapped.size() - 1).sku();
            boolean lastPage = mapped.isEmpty() || mapped.size() < Math.max(1, limit);
            long dt = System.currentTimeMillis() - t0;
            log.info(OPS, "[export.page] res size={} nextAfter={} last={} ms={}", mapped.size(), nextAfter, lastPage, dt);
            return new PageResult(mapped, nextAfter, lastPage);
        } catch (Exception e) {
            // В error включаем исключение, в info/debug не прокидываем e
            log.error("[export.page.error] afterSku={} limit={} msg={}", afterSku, limit, e.toString(), e);
            throw e;
        }
    }

    public DiffResult diffPage(String afterSku, int limit, List<ItemHash> seen) {
        var result = diffPage(afterSku, limit, seen, false);
        // The standalone diff is also consumed by an older WordPress client.
        if (!result.toDelete().isEmpty()) checkDraftCoverage();
        return result;
    }

    public DiffResult diffPage(String afterSku, int limit, List<ItemHash> seen, boolean forceRefresh) {
        return diffPage(afterSku, limit, seen, forceRefresh, false);
    }

    DiffResult compareExisting(List<ItemHash> seen, boolean forceRefresh) {
        if (seen.isEmpty()) throw new IllegalArgumentException("EMPTY_WOO_WINDOW");
        return diffPage(null, seen.size(), seen, forceRefresh, true);
    }

    // Advance on the complete, deterministic source list, never on a shrinking set of missing SKUs.
    DiffResult diffAdditions(String cursor, int limit) {
        var source = new ArrayList<>(dao.listExportSkusForDraftGuard());
        if (source.isEmpty()) throw new FullSyncSku.Conflict("FULL_SYNC_EMPTY_SOURCE", "source");
        uniqueKeys(source);
        Collections.sort(source);
        String fingerprint = CatalogCursor.sourceFingerprint(source);
        int index = 0;
        if (!CatalogCursor.ADD.equals(cursor)) {
            String[] parts = cursor.split("\\.");
            index = Integer.parseInt(parts[1]);
            if (index >= source.size() || !fingerprint.equals(parts[2]))
                throw new FullSyncSku.Conflict("FULL_SYNC_SKU_SOURCE_CHANGED", "source");
        }
        Set<String> existing = uniqueKeys(wpProductDao.inventoryForSync().stream().map(SeenItem::sku).toList());
        List<String> missing = new ArrayList<>();
        while (index < source.size() && missing.size() < limit) {
            String sku = source.get(index++);
            if (!existing.contains(FullSyncSku.key(sku))) missing.add(sku);
        }
        boolean last = index == source.size();
        String next = "A1." + index + "." + fingerprint;
        Set<String> occupied = existingCreateKeys(missing);
        missing.removeIf(sku -> occupied.contains(FullSyncSku.key(sku)));
        if (missing.isEmpty()) return new DiffResult(next, last, List.of(), List.of(), List.of());
        var cards = matchedSourceCards(missing);
        if (cards.size() != missing.size())
            throw new FullSyncSku.Conflict("FULL_SYNC_SKU_SOURCE_CHANGED", "cards");
        return new DiffResult(next, last, List.of(), List.of(),
                mapCards(cards, ensureCategoriesForDtos(cards)));
    }

    private DiffResult diffPage(String afterSku, int limit, List<ItemHash> seen, boolean forceRefresh,
                                boolean wooOnly) {
        long t0 = System.currentTimeMillis();
        int seenSize = (seen == null ? 0 : (int) seen.stream().filter(Objects::nonNull).count());
        log.info(OPS, "[export.diff] req afterSku={} limit={} seen={} forceRefresh={}",
                afterSku, limit, seenSize, forceRefresh);
        try {
            // 1) Собрали норм-представление Woo
            List<String> wooSkusRaw = (seen == null ? List.<ItemHash>of() : seen).stream()
                    .filter(it -> it != null && notBlank(it.sku()))
                    .map(ItemHash::sku)
                    .toList();

            Map<String, String> wooHashByNorm = (seen == null ? List.<ItemHash>of() : seen).stream()
                    .filter(it -> it != null && notBlank(it.sku()))
                    .collect(Collectors.toMap(
                            it -> FullSyncSku.key(it.sku()),
                            it -> nz(it.hash()),
                            (a, b) -> a
                    ));

            List<String> wooSkusNorm = new ArrayList<>(wooHashByNorm.keySet());
            Collections.sort(wooSkusNorm);

            final String anchorRaw = wooSkusRaw.stream().max(Comparator.comparing(CardTovExportService::nz)).orElse(null);

            // norm → raw (для возврата RAW в toDelete и для якоря nextAfter)
            Map<String, String> normToRaw = new HashMap<>();
            for (String raw : wooSkusRaw) {
                String previous = normToRaw.putIfAbsent(FullSyncSku.key(raw), raw);
                if (previous != null && !previous.equals(raw)) throw ambiguous(raw);
            }

            // Пустое окно Woo → обычная страница
            if (wooSkusNorm.isEmpty()) {
                if (wooOnly) throw new IllegalStateException("EMPTY_WOO_KEYS");
                log.info(OPS, "[export.diff] woo-empty → fallback to page()");
                var page = page(afterSku, limit);
                long dtEmpty = System.currentTimeMillis() - t0;
                log.info(OPS, "[export.diff] res(last={}, nextAfter={}, create={}, update={}, delete={}) ms={}", page.last(), page.nextAfter(), page.items().size(), 0, 0, dtEmpty);
                Set<String> existing = existingCreateKeys(page.items().stream().map(CardTovExportOutDto::sku).toList());
                return new DiffResult(page.nextAfter(), page.last(), List.of(), List.of(), page.items().stream()
                        .filter(item -> !existing.contains(FullSyncSku.key(item.sku()))).toList());
            }

            // 2) MS снимок по RAW-списку
            List<CardTovExportDto> fromMsByIn = matchedSourceCards(wooSkusRaw);
            Set<String> foundInMsNorm = fromMsByIn.stream()
                    .map(CardTovExportDto::getSku)
                    .map(FullSyncSku::key)
                    .collect(Collectors.toSet());

            // toDelete: те норм-SKU, которых нет в MS
            List<String> toDeleteRaw = wooSkusNorm.stream()
                    .filter(norm -> !foundInMsNorm.contains(norm))
                    .map(normToRaw::get)
                    .filter(Objects::nonNull)
                    .toList();

            if (!toDeleteRaw.isEmpty()) {
                assertAbsentBeforeDeletion(toDeleteRaw); // Also protects callers of the standalone diff endpoint.
                List<String> sample = toDeleteRaw.size() > 20 ? toDeleteRaw.subList(0, 20) : toDeleteRaw;
                log.warn(MISMATCH, "[export.diff] toDelete count={} sample={}", toDeleteRaw.size(), sample);
            }

            // ❗️Остаток окна Woo после удаления
            Set<String> remainingNorm = new LinkedHashSet<>(wooSkusNorm);
            remainingNorm.removeAll(toDeleteRaw.stream().map(FullSyncSku::key).collect(Collectors.toSet()));

            if (remainingNorm.isEmpty()) {
                if (wooOnly) return new DiffResult(null, true, List.of(), toDeleteRaw, List.of());
                // Если после удаления никого не осталось → нет UPDATE, только ADD
                int cap = Math.min(1000, Math.max(1, limit));
                int capPlus1 = cap + 1;

                // Берём кандидатов на ADD без SQL-exclude, фильтруем в Java по норм-ключам
                List<CardTovExportDto> addRawDtos =
                        (afterSku == null || afterSku.isEmpty())
                                ? dao.findPage(null, capPlus1)
                                : dao.findGreaterThan(afterSku, capPlus1);
                boolean moreCreates = addRawDtos.size() >= cap;
                if (moreCreates) addRawDtos = addRawDtos.subList(0, cap);
                String lastRead = addRawDtos.isEmpty() ? null : addRawDtos.get(addRawDtos.size() - 1).getSku();
                if (!addRawDtos.isEmpty())
                    addRawDtos = filterCreatesThatAlreadyExistInWooDtos(addRawDtos);

                addRawDtos = addRawDtos.stream()
                        .filter(d -> !wooHashByNorm.containsKey(FullSyncSku.key(d.getSku())))
                        .toList();

                Map<String, Long> idsByHashAdd = ensureCategoriesForDtos(addRawDtos);
                List<CardTovExportOutDto> toCreateFull = mapCards(addRawDtos, idsByHashAdd);

                String nextAfter2 = moreCreates ? lastRead : maxSku(lastRead, anchorRaw);
                boolean last2 = !moreCreates;

                long dt = System.currentTimeMillis() - t0;
                log.info(OPS, "[export.diff] res(last={}, nextAfter={}, create={}, update={}, delete={}) ms={}", last2, nextAfter2, toCreateFull.size(), 0, toDeleteRaw.size(), dt);
                return new DiffResult(nextAfter2, last2, List.of(), toDeleteRaw, toCreateFull);
            }

            // === UPDATE-путь: работаем по ОСТАТКУ ===
            Map<String, Long> idsByHashForSeen = ensureCategoriesForDtos(fromMsByIn);
            List<CardTovExportOutDto> msSnapshot = mapCards(fromMsByIn, idsByHashForSeen);

            Map<String, CardTovExportOutDto> msByNorm = msSnapshot.stream()
                    .collect(Collectors.toMap(o -> FullSyncSku.key(o.sku()), x -> x));

            List<CardTovExportOutDto> toUpdateFull = remainingNorm.stream()
                    .map(msByNorm::get)
                    .filter(Objects::nonNull)
                    .filter(o -> forceRefresh || !Objects.equals(o.hash(), wooHashByNorm.get(FullSyncSku.key(o.sku()))))
                    .toList();
            checkUpdateAliases(toUpdateFull.stream().map(CardTovExportOutDto::sku).toList());
            if (wooOnly) return new DiffResult(null, true, toUpdateFull, toDeleteRaw, List.of());

            if (!toUpdateFull.isEmpty()) {
                List<CardTovExportOutDto> sampleUp = toUpdateFull.size() > 20 ? toUpdateFull.subList(0, 20) : toUpdateFull;
                List<String> sampleUpSkus = sampleUp.stream().map(CardTovExportOutDto::sku).toList();
                log.warn(MISMATCH, "[export.diff] toUpdate count={} sampleSkus={}", toUpdateFull.size(), sampleUpSkus);
            }

            // ADD: также без SQL-exclude, фильтр по norm в Java
            int cap = Math.min(1000, Math.max(1, limit));
            int capPlus1 = cap + 1;
            List<CardTovExportOutDto> toCreateFull;
            {
                Set<String> presentNorm = new HashSet<>(wooSkusNorm);

                List<CardTovExportDto> addRawDtos =
                        (afterSku == null || afterSku.isEmpty())
                                ? dao.findLessThanExcluding(anchorRaw, presentNorm, capPlus1)
                                : dao.findBetweenExcluding(afterSku, anchorRaw, presentNorm, capPlus1);
                boolean moreCreates = addRawDtos.size() >= cap;
                if (moreCreates) addRawDtos = addRawDtos.subList(0, cap);
                String lastRead = addRawDtos.isEmpty() ? null : addRawDtos.get(addRawDtos.size() - 1).getSku();
                if (!addRawDtos.isEmpty())
                    addRawDtos = filterCreatesThatAlreadyExistInWooDtos(addRawDtos);

                addRawDtos = addRawDtos.stream()
                        .filter(d -> !presentNorm.contains(FullSyncSku.key(d.getSku())))
                        .toList();

                Map<String, Long> idsByHashAdd = ensureCategoriesForDtos(addRawDtos);
                toCreateFull = mapCards(addRawDtos, idsByHashAdd);

                String nextAfter3 = moreCreates ? lastRead : maxSku(lastRead, anchorRaw);
                boolean last3 = !moreCreates;

                long dt = System.currentTimeMillis() - t0;
                log.info(OPS, "[export.diff] res(last={}, nextAfter={}, create={}, update={}, delete={}) ms={}", last3, nextAfter3, toCreateFull.size(), toUpdateFull.size(), toDeleteRaw.size(), dt);
                return new DiffResult(nextAfter3, last3, toUpdateFull, toDeleteRaw, toCreateFull);
            }
        } catch (Exception e) {
            log.error("[export.diff.error] afterSku={} limit={} seen={} msg={}", afterSku, limit, seenSize, e.toString(), e);
            throw e;
        }
    }

    // ====== приватные вспомогалки ======

    /** Ваш существующий маппер + получение groupId */
    private CardTovExportOutDto mapWithGroup(CardTovExportDto d) {
        String l1 = nz(d.getNGROUP_TVR());
        String l2 = nz(d.getNGROUP_TV2());
        String l3 = nz(d.getNGROUP_TV3());
        String l4 = nz(d.getNGROUP_TV4());
        String l5 = nz(d.getNGROUP_TV5());
        String l6 = nz(d.getNGROUP_TV6());

        Long groupId = null;
        if (notBlank(l1) || notBlank(l2) || notBlank(l3) || notBlank(l4) || notBlank(l5) || notBlank(l6)) {
            groupId = wooCategoryService.ensureCategoryPath(
                    emptyToNull(l1), emptyToNull(l2), emptyToNull(l3),
                    emptyToNull(l4), emptyToNull(l5), emptyToNull(l6)
            );
        }

        return new CardTovExportOutDto(
                d.getSku(),
                d.getName(),
                d.getImg(),
                d.getEDIN_IZMER(),
                d.getGlobal_unique_id(),
                d.getWeight(),
                d.getLength(),
                d.getWidth(),
                d.getHeight(),
                d.getStatus(),
                d.getVES_EDINIC(),
                d.getDESCRIPTION(),
                d.getRAZM_IZMER(),
                d.getGr_descr(),
                groupId,
                d.getSupplier(),
                null // hash добавим ниже
        );
    }

    /** Добавляем hash в out-DTO (record с полем hash в конце) */
    private CardTovExportOutDto withHash(CardTovExportOutDto o) {
        String h = FullSyncHash.calculate(o);
        return new CardTovExportOutDto(
                o.sku(), o.name(), o.img(), o.edinIzmer(), o.globalUniqueId(),
                o.weight(), o.length(), o.width(), o.height(), o.status(),
                o.vesEdinic(), o.description(), o.razmIzmer(), o.grDescr(), o.groupId(),
                o.supplier(),
                h
        );
    }

    private static String nz(String s) {
        if (s == null) return "";
        return s.replace('\u00A0', ' ').trim();
    }

    private static boolean notBlank(String s) { return !nz(s).isEmpty(); }
    private static String emptyToNull(String s) { return (s == null || s.trim().isEmpty()) ? null : s.trim(); }

    // старая страничная выдача
    public record PageResult(List<CardTovExportOutDto> items, String nextAfter, boolean last) {}

    private static String maxSku(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return (a.compareTo(b) >= 0) ? a : b;
    }

    // ====== приватные вспомогалки для категорий ======

    /** Собирает нормализованный список уровней категории из DTO. Пустые игнорятся. */
    private static List<String> levelsOf(CardTovExportDto d) {
        List<String> lv = new ArrayList<>(6);
        if (notBlank(d.getNGROUP_TVR())) lv.add(d.getNGROUP_TVR().trim());
        if (notBlank(d.getNGROUP_TV2())) lv.add(d.getNGROUP_TV2().trim());
        if (notBlank(d.getNGROUP_TV3())) lv.add(d.getNGROUP_TV3().trim());
        if (notBlank(d.getNGROUP_TV4())) lv.add(d.getNGROUP_TV4().trim());
        if (notBlank(d.getNGROUP_TV5())) lv.add(d.getNGROUP_TV5().trim());
        if (notBlank(d.getNGROUP_TV6())) lv.add(d.getNGROUP_TV6().trim());
        return lv;
    }

    /** Полный путь категории для DTO (на основе уровней). Может быть null, если уровней нет. */
    private static String fullPathOf(CardTovExportDto d) {
        List<String> lv = levelsOf(d);
        if (lv.isEmpty()) return null;
        return CatPathUtil.buildSlicePath(lv, lv.size() - 1);
    }

    /** Полный хеш пути для DTO (или null, если пути нет). */
    private static String fullHashOf(CardTovExportDto d) {
        String p = fullPathOf(d);
        if (p == null) return null;
        return CatPathUtil.sha1(p);
    }

    /** Батч-обеспечение categoryId для набора DTO: возвращает Map<fullHash, termId>. */
    private Map<String, Long> ensureCategoriesForDtos(Collection<CardTovExportDto> dtos) {
        long t0 = System.currentTimeMillis();
        // собираем уникальные пути (List<String> уровней)
        Set<List<String>> uniqPaths = new LinkedHashSet<>();
        for (CardTovExportDto d : dtos) {
            List<String> lv = levelsOf(d);
            if (!lv.isEmpty()) uniqPaths.add(lv);
        }
        if (uniqPaths.isEmpty()) {
            log.debug(OPS, "[export.cat] nothing to ensure (0 paths)");
            return Map.of();
        }
        Map<String, Long> res = wooCategoryService.ensureCategoryPathsBulk(new ArrayList<>(uniqPaths));
        long dt = System.currentTimeMillis() - t0;
        log.debug(OPS, "[export.cat] ensured paths={} -> ids={} ms={}", uniqPaths.size(), res.size(), dt);
        return res;
    }

    /** Маппер DTO -> OutDTO, но groupId берём из idsByHash (без вызовов внешнего сервиса). */
    private CardTovExportOutDto mapWithGroupCached(CardTovExportDto d, Map<String, Long> idsByHash) {
        String h = fullHashOf(d);
        Long groupId = (h == null) ? null : idsByHash.get(h);

        return new CardTovExportOutDto(
                d.getSku(),
                d.getName(),
                d.getImg(),
                d.getEDIN_IZMER(),
                d.getGlobal_unique_id(),
                d.getWeight(),
                d.getLength(),
                d.getWidth(),
                d.getHeight(),
                d.getStatus(),
                d.getVES_EDINIC(),
                d.getDESCRIPTION(),
                d.getRAZM_IZMER(),
                d.getGr_descr(),
                groupId,
                d.getSupplier(),
                null // hash добавим позже через withHash()
        );
    }

    // внутри CardTovExportService

    /** Фильтрует кандидатов на CREATE (DTO) которые уже существуют в Woo (по нормализованному SKU). */
    private List<CardTovExportDto> filterCreatesThatAlreadyExistInWooDtos(List<CardTovExportDto> creates) {
        if (creates == null || creates.isEmpty()) return creates;

        List<String> candSkusRaw = creates.stream()
                .map(CardTovExportDto::getSku)
                .filter(Objects::nonNull)
                .toList();
        if (candSkusRaw.isEmpty()) return creates;

        Set<String> existsNorm = existingCreateKeys(candSkusRaw);
        return creates.stream()
                .filter(d -> d != null && !existsNorm.contains(FullSyncSku.key(d.getSku())))
                .toList();
    }

    private static IllegalStateException ambiguous(String sku) {
        return new FullSyncSku.Conflict("FULL_SYNC_SKU_AMBIGUOUS", sku);
    }

    private static Set<String> compactKeys(Collection<String> skus) {
        return skus.stream().map(FullSyncSku::compact).collect(Collectors.toSet());
    }

    private Map<String,String> sourceAliases(Set<String> wanted) {
        Map<String,String> actual = new LinkedHashMap<>();
        if (!wanted.isEmpty()) for (String raw : dao.findFullSyncSkuAliases(compactKeys(wanted))) {
            String key = FullSyncSku.key(raw);
            if (wanted.contains(key) && actual.putIfAbsent(key, raw) != null) throw ambiguous(raw);
        }
        return actual;
    }

    private List<CardTovExportDto> matchedSourceCards(Collection<String> skus) {
        var wanted = skus.stream().map(FullSyncSku::key).collect(Collectors.toSet());
        var cards = new ArrayList<CardTovExportDto>();
        var found = new HashSet<String>();
        for (var card : dao.findBySkus(skus)) {
            String key = FullSyncSku.key(card.getSku());
            if (!wanted.contains(key)) continue; // SQL collation can return a wider match.
            if (!found.add(key)) throw ambiguous(key);
            cards.add(card);
        }
        // Keep the indexed path for unchanged exact matches. Resolve misses across the raw page boundary.
        wanted.removeAll(found);
        var missing = sourceAliases(wanted).values();
        if (!missing.isEmpty()) {
            for (var card : dao.findBySkus(missing)) {
                String key = FullSyncSku.key(card.getSku());
                if (!wanted.contains(key)) continue;
                if (!found.add(key)) throw ambiguous(key);
                cards.add(card);
            }
            if (!found.containsAll(missing.stream().map(FullSyncSku::key).toList()))
                throw new IllegalStateException("FULL_SYNC_SKU_SOURCE_CHANGED");
        }
        return cards;
    }

    private void checkUpdateAliases(Collection<String> skus) {
        if (skus.isEmpty()) return;
        sourceAliases(skus.stream().map(FullSyncSku::key).collect(Collectors.toSet()));
        existingWooKeys(skus, false);
    }

    private Set<String> existingCreateKeys(List<String> skus) {
        if (skus.isEmpty()) return Set.of();
        var wanted = new HashSet<String>();
        for (String sku : skus) if (!wanted.add(FullSyncSku.key(sku))) throw ambiguous(sku);
        sourceAliases(wanted); // Two source rows may fall in different raw paging windows.
        return existingWooKeys(skus, true);
    }

    private Set<String> existingWooKeys(Collection<String> skus, boolean forCreate) {
        var wanted = skus.stream().map(FullSyncSku::key).collect(Collectors.toSet());
        Map<String, Long> ids = new HashMap<>();
        Set<String> occupied = new HashSet<>();
        for (var row : wooAliases(wanted)) {
            String key = FullSyncSku.key(row.sku());
            occupied.add(FullSyncSku.compact(key));
            if (wanted.contains(key)) registerWooId(ids, key, row.postId());
        }
        if (forCreate) for (String key : wanted)
            if (!ids.containsKey(key) && occupied.contains(FullSyncSku.compact(key))) throw ambiguous(key);
        return ids.keySet();
    }

    private static void registerWooId(Map<String,Long> ids, String key, Long id) {
        Long previous = ids.putIfAbsent(key, id);
        if (previous != null && !previous.equals(id)) throw ambiguous(key);
    }

    public void assertAbsentBeforeDeletion(Collection<String> skus) {
        if (skus.isEmpty()) return;
        var aliases = dao.findFullSyncSkuAliases(compactKeys(skus));
        if (!aliases.isEmpty()) throw new FullSyncSku.Conflict("FULL_SYNC_DELETE_BLOCKED", aliases.get(0));
    }

    public void verifyDeletionTargets(Collection<String> skus, Map<String,Long> expectedIds) {
        assertAbsentBeforeDeletion(skus);
        var pending = new HashSet<>(skus);
        var confirmed = new HashSet<String>();
        Map<String,Long> idsByCompact = new HashMap<>();
        for (var row : wooAliases(skus)) {
            if (!pending.contains(row.sku()) || row.postId() == null || row.postId() <= 0
                    || !row.postId().equals(expectedIds.get(row.sku()))) {
                throw new FullSyncSku.Conflict("FULL_SYNC_DELETE_BLOCKED", row.sku());
            }
            registerWooId(idsByCompact, FullSyncSku.compact(row.sku()), row.postId());
            confirmed.add(row.sku());
        }
        pending.removeAll(confirmed);
        if (!pending.isEmpty()) throw new FullSyncSku.Conflict("FULL_SYNC_DELETE_BLOCKED", pending.iterator().next());
    }

    /** Never estimate coverage from a single window or the cumulative (non-unique) processed counter. */
    void checkDraftCoverage() {
        Set<String> source = uniqueKeys(dao.listExportSkusForDraftGuard());
        Set<String> managed = uniqueKeys(wpProductDao.listManagedSkusForDraftGuard());
        int total = managed.size();
        managed.removeAll(source);
        int limit = Math.min(25, Math.max(1, total / 100));
        if (source.isEmpty() || managed.size() == total || managed.size() > limit) {
            throw new FullSyncSku.Conflict("FULL_SYNC_DRAFT_LIMIT_EXCEEDED",
                    "missing=" + managed.size() + " managed=" + total + " limit=" + limit);
        }
    }

    private static Set<String> uniqueKeys(List<String> skus) {
        var unique = new HashSet<String>();
        for (String sku : skus) {
            String key = FullSyncSku.key(sku);
            if (key.isEmpty() || !unique.add(key)) throw ambiguous(sku);
        }
        return unique;
    }

    private List<SeenItem> wooAliases(Collection<String> skus) {
        return FullSyncDiagnostic.at(FullSyncDiagnostic.Stage.READ_WOO_SKU_ALIASES,
                () -> wpProductDao.findFullSyncSkuAliases(compactKeys(skus)));
    }
}
