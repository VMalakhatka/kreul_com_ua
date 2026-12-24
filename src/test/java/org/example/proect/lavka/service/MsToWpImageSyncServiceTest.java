package org.example.proect.lavka.service;

import org.example.proect.lavka.client.LavkaLocationsClient;
import org.example.proect.lavka.dao.CardTovExportDaoImpl;
import org.example.proect.lavka.dao.wp.S3MediaIndexDao;
import org.example.proect.lavka.dao.wp.WpProductDao;
import org.example.proect.lavka.utils.AttachmentNaming;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MsToWpImageSyncServiceTest {

    private CardTovExportDaoImpl folio;
    private WpProductDao wp;
    private S3MediaIndexDao index;
    private S3MediaIndexService s3;
    private LavkaLocationsClient woo;
    private MsToWpImageSyncService service;

    @BeforeEach
    void setUp() {
        folio = mock(CardTovExportDaoImpl.class);
        wp = mock(WpProductDao.class);
        index = mock(S3MediaIndexDao.class);
        s3 = mock(S3MediaIndexService.class);
        woo = mock(LavkaLocationsClient.class);
        AttachmentNaming naming = mock(AttachmentNaming.class);

        when(naming.makePostTitle(anyString(), any(), anyString())).thenReturn("Product image");
        when(naming.limitTitle(anyString())).thenAnswer(call -> call.getArgument(0));
        when(naming.limitAlt(anyString())).thenAnswer(call -> call.getArgument(0));
        when(naming.makePostSlug(anyString(), eq(200))).thenReturn("product-image");
        when(naming.normalizeAttachedFile(anyString())).thenAnswer(call -> call.getArgument(0));
        when(s3.toPublicUrl(anyString())).thenAnswer(call -> "https://media.example/" + call.getArgument(0));
        when(woo.mediaReconcile(any())).thenReturn(Map.of("ok", true, "status", "applied"));

        service = new MsToWpImageSyncService(folio, wp, index, s3, naming, woo);
        when(wp.findIdsBySkus(List.of("SKU-1"))).thenReturn(Map.of("SKU-1", 101L));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1,4})
    void completeBundleReplacesGalleryInFolioOrder(int readers) {
        service.setGalleryReaders(readers);
        when(folio.findImagesBundleBySku("SKU-1")).thenReturn(new CardTovExportDaoImpl.MsImagesBundle(
                "SKU-1", "Product", "main.jpg",
                List.of(
                        new CardTovExportDaoImpl.MsGalleryImage("gallery-2.jpg", 2),
                        new CardTovExportDaoImpl.MsGalleryImage("gallery-3.jpg", 3)
                )
        ));
        index("main.jpg", 1L);
        index("gallery-2.jpg", 2L);
        index("gallery-3.jpg", 3L);
        if (readers > 1) {
            var laterChecked = new java.util.concurrent.CountDownLatch(1);
            org.mockito.Mockito.doAnswer(invocation -> {
                var file = invocation.getArgument(0, S3MediaIndexDao.Row.class).fullKey();
                if (file.endsWith("gallery-3.jpg")) laterChecked.countDown();
                if (file.endsWith("gallery-2.jpg"))
                    assertThat(laterChecked.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                return null;
            }).when(s3).assertPhysicalObject(any());
        }

        service.syncFromMs(List.of("SKU-1"), "all", 0, 1, false);

        ArgumentCaptor<LavkaLocationsClient.MediaReconcilePayload> payload =
                ArgumentCaptor.forClass(LavkaLocationsClient.MediaReconcilePayload.class);
        verify(woo).mediaReconcile(payload.capture());
        assertThat(payload.getValue().replace_gallery()).isTrue();
        assertThat(payload.getValue().gallery())
                .extracting(LavkaLocationsClient.MediaDescriptor::position)
                .containsExactly(1, 2);
        assertThat(payload.getValue().gallery())
                .extracting(LavkaLocationsClient.MediaDescriptor::s3_key)
                .containsExactly("uploads/gallery-2.jpg", "uploads/gallery-3.jpg");
        verify(s3).reconcileLinksForSku(eq("SKU-1"), any(), eq(true), eq(true));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1,4})
    void missingGalleryFileAddsResolvedImagesWithoutDeletingWooRemainder(int readers) {
        service.setGalleryReaders(readers);
        when(folio.findImagesBundleBySku("SKU-1")).thenReturn(new CardTovExportDaoImpl.MsImagesBundle(
                "SKU-1", "Product", "main.jpg",
                List.of(
                        new CardTovExportDaoImpl.MsGalleryImage("found.jpg", 1),
                        new CardTovExportDaoImpl.MsGalleryImage("missing.jpg", 2)
                )
        ));
        index("main.jpg", 1L);
        index("found.jpg", 2L);
        when(index.resolveImageIdByFilename("missing.jpg")).thenReturn(null);

        Map<String, Object> result = service.syncFromMs(List.of("SKU-1"), "all", 0, 1, false);

        ArgumentCaptor<LavkaLocationsClient.MediaReconcilePayload> payload =
                ArgumentCaptor.forClass(LavkaLocationsClient.MediaReconcilePayload.class);
        verify(woo).mediaReconcile(payload.capture());
        assertThat(payload.getValue().replace_gallery()).isFalse();
        assertThat(payload.getValue().gallery())
                .extracting(LavkaLocationsClient.MediaDescriptor::s3_key)
                .containsExactly("uploads/found.jpg");
        verify(s3).reconcileLinksForSku(eq("SKU-1"), any(), eq(true), eq(false));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) result.get("results");
        assertThat(results.get(0).get("warnings").toString()).contains("missing.jpg");
    }

    @Test
    void failedWooReconcileDoesNotPersistMediaLinks() {
        when(folio.findImagesBundleBySku("SKU-1")).thenReturn(new CardTovExportDaoImpl.MsImagesBundle(
                "SKU-1", "Product", null,
                List.of(new CardTovExportDaoImpl.MsGalleryImage("gallery.jpg", 1))
        ));
        index("gallery.jpg", 2L);
        when(woo.mediaReconcile(any())).thenThrow(new IllegalStateException("Woo failed"));

        service.syncFromMs(List.of("SKU-1"), "all", 0, 10, false);

        verify(s3, never()).reconcileLinksForSku(anyString(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void missingFolioBundleNeverClearsWooGallery() {
        when(folio.findImagesBundleBySku("SKU-1")).thenReturn(null);

        Map<String, Object> result = service.syncFromMs(List.of("SKU-1"), "both", 0, 10, false);

        verify(woo, never()).mediaReconcile(any());
        verify(s3, never()).reconcileLinksForSku(anyString(), any(), anyBoolean(), anyBoolean());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) result.get("results");
        assertThat(results.get(0).get("warnings").toString()).contains("bundle_error");
    }

    private void index(String filename, long imageId) {
        String key = "uploads/" + filename;
        S3MediaIndexDao.Row row = new S3MediaIndexDao.Row(
                filename, key, 100, Instant.parse("2026-08-13T08:00:00Z"), "etag-" + imageId
        );
        when(index.resolveImageIdByFilename(filename)).thenReturn(imageId);
        when(index.findByFileName(filename)).thenReturn(List.of(row));
    }
}
