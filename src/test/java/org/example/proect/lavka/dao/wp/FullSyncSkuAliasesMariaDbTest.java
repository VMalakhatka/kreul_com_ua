package org.example.proect.lavka.dao.wp;

import org.example.proect.lavka.dto.SeenItem;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "fullsync.test.mariadb.port", matches = "[0-9]+")
class FullSyncSkuAliasesMariaDbTest {
    @ParameterizedTest
    @ValueSource(strings = {"utf8mb4_unicode_520_ci", "utf8mb4_bin"})
    void lookupPreservesRawCandidatesAcrossCollations(String columnCollation) {
        int port = Integer.parseInt(System.getProperty("fullsync.test.mariadb.port"));
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Disposable port required");
        try (var ds = new SingleConnectionDataSource(
                "jdbc:mariadb://127.0.0.1:" + port + "/full_sync_job_test", "root", "", true)) {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("SET NAMES utf8mb4 COLLATE utf8mb4_general_ci");
            jdbc.execute("CREATE TEMPORARY TABLE wp_posts (ID bigint PRIMARY KEY, post_type varchar(32))");
            jdbc.execute("CREATE TEMPORARY TABLE wp_postmeta (post_id bigint, meta_key varchar(32),"
                    + " meta_value longtext CHARACTER SET utf8mb4 COLLATE " + columnCollation + ")");
            jdbc.execute("INSERT INTO wp_posts VALUES (1,'product'),(2,'product_variation'),"
                    + "(3,'product'),(4,'attachment'),(5,'product')");
            String raw = "  НАБІР\u00a0№\t7\r\n";
            jdbc.update("INSERT INTO wp_postmeta VALUES (1,'_sku',?),(2,'_sku',?),(3,'_sku',?),"
                            + "(4,'_sku',?),(5,'label',?),(5,'_sku',?)",
                    raw, "НАБІР№ 7", "SKU-8", raw, raw, "SKU-9");

            var dao = new WpProductDaoImpl(jdbc, new NamedParameterJdbcTemplate(jdbc));
            assertThat(dao.findFullSyncSkuAliases(List.of("НАБІР№7", "SKU-8")))
                    .containsExactlyInAnyOrder(new SeenItem(raw, null, 1L), new SeenItem("НАБІР№ 7", null, 2L),
                            new SeenItem("SKU-8", null, 3L));
            assertThat(dao.findFullSyncSkuAliases(List.of())).isEmpty();
        }
    }
}
