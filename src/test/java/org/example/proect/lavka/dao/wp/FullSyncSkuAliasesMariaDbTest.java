package org.example.proect.lavka.dao.wp;

import org.example.proect.lavka.dto.SeenItem;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "fullsync.test.mariadb.port", matches = "[0-9]+")
class FullSyncSkuAliasesMariaDbTest {
    private static void withTemporaryWoo(String columnCollation, BiConsumer<JdbcTemplate, WpProductDaoImpl> test) {
        int port = Integer.parseInt(System.getProperty("fullsync.test.mariadb.port"));
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Disposable port required");
        try (var ds = new SingleConnectionDataSource(
                "jdbc:mariadb://127.0.0.1:" + port + "/full_sync_job_test", "root", "", true)) {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("SET NAMES utf8mb4 COLLATE utf8mb4_general_ci");
            jdbc.execute("CREATE TEMPORARY TABLE wp_posts (ID bigint PRIMARY KEY, post_type varchar(32),"
                    + " post_status varchar(20) NOT NULL DEFAULT 'publish')");
            jdbc.execute("CREATE TEMPORARY TABLE wp_postmeta (post_id bigint, meta_key varchar(32),"
                    + " meta_value longtext CHARACTER SET utf8mb4 COLLATE " + columnCollation + ")");
            test.accept(jdbc, new WpProductDaoImpl(jdbc, new NamedParameterJdbcTemplate(jdbc)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"utf8mb4_unicode_520_ci", "utf8mb4_bin"})
    void lookupPreservesRawCandidatesAcrossCollations(String columnCollation) {
        withTemporaryWoo(columnCollation, (jdbc, dao) -> {
            jdbc.execute("INSERT INTO wp_posts (ID, post_type) VALUES (1,'product'),(2,'product_variation'),"
                    + "(3,'product'),(4,'attachment'),(5,'product')");
            String raw = "  НАБІР\u00a0№\t7\r\n";
            jdbc.update("INSERT INTO wp_postmeta VALUES (1,'_sku',?),(2,'_sku',?),(3,'_sku',?),"
                            + "(4,'_sku',?),(5,'label',?),(5,'_sku',?)",
                    raw, "НАБІР№ 7", "SKU-8", raw, raw, "SKU-9");

            assertThat(dao.findFullSyncSkuAliases(List.of("НАБІР№7", "SKU-8")))
                    .containsExactlyInAnyOrder(new SeenItem(raw, null, 1L), new SeenItem("НАБІР№ 7", null, 2L),
                            new SeenItem("SKU-8", null, 3L));
            assertThat(dao.findFullSyncSkuAliases(List.of())).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"utf8mb4_unicode_520_ci", "utf8mb4_bin"})
    void publicationReadsRetainRawSkusAndDraftGuardCountsOnlyManagedProducts(String columnCollation) {
        withTemporaryWoo(columnCollation, (jdbc, dao) -> {
            jdbc.execute("""
                    INSERT INTO wp_posts VALUES (1,'product','publish'),(2,'product','draft'),
                    (3,'product','draft'),(4,'product','private'),(5,'product_variation','publish'),
                    (6,'product','draft'),(7,'product','trash'),(8,'product','publish')
                    """);
            jdbc.execute("""
                    INSERT INTO wp_postmeta VALUES
                    (1,'_sku','A  01 '),(1,'_ms_hash','hash-1'),
                    (2,'_sku','B-02'),(2,'_ms_hash','hash-2'),
                    (3,'_sku','C-03  '),(3,'_ms_hash','hash-3'),
                    (3,'_lavka_folio_auto_draft','v1:3:C-03'),
                    (4,'_sku','D-04'),(5,'_sku','E-05'),
                    (6,'_sku','F-06'),(6,'_lavka_folio_auto_draft',''),
                    (7,'_sku','G-07'),(7,'_lavka_folio_auto_draft','v1:7:G-07'),
                    (8,'_sku','')
                    """);

            var published = new SeenItem("A  01 ", "hash-1", 1L, "publish", null);
            var manual = new SeenItem("B-02", "hash-2", 2L, "draft", null);
            var marked = new SeenItem("C-03  ", "hash-3", 3L, "draft", "v1:3:C-03");
            assertThat(dao.collectSeenWindow(2, "!")).containsExactly(published, manual);
            assertThat(dao.collectSeenWindow(1, manual.sku())).containsExactly(marked);
            assertThat(dao.listManagedSkusForDraftGuard())
                    .containsExactlyInAnyOrder(published.sku(), marked.sku());
            assertThat(dao.findPublicationTargets(List.of(3L, 1L, 2L, 5L, 999L)))
                    .containsExactlyInAnyOrder(published, manual, marked);
            assertThat(dao.findPublicationTargets(List.of())).isEmpty();

            jdbc.update("UPDATE wp_posts SET post_status='private' WHERE ID=1");
            assertThat(dao.findPublicationTargets(List.of(1L)))
                    .containsExactly(new SeenItem(published.sku(), published.hash(), 1L, "private", null));
            assertThat(dao.listManagedSkusForDraftGuard()).containsExactly(marked.sku());
        });
    }
}
