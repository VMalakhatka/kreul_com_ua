package org.example.proect.lavka.service;

import org.example.proect.lavka.dto.SeenItem;
import org.example.proect.lavka.utils.FullSyncSku;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;

/** Durable tokens fit the existing 191-character column. Only identities participate,
 * so our updates to hashes and publication status cannot invalidate the checkpoint. */
final class CatalogCursor {
    static final String ADD = "A1";
    private static final String ZERO = "0".repeat(64);

    private CatalogCursor() {}

    static boolean additions(String cursor) {
        return ADD.equals(cursor) || cursor != null && cursor.matches("A1\\.[0-9]{1,9}\\.[0-9a-f]{64}");
    }

    static long afterId(String cursor) {
        if (cursor == null || cursor.isEmpty() || "!".equals(cursor)) return 0;
        if (cursor.matches("W1\\.[1-9][0-9]{0,18}\\.[0-9a-f]{64}\\.[0-9a-f]{64}"))
            return Long.parseLong(cursor.split("\\.")[1]);
        throw new FullSyncSku.Conflict("FULL_SYNC_RESTART_REQUIRED", "cursor");
    }

    static String advance(String cursor, List<SeenItem> page, boolean more,
                          Supplier<List<SeenItem>> inventory) {
        long id = afterId(cursor);
        String[] parts = id == 0 ? null : cursor.split("\\.");
        String expected = parts == null ? fingerprint(inventory.get()) : parts[2];
        String rolling = parts == null ? ZERO : parts[3];
        MessageDigest digest = digest();
        for (SeenItem row : page) {
            if (row.postId() == null || row.postId() <= id) throw changed();
            id = row.postId();
            rolling = append(digest, rolling, id, row.sku());
        }
        if (more) return "W1." + id + "." + expected + "." + rolling;
        if (!expected.equals(rolling) || parts != null && !expected.equals(fingerprint(inventory.get())))
            throw changed();
        return ADD;
    }

    static String fingerprint(List<SeenItem> rows) {
        var keys = new HashSet<String>();
        long id = 0;
        String hash = ZERO;
        var digest = digest();
        for (SeenItem row : rows) {
            String key = FullSyncSku.key(row.sku());
            if (key.isEmpty() || !keys.add(key))
                throw new FullSyncSku.Conflict("FULL_SYNC_SKU_AMBIGUOUS", key);
            if (row.postId() == null || row.postId() <= id) throw changed();
            id = row.postId();
            hash = append(digest, hash, id, row.sku());
        }
        return hash;
    }

    static String sourceFingerprint(List<String> sorted) {
        var digest = digest();
        for (String sku : sorted) {
            byte[] raw = sku.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(raw.length).array());
            digest.update(raw);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String append(MessageDigest digest, String previous, long id, String sku) {
        digest.update(previous.getBytes(StandardCharsets.US_ASCII));
        digest.update(ByteBuffer.allocate(8).putLong(id).array());
        return HexFormat.of().formatHex(digest.digest(sku.getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static FullSyncSku.Conflict changed() {
        return new FullSyncSku.Conflict("FULL_SYNC_WOO_COVERAGE_CHANGED", "inventory");
    }
}
