package org.example.proect.lavka.utils;

import java.util.regex.Pattern;

/** Comparison only: never use the compact guard key as an ID or a paging cursor. */
public final class FullSyncSku {
    private static final Pattern SPACES = Pattern.compile("[ \\t\\r\\n\\u00a0]+");

    private FullSyncSku() {}

    public static String key(String sku) {
        return sku == null ? "" : SPACES.matcher(sku).replaceAll(" ").trim();
    }

    public static String compact(String sku) {
        return key(sku).replace(" ", "");
    }

    public static final class Conflict extends IllegalStateException {
        public Conflict(String reason, String sku) {
            super(reason + ": " + key(sku).replaceAll("\\p{Cntrl}", "?"));
        }
    }
}
