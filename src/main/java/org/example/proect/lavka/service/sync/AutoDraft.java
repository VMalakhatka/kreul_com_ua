package org.example.proect.lavka.service.sync;

import org.example.proect.lavka.dto.SeenItem;
import org.example.proect.lavka.utils.FullSyncSku;
import java.util.*;

/** The marker belongs to one Woo ID and Folio identity, not to an arbitrary draft. */
public final class AutoDraft {
    public static final String META = "_lavka_folio_auto_draft";

    private AutoDraft() {}

    private static String marker(SeenItem item) {
        return "v1:" + item.postId() + ":" + FullSyncSku.key(item.sku());
    }

    public static boolean owned(SeenItem item) {
        return "draft".equals(item.postStatus()) && marker(item).equals(item.autoDraft());
    }

    public static Map<String,Object> withdraw(SeenItem item) {
        return Map.of("id", item.postId(), "status", "draft", "meta_data",
                List.of(Map.of("key", META, "value", marker(item))));
    }

    /** Add to the same update as the card, never publish before the new data is applied. */
    public static void restore(Map<String,Object> product) {
        List<Object> merged = new ArrayList<>((List<?>) product.getOrDefault("meta_data", List.of()));
        merged.add(Map.of("key", META, "value", "0"));
        product.put("meta_data", merged);
        product.put("status", "publish");
    }

    public static boolean hasTransition(Map<String,Object> batch) {
        return batch.get("update") instanceof List<?> updates
                && updates.stream().anyMatch(row -> row instanceof Map<?,?> m && m.containsKey("status"));
    }

    public static int draftCount(Map<String,Object> batch) {
        if (!(batch.get("update") instanceof List<?> updates)) return 0;
        return (int) updates.stream().filter(row -> row instanceof Map<?,?> m && "draft".equals(m.get("status"))).count();
    }

    public static boolean confirmed(Map<?,?> sent, Map<?,?> received) {
        String expected = readMarker(sent);
        return expected != null && received.get("id") instanceof Number id
                && sent.get("id") instanceof Number target && id.longValue() == target.longValue()
                && Objects.equals(sent.get("status"), received.get("status"))
                && expected.equals(readMarker(received));
    }

    private static String readMarker(Map<?,?> product) {
        String result = null;
        if (product.get("meta_data") instanceof List<?> values) for (Object value : values) {
            if (value instanceof Map<?,?> entry && META.equals(entry.get("key"))) {
                if (result != null || !(entry.get("value") instanceof String text)) return null;
                result = text;
            }
        }
        return result;
    }
}
