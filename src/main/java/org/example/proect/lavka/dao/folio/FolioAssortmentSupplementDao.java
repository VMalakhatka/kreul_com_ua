package org.example.proect.lavka.dao.folio;

import org.example.proect.lavka.service.folio.FolioProductMovementClassifier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Net quantity and sales value supplement for warehouses outside the published economic snapshots. */
@Repository
public class FolioAssortmentSupplementDao {
    private final JdbcTemplate jdbc;
    public FolioAssortmentSupplementDao(@Qualifier("folioJdbcTemplate") JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Row(String sku, String org, String units, String salesAmount) {}
    private record Key(String sku, String org) {}

    private record Totals(BigDecimal units, BigDecimal amount) {
        Totals add(Totals other) { return new Totals(units.add(other.units), amount.add(other.amount)); }
    }

    public List<Row> read(LocalDate from, LocalDate through, List<Integer> published) {
        if (!"Paint_Ua".equalsIgnoreCase(jdbc.queryForObject("SELECT DB_NAME()",String.class))) {
            throw new IllegalStateException("Assortment source unavailable");
        }
        // m.ORG_PREDM and m.VID_DOC fallbacks are the same as the snapshot source.
        String sql = """
            SELECT t.sku,t.org,t.op,t.org_type,t.kind,t.ret,SUM(t.units) AS units,SUM(t.sale_amount) AS sale_amount FROM (
                SELECT ISNULL(a.COD_ARTIC,m.NAME_PREDM) AS sku,
                       CASE WHEN ISNULL(m.ORG_PREDM,'')<>'' THEN m.ORG_PREDM ELSE n.BRIEFORG END AS org,
                       CASE WHEN ISNULL(n.VID_DOC,'')<>'' THEN n.VID_DOC ELSE m.VID_DOC END AS op,
                       o.MY_ORGANIZ AS org_type,m.TYPDOCM_PR AS kind,m.VOZVRAT_PR AS ret,m.KOLC_PREDM AS units,m.SUM_PREDM AS sale_amount
                  FROM dbo.SCL_MOVE m
                  JOIN dbo.SCL_NAKL n ON n.UNICUM_NUM=m.UNICUM_NUM AND n.TYPE_DOC=m.TYPDOCM_PR
                  LEFT JOIN dbo.SCL_ARTC a ON a.ID_SCLAD=m.ID_SCLAD AND a.COD_ARTIC=m.NAME_PREDM
                  LEFT JOIN dbo._PARTNER o ON o.N_USER=CASE WHEN ISNULL(m.ORG_PREDM,'')<>'' THEN m.ORG_PREDM ELSE n.BRIEFORG END
                 WHERE m.DATE_PREDM>=? AND m.DATE_PREDM<? AND m.STND_UCHET=1
                   AND m.TYPDOCM_PR IN ('Р','П') AND m.ID_SCLAD NOT IN (%s)
            ) t GROUP BY t.sku,t.org,t.op,t.org_type,t.kind,t.ret
            """.formatted(String.join(",", Collections.nCopies(published.size(),"?")));
        Map<Key, Totals> totals = new LinkedHashMap<>();
        jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql);
            statement.setQueryTimeout(30);
            statement.setTimestamp(1,Timestamp.valueOf(from.atStartOfDay()));
            statement.setTimestamp(2,Timestamp.valueOf(through.plusDays(1).atStartOfDay()));
            for (int i=0; i<published.size(); i++) statement.setInt(3+i,published.get(i));
            return statement;
        }, (RowCallbackHandler) rs -> {
            String kind=rs.getString("kind");
            var movement=FolioProductMovementClassifier.classify(kind,kind,rs.getString("op"),
                    FolioProductSnapshotSourceDao.partnerOrganizationType(rs.getString("org_type")),true,rs.getBoolean("ret"));
            BigDecimal quantity=rs.getBigDecimal("units");
            if (quantity==null || !List.of("SALE","CUSTOMER_RETURN").contains(movement.movementClass())) return;
            String sku=rs.getString("sku"), org=rs.getString("org");
            if (sku==null || sku.isBlank()) return;
            Key key=new Key(sku.trim(), org==null ? "" : org.trim());
            BigDecimal amount = rs.getBigDecimal("sale_amount");
            if (amount == null) amount = BigDecimal.ZERO; // Match the movement snapshot decimal mapping.
            boolean sale = "SALE".equals(movement.movementClass());
            totals.merge(key, new Totals(sale ? quantity : quantity.negate(), sale ? amount : amount.negate()), Totals::add);
            if (totals.size()>50000) throw new IllegalStateException("Assortment supplement exceeds capacity");
        });
        List<Row> rows = new ArrayList<>();
        totals.forEach((key,total) -> {
            if (total.units().signum()!=0 || total.amount().signum()!=0) {
                rows.add(new Row(key.sku(),key.org(),total.units().stripTrailingZeros().toPlainString(),
                        total.amount().stripTrailingZeros().toPlainString()));
            }
        });
        return rows;
    }
}
