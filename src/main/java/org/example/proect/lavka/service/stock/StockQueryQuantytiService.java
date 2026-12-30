package org.example.proect.lavka.service.stock;

import lombok.RequiredArgsConstructor;
import org.example.proect.lavka.dao.SclArtcDao;
import org.example.proect.lavka.dto.stock.StockQueryRequest;
import org.example.proect.lavka.dto.stock.StockQueryResponse;
import org.springframework.stereotype.Service;

import java.util.*;

    @Service
    @RequiredArgsConstructor
    public class StockQueryQuantytiService {
        private final SclArtcDao sclArtcDao;

        public static final class AmbiguousStock extends IllegalStateException {
            private final List<Integer> indexes;

            private AmbiguousStock(long location, List<Integer> indexes) {
                super("STOCK_SKU_AMBIGUOUS: location=" + location + ", positions=" + indexes.size());
                this.indexes = List.copyOf(indexes);
            }

            public List<Integer> indexes() { return indexes; }
        }

        public StockQueryResponse resolve(StockQueryRequest req) {
            if (req.skus() == null || req.skus().isEmpty()) {
                return new StockQueryResponse(List.of());
            }

            // Query each key once (before DAO chunking), but echo the original
            // caller's SKU and order, including identical repetitions.
            Map<String, String> requested = new LinkedHashMap<>();
            for (String sku : req.skus()) {
                String key = stockKey(sku);
                String previous = requested.putIfAbsent(key, sku);
                if (previous != null && !previous.equals(sku)) {
                    throw new IllegalArgumentException("STOCK_SKU_AMBIGUOUS: request, key=" + diagnostic(key));
                }
            }
            List<String> keys = List.copyOf(requested.keySet());
            Set<Long> locations = new HashSet<>();
            Map<String, Map<Long, Integer>> acc = new HashMap<>();

            Set<String> conflicts = new HashSet<>();
            Long firstConflict = null;
            for (StockQueryRequest.LocationCodes loc : req.locations()) {
                if (!locations.add(loc.id())) {
                    throw new IllegalArgumentException("STOCK_LOCATION_AMBIGUOUS: " + loc.id());
                }
                Set<Integer> sclads = new HashSet<>(loc.codes()); // MSSQL ID_SCLAD

                var rows = sclArtcDao.findFreeBySkus(sclads, keys);
                for (var r : rows) {
                    String key = stockKey(r.sku());
                    if (!requested.containsKey(key)) {
                        throw new IllegalStateException("STOCK_SKU_UNEXPECTED: location=" + loc.id()
                                + ", key=" + diagnostic(key));
                    }
                    // DAO already summed this warehouse group. A second row for
                    // the same key is ambiguous, not an additional quantity.
                    Integer old = acc.computeIfAbsent(key, k -> new HashMap<>())
                            .putIfAbsent(loc.id(), r.freeQty());
                    if (old != null) {
                        if (firstConflict == null) firstConflict = loc.id();
                        conflicts.add(key);
                    }
                }
            }

            if (!conflicts.isEmpty()) {
                List<Integer> indexes = new ArrayList<>();
                for (int i = 0; i < req.skus().size(); i++) {
                    if (conflicts.contains(stockKey(req.skus().get(i)))) indexes.add(i);
                }
                throw new AmbiguousStock(firstConflict, indexes);
            }

            // собрать ответ в порядке запроса
            List<StockQueryResponse.SkuStock> items = new ArrayList<>(req.skus().size());
            for (String sku : req.skus()) {
                Map<Long, Integer> byLoc = acc.getOrDefault(stockKey(sku), Map.of());

                List<StockQueryResponse.LocQty> lines = req.locations().stream()
                        .map(loc -> new StockQueryResponse.LocQty(
                                loc.id(),
                                byLoc.getOrDefault(loc.id(), 0)
                        ))
                        .toList();

                int total = lines.stream().mapToInt(StockQueryResponse.LocQty::qty).sum();

                items.add(new StockQueryResponse.SkuStock(sku, lines, total));
            }

            return new StockQueryResponse(items);
        }

        // Match SQL Server 2000 LTRIM/RTRIM. Do not fold case, change inner
        // spaces or equate NBSP, tabs or different punctuation.
        private static String stockKey(String sku) {
            if (sku == null) throw new IllegalArgumentException("STOCK_SKU_EMPTY");
            int begin = 0, end = sku.length();
            while (begin < end && sku.charAt(begin) == ' ') begin++;
            while (end > begin && sku.charAt(end - 1) == ' ') end--;
            if (begin == end) throw new IllegalArgumentException("STOCK_SKU_EMPTY");
            return sku.substring(begin, end);
        }

        private static String diagnostic(String key) {
            return key.replaceAll("\\p{Cntrl}", "?");
        }
    }
