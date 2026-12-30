package org.example.proect.lavka.dao;

import org.example.proect.lavka.dao.mapper.SclArtcMapper;
import org.example.proect.lavka.dao.mapper.SclRestMapper;
import org.example.proect.lavka.dao.mapper.StockParamMapper;
import org.example.proect.lavka.dto.RestDtoOut;
import org.example.proect.lavka.dto.StockParamDtoOut;
import org.example.proect.lavka.dto.stock.NoMovementItem;
import org.example.proect.lavka.dto.stock.StockRow;
import org.example.proect.lavka.entity.SclArtc;
import org.example.proect.lavka.property.LavkaApiProperties;
import org.example.proect.lavka.utils.RetryLabel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Component;


import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;


import com.google.common.collect.Lists;

@Component
@RetryLabel("SclArtcDaoImpl")
@Retryable(
        include = {
                org.springframework.dao.DeadlockLoserDataAccessException.class,
                org.springframework.dao.CannotAcquireLockException.class,
                org.springframework.dao.QueryTimeoutException.class,
                org.springframework.dao.TransientDataAccessResourceException.class
        },
        maxAttempts = 4,
        backoff = @Backoff(delay = 200, multiplier = 2.0, maxDelay = 5000, random = true)
)
public class SclArtcDaoImpl implements SclArtcDao {

    private final JdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final LavkaApiProperties props;


    @Autowired
    public SclArtcDaoImpl(@Qualifier("folioJdbcTemplate")JdbcTemplate jdbcTemplate
            ,@Qualifier("folioNamedJdbc") NamedParameterJdbcTemplate namedJdbc
            ,LavkaApiProperties props) {
        this.jdbcTemplate = jdbcTemplate;
        this.namedJdbc = namedJdbc;
        this.props = props;
    }
    @Override
    @RetryLabel("SclArtcDaoImpl.findSkusWithMovement")
    public List<String> findSkusWithMovement(Set<Integer> scladIds,
                                             Instant from,
                                             Instant to,
                                             int limit,
                                             int offset) {
        int lim = Math.max(0, limit);
        int off = Math.max(0, offset);

        // ВСТАВЛЯЕМ ЧИСЛА В SQL (TOP не параметризуем)
        final String sql =
                "SELECT TOP " + lim + " sku\n" +
                        "FROM (\n" +
                        "    SELECT DISTINCT m.NAME_PREDM AS sku\n" +
                        "    FROM dbo.SCL_MOVE m\n" +
                        "    WHERE m.ID_SCLAD IN (:sclads)\n" +
                        "      AND m.DATE_PREDM >= :from\n" +
                        "      AND m.DATE_PREDM <  :to\n" +
                        "      AND m.NAME_PREDM NOT IN (\n" +
                        "          SELECT DISTINCT TOP " + off + " m2.NAME_PREDM\n" +
                        "          FROM dbo.SCL_MOVE m2\n" +
                        "          WHERE m2.ID_SCLAD IN (:sclads)\n" +
                        "            AND m2.DATE_PREDM >= :from\n" +
                        "            AND m2.DATE_PREDM <  :to\n" +
                        "          ORDER BY m2.NAME_PREDM\n" +
                        "      )\n" +
                        ") x\n" +
                        "ORDER BY x.sku";

        var params = new MapSqlParameterSource()
                .addValue("sclads", new ArrayList<>(scladIds))
                .addValue("from", java.sql.Timestamp.from(from))
                .addValue("to",   java.sql.Timestamp.from(to));

        return namedJdbc.query(sql, params, (rs, i) -> rs.getString("sku"));
    }

    @Override
    @RetryLabel("SclArtcDaoImpl.findSkusWithoutMovement")
    public List<NoMovementItem> findSkusWithoutMovement(
            Set<Integer> scladIds,
            List<String> opTypes,
            Instant from, Instant to,
            int limit, int offset
    ) {
        final int lim = Math.max(0, limit);
        final int off = Math.max(0, offset);

        final boolean hasOps = opTypes != null && !opTypes.isEmpty();
        String movFilter1 = (opTypes != null && !opTypes.isEmpty())
                ? "AND (m.VID_DOC IS NULL OR m.VID_DOC NOT IN (:ops))"
                : ""; // пусто — любое движение учитывается

        String movFilter2 = (opTypes != null && !opTypes.isEmpty())
                ? "AND (m2.VID_DOC IS NULL OR m2.VID_DOC NOT IN (:ops))"
                : "";

        final String sql = String.format("""
        SELECT TOP %d sku, title, total_qty
        FROM (
          SELECT a.COD_ARTIC AS sku,
                 MIN(a.NAME_ARTIC) AS title,
                 SUM(ISNULL(a.KON_KOLCH,0)) AS total_qty
          FROM dbo.SCL_ARTC a
          WHERE a.ID_SCLAD IN (:sclads)
            AND a.KON_KOLCH > 0
            AND NOT EXISTS (
              SELECT 1
              FROM dbo.SCL_MOVE m
              WHERE m.NAME_PREDM = a.COD_ARTIC
                AND m.ID_SCLAD   IN (:sclads)
                AND m.DATE_PREDM >= :from AND m.DATE_PREDM < :to
                %s
            )
          GROUP BY a.COD_ARTIC
        ) x
        WHERE x.sku NOT IN (
          SELECT DISTINCT TOP %d a2.COD_ARTIC
          FROM dbo.SCL_ARTC a2
          WHERE a2.ID_SCLAD IN (:sclads)
            AND a2.KON_KOLCH > 0
            AND NOT EXISTS (
              SELECT 1
              FROM dbo.SCL_MOVE m2
              WHERE m2.NAME_PREDM = a2.COD_ARTIC
                AND m2.ID_SCLAD   IN (:sclads)
                AND m2.DATE_PREDM >= :from AND m2.DATE_PREDM < :to
                %s
            )
          ORDER BY a2.COD_ARTIC
        )
        ORDER BY x.sku
        """, lim, movFilter1, off, movFilter2);

        var params = new MapSqlParameterSource()
                .addValue("sclads", new ArrayList<>(scladIds))
                .addValue("from",  Timestamp.from(from))
                .addValue("to",    Timestamp.from(to));

        if (opTypes != null && !opTypes.isEmpty()) {
            params.addValue("ops", opTypes);
        }

        return namedJdbc.query(sql, params, (rs, i) ->
                new NoMovementItem(
                        rs.getString("sku"),
                        rs.getString("title"),
                        rs.getDouble("total_qty")
                )
        );
    }

    // org.example.proect.lavka.dao.SclArtcDaoImpl
    @Override
    @RetryLabel("SclArtcDaoImpl.findFreeAll ")
        public List<StockRow> findFreeAll(Set<Integer> scladIds) {
            final String sql = """
            SELECT a.COD_ARTIC AS sku,
                   SUM(ISNULL(a.REZ_KOLCH,0)) AS free_qty
            FROM dbo.SCL_ARTC a
            WHERE a.ID_SCLAD IN (:sclads)
            GROUP BY a.COD_ARTIC
            ORDER BY a.COD_ARTIC
        """;

            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("sclads", new ArrayList<>(scladIds));

            return namedJdbc.query(sql, params, (rs, i) ->
                    new StockRow(rs.getString("sku"), rs.getInt("free_qty")));
        }

        @Override
        public List<StockRow> findFreeBySkus(Set<Integer> scladIds, List<String> skus) {
            // Stock lookup keys only strip U+0020. Keep raw aliases separate in the
            // aggregate: SQL Server's text comparison can hide trailing spaces.
            final String sql = """
        SELECT a.COD_ARTIC AS sku,
               SUM(ISNULL(a.REZ_KOLCH,0)) AS free_qty
        FROM dbo.SCL_ARTC a
        WHERE a.ID_SCLAD IN (:sclads)
          AND LTRIM(RTRIM(a.COD_ARTIC)) IN (:skus)
        GROUP BY a.COD_ARTIC, DATALENGTH(a.COD_ARTIC), CONVERT(VARBINARY(255), a.COD_ARTIC)
        ORDER BY a.COD_ARTIC
    """;

            List<StockRow> out = new ArrayList<>();

            // лимит параметров MSSQL: 2100 (конфигурируемый)
            // фактическое число параметров в запросе = |sclads| + |skus| + небольшой запас
            final int margin = 10;
            final int allowedSkusPerQuery = Math.max(1,
                    props.getMssqlMaxParams() - scladIds.size() - margin);

            // берём минимальный размер чанка между твоей "делёжкой" и лимитом БД
            final int chunkSize = Math.min(props.getSkuChunkSize(), allowedSkusPerQuery);

            for (List<String> chunk : Lists.partition(skus, chunkSize)) {
                MapSqlParameterSource params = new MapSqlParameterSource()
                        .addValue("sclads", new ArrayList<>(scladIds))
                        .addValue("skus", chunk);

                out.addAll(namedJdbc.query(sql, params, (rs, i) ->
                        new StockRow(rs.getString("sku"), rs.getInt("free_qty"))));
            }
            return out;
        }


    @Override
    public List<SclArtc> getAllBySupplierAndStockId(String supplier, long idStock) {
        try {
            return jdbcTemplate.query("SELECT COD_ARTIC,NAME_ARTIC,CENA_VALT,COD_VALT,KON_KOLCH,REZ_KOLCH," +
                            "EDIN_IZMER,EDN_V_UPAK,DOP2_ARTIC,DOP3_ARTIC,MIN_TVRZAP,MAX_TVRZAP,ID_SCLAD,BALL1," +
                            "BALL2,BALL4,BALL5,TIP_TOVR  FROM SCL_ARTC WHERE DOP2_ARTIC=? AND ID_SCLAD=?;",
                    new SclArtcMapper(), supplier, idStock);
        } catch (DataAccessException e) {
            return null;
        }
    }

    @Override
    public List<RestDtoOut> getRestByGoodsListAndStockList(List<String> namePredmList, List<Long> idList) {
        final String sql = """
        SELECT COD_ARTIC, ID_SCLAD, REZ_KOLCH, KON_KOLCH
        FROM SCL_ARTC
        WHERE COD_ARTIC IN (:skus)
          AND ID_SCLAD  IN (:ids)
    """;

        List<RestDtoOut> out = new ArrayList<>();

        // лимит по параметрам = ids + skus + запас
        final int margin = 10;
        final int allowedSkusPerQuery = Math.max(1,
                props.getMssqlMaxParams() - idList.size() - margin);

        final int chunkSize = Math.min(props.getSkuChunkSize(), allowedSkusPerQuery);

        for (List<String> chunk : Lists.partition(namePredmList, chunkSize)) {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("skus", chunk)
                    .addValue("ids", idList);

            out.addAll(namedJdbc.query(sql, params, new SclRestMapper()));
        }
        return out;
    }

    @Override
    public List<StockParamDtoOut> getStockParamByGoodsListAndStockList(List<String> namePredmList, List<Long> idList) {
        final String sql = """
        SELECT COD_ARTIC, ID_SCLAD, MIN_TVRZAP, MAX_TVRZAP, TIP_TOVR, BALL5
        FROM SCL_ARTC
        WHERE COD_ARTIC IN (:skus)
          AND ID_SCLAD  IN (:ids)
    """;

        List<StockParamDtoOut> out = new ArrayList<>();

        final int margin = 10;
        final int allowedSkusPerQuery = Math.max(1,
                props.getMssqlMaxParams() - idList.size() - margin);

        final int chunkSize = Math.min(props.getSkuChunkSize(), allowedSkusPerQuery);

        for (List<String> chunk : Lists.partition(namePredmList, chunkSize)) {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("skus", chunk)
                    .addValue("ids", idList);

            out.addAll(namedJdbc.query(sql, params, new StockParamMapper()));
        }
        return out;
    }

    @Override
    public List<SclArtc> getGoodsByNumDoc(long numDoc) {
        try {
            return jdbcTemplate.query("SELECT SCL_ARTC.COD_ARTIC, SCL_ARTC.NAME_ARTIC, SCL_ARTC.CENA_VALT, SCL_ARTC.COD_VALT, SCL_ARTC.KON_KOLCH, SCL_ARTC.REZ_KOLCH, SCL_ARTC.EDIN_IZMER,\n" +
                            "       SCL_ARTC.EDN_V_UPAK, SCL_ARTC.DOP2_ARTIC, SCL_ARTC.DOP3_ARTIC, SCL_ARTC.MIN_TVRZAP, SCL_ARTC.MAX_TVRZAP, SCL_ARTC.ID_SCLAD, SCL_ARTC.BALL1,\n" +
                            "       SCL_ARTC.BALL2, SCL_ARTC.BALL4, SCL_ARTC.BALL5, SCL_ARTC.TIP_TOVR\n" +
                            "FROM SCL_MOVE INNER JOIN SCL_ARTC ON (SCL_MOVE.ID_SCLAD = SCL_ARTC.ID_SCLAD) AND (SCL_MOVE.NAME_PREDM = SCL_ARTC.COD_ARTIC)\n" +
                            "WHERE (((SCL_MOVE.UNICUM_NUM)=?));",
                    new SclArtcMapper(), numDoc);
        } catch (DataAccessException e) {
            return null;
        }
    }
}

