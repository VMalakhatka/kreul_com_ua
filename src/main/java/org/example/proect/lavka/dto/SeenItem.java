package org.example.proect.lavka.dto;

public record SeenItem(
        String sku,
        String hash,
        Long postId,
        String postStatus,
        String autoDraft
) {
    public SeenItem(String sku, String hash, Long postId) {
        this(sku, hash, postId, null, null);
    }
}
