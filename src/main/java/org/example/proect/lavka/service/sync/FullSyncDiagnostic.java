package org.example.proect.lavka.service.sync;

import org.springframework.web.client.RestClientResponseException;
import java.sql.SQLException;
import java.util.Set;
import java.util.function.Supplier;

/** Only selected identifiers/codes go to Woo. Never forward SQL, URLs, response bodies or exception messages. */
public final class FullSyncDiagnostic {
    private static final Set<String> PUBLIC_REASONS = Set.of(
            "FULL_SYNC_PUBLICATION_CHANGED",
            "FOLIO_SUPPLIER_AMBIGUOUS", "FOLIO_SUPPLIER_UNAVAILABLE", "FULL_SYNC_SKU_SOURCE_CHANGED",
            "WOO_FULL_SYNC_SUPPLIER_UNSUPPORTED", "WOO_FULL_SYNC_MEASUREMENTS_UNSUPPORTED",
            "WOO_PRODUCT_MATCH_AMBIGUOUS", "WOO_PRODUCT_MATCH_MISSING",
            "WOO_PRODUCT_ATTRIBUTES_INCOMPLETE", "WOO_PRODUCT_ATTRIBUTES_INVALID", "WOO_PRODUCT_ATTRIBUTES_UNAVAILABLE",
            "WOO_PRODUCT_ATTRIBUTES_UNAVAILABLE_FOR_UPDATE", "WOO_PRODUCT_ATTRIBUTE_ID_INVALID",
            "WOO_UNIT_ATTRIBUTE_INVALID", "WOO_UNIT_ATTRIBUTE_LOOKUP_FAILED", "WOO_UNIT_ATTRIBUTE_MISSING");
    public enum Stage { READ_WOO_WINDOW, CHECK_WOO_SCHEMA, READ_WOO_ATTRIBUTES, COMPARE_CATALOG,
        READ_WOO_SKU_ALIASES, BUILD_WOO_BATCH, READ_UNIT_BACKFILL, WRITE_WOO_PRODUCTS,
        READ_BATCH_RECEIPT, CREATE_WOO_CATEGORY, WRITE_CATEGORY_DESCRIPTIONS }

    private static final class Marker extends Exception {
        final Stage stage;
        Marker(Stage stage) { super(null, null, false, false); this.stage = stage; }
    }

    public static <T> T at(Stage stage, Supplier<T> action) {
        try { return action.get(); }
        catch (RuntimeException e) {
            mark(stage, e);
            throw e; // Preserve conflict and unknown-write semantics.
        }
    }

    static void mark(Stage stage, RuntimeException e) {
        if (stageOf(e) == null) e.addSuppressed(new Marker(stage));
    }

    private static Stage stageOf(Throwable e) {
        for (Throwable extra : e.getSuppressed()) if (extra instanceof Marker m) return m.stage;
        return null;
    }

    static String describe(FullSyncJob job, RuntimeException failure, String fallback) {
        String stage = fallback;
        Throwable root = failure;
        SQLException sql = null;
        Integer http = null;
        for (int i = 0; i < 16 && root != null; i++) {
            Stage marked = stageOf(root);
            if (marked != null) stage = marked.name();
            if (root instanceof SQLException s && (sql == null || s.getErrorCode() != 0)) sql = s;
            if (root instanceof RestClientResponseException h) http = h.getStatusCode().value();
            if (root.getCause() == null || root.getCause() == root) break;
            if (i < 15) root = root.getCause();
        }
        String detail = "chunk=" + (job.chunks + 1) + " after=" + safeSku(job.cursor) + " stage=" + stage
                + " exception=" + root.getClass().getSimpleName();
        for (StackTraceElement frame : failure.getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith("org.example.proect.lavka.") && !name.contains("$$")
                    && !name.equals(FullSyncDiagnostic.class.getName())) {
                detail += " at=" + name.substring(name.lastIndexOf('.') + 1) + "." + frame.getMethodName()
                        + ":" + frame.getLineNumber();
                break;
            }
        }
        if (sql != null) {
            String state = sql.getSQLState();
            detail += " SQLSTATE=" + (state != null && state.matches("[A-Z0-9]{5}") ? state : "unknown")
                    + " vendorCode=" + sql.getErrorCode();
            if (sql.getErrorCode() == 1270 || sql.getErrorCode() == 1267)
                detail += " reason=SQL_COLLATION_MISMATCH";
        }
        if (http != null) detail += " http=" + http;
        if (sql == null && http == null && failure.getMessage() != null
                && PUBLIC_REASONS.contains(failure.getMessage()))
            detail += " reason=" + failure.getMessage();
        return detail;
    }

    public static String safeSku(String sku) {
        if (sku == null || sku.isEmpty()) return "(start)";
        return sku.substring(0, Math.min(191, sku.length())).replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", "?");
    }

    private FullSyncDiagnostic() {}
}
