package org.example.proect.lavka.dao.folio;

import com.zaxxer.hikari.HikariDataSource;
import org.example.proect.lavka.dto.folio.FolioCustomerBalanceResponse.Preorder;
import org.example.proect.lavka.service.folio.FolioPartnerNotFoundException;
import org.example.proect.lavka.utils.OrderedWork;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

@Repository
public class FolioCustomerBalanceDao {

    private static final String PROCEDURE = "dbo.I_DOLG_DOC";
    private static final String CALL_SQL = "{call " + PROCEDURE + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)}";
    private static final DateTimeFormatter FOLIO_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int MONEY_SCALE = 2;

    private static final Logger LOG = LoggerFactory.getLogger(FolioCustomerBalanceDao.class);
    private static final long[] DEADLOCK_DELAYS_MS = {500, 1500, 4000};
    private final DataSource dataSource;
    private final Clock clock;
    private static final int READ_TIMEOUT_SECONDS = 90;
    private int readers = 1;

    @Value("${lavka.folio.balance-snapshot.readers:1}")
    void setReaders(int readers) {
        int max = dataSource instanceof HikariDataSource pool
                ? Math.max(1, pool.getMaximumPoolSize() - 2) : 8;
        if (readers < 1 || readers > max) {
            throw new IllegalArgumentException("Invalid Folio balance readers; reserve two connections for other work");
        }
        this.readers = readers;
    }

    public FolioCustomerBalanceDao(DataSource dataSource) {
        this(dataSource, Clock.systemDefaultZone());
    }

    @Autowired
    public FolioCustomerBalanceDao(@Qualifier("folioDataSource") DataSource dataSource,
                                   @Qualifier("folioBalanceClock") Clock clock) {
        this.dataSource = dataSource;
        this.clock = clock;
    }

    public ProcedureResult load(String partnerId,
                                LocalDate dateFrom,
                                LocalDate dateTo,
                                List<Integer> warehouseIds,
                                boolean includeServicePayments) {
        try (ReadSession session = new ReadSession()) {
            return session.read(connection -> {
                String partnerName = findPartnerName(connection, partnerId);
                if (partnerName == null) throw new FolioPartnerNotFoundException(partnerId);
                return executeProcedure(connection, partnerId, partnerName, dateFrom, dateTo,
                        warehouseIds, includeServicePayments);
            });
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Read Folio customer balance", CALL_SQL, e);
        }
    }

    @FunctionalInterface
    private interface BalanceRead<T> {
        T run(Connection connection) throws SQLException;
    }

    /** Retry only a read discarded by SQL Server. Never replay a snapshot write or the consumer. */
    private final class ReadSession implements AutoCloseable {
        private Connection connection;

        <T> T read(BalanceRead<T> operation) throws SQLException {
            for (int retry = 0; ; retry++) {
                if (connection == null) connection = dataSource.getConnection();
                try {
                    return operation.run(connection);
                } catch (SQLException failure) {
                    if (retry >= DEADLOCK_DELAYS_MS.length || !isSqlServerDeadlock(failure)) throw failure;
                    close();
                    long delay = DEADLOCK_DELAYS_MS[retry];
                    LOG.warn("[folio.balance] SQL Server 1205, retrying this read {}/{} in {} ms",
                            retry + 1, DEADLOCK_DELAYS_MS.length, delay);
                    try {
                        pauseBeforeRetry(delay);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        failure.addSuppressed(stopped);
                        throw failure;
                    }
                }
            }
        }

        @Override public void close() {
            disposeConnection(connection);
            connection = null;
        }
    }

    void pauseBeforeRetry(long delayMillis) throws InterruptedException {
        Thread.sleep(delayMillis);
    }

    private static boolean isSqlServerDeadlock(SQLException error) {
        for (Throwable cause : error) {
            if (cause instanceof SQLException sql && sql.getErrorCode() == 1205) return true;
        }
        return false;
    }

    /**
     * Loads filtered partners in disposable MSSQL sessions. I_DOLG_DOC has no
     * all-partners mode, so the canonical procedure is invoked once per candidate,
     * without an HTTP loop or reconnecting for every partner.
     */
    public List<PartnerBalanceResult> loadForPartners(String q,
                                                      List<String> types,
                                                      LocalDate dateFrom,
                                                      LocalDate dateTo,
                                                      boolean includeServicePayments) {
        List<PartnerBalanceResult> results = new ArrayList<>();
        forEachPartnerBalance(
                q, types, dateFrom, dateTo, includeServicePayments, results::add
        );
        return List.copyOf(results);
    }

    /**
     * One private session per reader. Only the original thread delivers results to
     * the snapshot consumer, in candidate order. A single reader preserves the old path.
     */
    public int forEachPartnerBalance(String q,
                                     List<String> types,
                                     LocalDate dateFrom,
                                     LocalDate dateTo,
                                     boolean includeServicePayments,
                                     Consumer<PartnerBalanceResult> consumer) {
        try (ReadSession session = new ReadSession()) {
            List<PartnerCandidate> candidates = session.read(c -> findPartnerCandidates(c, q, types));
            if (readers > 1 && !candidates.isEmpty()) {
                session.close();
                readParallel(candidates, dateFrom, dateTo, includeServicePayments, consumer);
                return candidates.size();
            }
            for (PartnerCandidate candidate : candidates) {
                ProcedureResult balance = session.read(c -> executeProcedure(
                        c, candidate.shortName(), candidate.name(), dateFrom, dateTo, List.of(), includeServicePayments));
                consumer.accept(new PartnerBalanceResult(candidate, balance));
            }
            return candidates.size();
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Read Folio customer debtors", CALL_SQL, e);
        }
    }

    private void readParallel(List<PartnerCandidate> candidates, LocalDate from, LocalDate to,
                              boolean payments, Consumer<PartnerBalanceResult> consumer) {
        ThreadLocal<ReadSession> sessions = ThreadLocal.withInitial(ReadSession::new);
        // A one-candidate list still needs a worker for session cleanup and timeout handling.
        LOG.info("[folio.balance] readers={} candidates={}", Math.min(readers, candidates.size()), candidates.size());
        try (var work = new OrderedWork("folio-balance-read", readers, () -> {
            sessions.get().close();
            sessions.remove();
        }, 300)) {
            for (PartnerCandidate partner : candidates) {
                work.submit(() -> {
                    try {
                        return sessions.get().read(c -> {
                            // Timestamp the successful attempt, never the later ordered delivery.
                            LocalDateTime readAt = LocalDateTime.now(clock);
                            var balance = executeProcedure(c, partner.shortName(), partner.name(),
                                    from, to, List.of(), payments, READ_TIMEOUT_SECONDS);
                            return new PartnerBalanceResult(partner, balance, readAt);
                        });
                    } catch (SQLException failure) {
                        throw new UncategorizedSQLException("Read Folio customer debtors", CALL_SQL, failure);
                    }
                }, consumer);
            }
            work.drain();
        }
    }

    private ProcedureResult executeProcedure(Connection connection,
                                             String partnerId,
                                             String partnerName,
                                             LocalDate dateFrom,
                                             LocalDate dateTo,
                                             List<Integer> warehouseIds,
                                             boolean includeServicePayments) throws SQLException {
        return executeProcedure(connection, partnerId, partnerName, dateFrom, dateTo,
                warehouseIds, includeServicePayments, 0);
    }

    private ProcedureResult executeProcedure(Connection connection, String partnerId, String partnerName,
                                             LocalDate dateFrom, LocalDate dateTo, List<Integer> warehouseIds,
                                             boolean includeServicePayments, int timeout) throws SQLException {
        List<RawRow> rows = new ArrayList<>();
        BigDecimal openingBalance;
        BigDecimal openingCurrencyBalance;
        String openingCurrencyCode;

        try (CallableStatement statement = connection.prepareCall(CALL_SQL)) {
            if (timeout > 0) statement.setQueryTimeout(timeout);
            bind(statement, partnerId, dateFrom, dateTo, warehouseIds, includeServicePayments);

            boolean hasResult = statement.execute();
            while (true) {
                if (hasResult) {
                    try (ResultSet resultSet = statement.getResultSet()) {
                        if (isDetailedBalanceResult(resultSet)) {
                            int sourceOrder = rows.size();
                            while (resultSet.next()) {
                                rows.add(mapRow(resultSet, sourceOrder++));
                            }
                        }
                    }
                } else if (statement.getUpdateCount() == -1) {
                    break;
                }
                hasResult = statement.getMoreResults();
            }

            openingBalance = outDecimal(statement, 7);
            openingCurrencyBalance = outDecimal(statement, 8);
            openingCurrencyCode = trimToNull(statement.getString(9));
        }

        return new ProcedureResult(
                partnerId,
                partnerName,
                openingBalance,
                openingCurrencyBalance,
                openingCurrencyCode,
                List.copyOf(rows),
                loadPreorders(connection, partnerId, dateTo, warehouseIds, timeout)
        );
    }

    List<Preorder> loadPreorders(
            Connection connection, String partnerId, LocalDate asOf, List<Integer> warehouses) throws SQLException {
        return loadPreorders(connection, partnerId, asOf, warehouses, 0);
    }

    private List<Preorder> loadPreorders(Connection connection, String partnerId, LocalDate asOf,
                                         List<Integer> warehouses, int timeout) throws SQLException {
        String sql = "SELECT n.UNICUM_NUM, n.N_PLAT_POR, n.DATE_P_POR, n.ID_SCLAD, n.SUM_POR, n.L_CP2_PLAT "
                + "FROM dbo.SCL_NAKL n WITH (NOLOCK) WHERE n.BRIEFORG = ? AND "
                + FolioPreorderRule.PREDICATE + " AND n.DATE_P_POR >= ? AND n.DATE_P_POR < ?";
        if (!warehouses.isEmpty()) {
            sql += " AND NOT EXISTS (SELECT 1 FROM dbo.SCL_MOVE m WITH (NOLOCK)"
                    + " WHERE m.UNICUM_NUM = n.UNICUM_NUM AND (m.ID_SCLAD IS NULL OR m.ID_SCLAD NOT IN ("
                    + String.join(",", java.util.Collections.nCopies(warehouses.size(), "?")) + ")))";
        }
        sql += " ORDER BY n.DATE_P_POR, n.UNICUM_NUM";
        var result = new ArrayList<Preorder>();
        try (var statement = connection.prepareStatement(sql)) {
            if (timeout > 0) statement.setQueryTimeout(timeout);
            statement.setString(1, partnerId);
            statement.setTimestamp(2, java.sql.Timestamp.valueOf(asOf.minusMonths(6).atStartOfDay()));
            statement.setTimestamp(3, java.sql.Timestamp.valueOf(asOf.plusDays(1).atStartOfDay()));
            for (int i = 0; i < warehouses.size(); i++) statement.setInt(i + 4, warehouses.get(i));
            try (var rs = statement.executeQuery()) {
                while (rs.next()) {
                    var amount = rs.getBigDecimal("SUM_POR");
                    result.add(new Preorder(
                            rs.getLong("UNICUM_NUM"), rs.getBigDecimal("N_PLAT_POR") == null ? "" : rs.getBigDecimal("N_PLAT_POR").stripTrailingZeros().toPlainString(),
                            rs.getTimestamp("DATE_P_POR").toLocalDateTime().toLocalDate(),
                            rs.getObject("ID_SCLAD") == null ? null : ((Number) rs.getObject("ID_SCLAD")).intValue(), money(amount),
                            rs.getString("L_CP2_PLAT")));
                }
            }
        }
        return List.copyOf(result);
    }

    private List<PartnerCandidate> findPartnerCandidates(Connection connection,
                                                         String q,
                                                         List<String> types) throws SQLException {
        StringBuilder sql = new StringBuilder("""
                SELECT N_USER, NAME_USER, MY_ORGANIZ
                FROM dbo._PARTNER WITH (NOLOCK)
                WHERE N_USER IS NOT NULL
                  AND LTRIM(RTRIM(N_USER)) <> ''
                """);
        List<String> params = new ArrayList<>();

        if (types != null && !types.isEmpty()) {
            sql.append(" AND MY_ORGANIZ IN (");
            for (int i = 0; i < types.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append('?');
                params.add(types.get(i));
            }
            sql.append(')');
        }

        String search = trimToNull(q);
        if (search != null) {
            sql.append(" AND (N_USER LIKE ? OR NAME_USER LIKE ? OR NAMEP_USER LIKE ?)");
            String pattern = "%" + search + "%";
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
        }
        sql.append(" ORDER BY N_USER");

        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            if (readers > 1) statement.setQueryTimeout(READ_TIMEOUT_SECONDS);
            for (int i = 0; i < params.size(); i++) {
                statement.setString(i + 1, params.get(i));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                List<PartnerCandidate> candidates = new ArrayList<>();
                while (resultSet.next()) {
                    String shortName = trimToNull(resultSet.getString(1));
                    if (shortName == null) {
                        continue;
                    }
                    String name = trimToNull(resultSet.getString(2));
                    candidates.add(new PartnerCandidate(
                            shortName,
                            name == null ? shortName : name,
                            trimToNull(resultSet.getString(3)),
                            "",
                            ""
                    ));
                }
                return candidates;
            }
        }
    }

    private String findPartnerName(Connection connection, String partnerId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT NAME_USER FROM dbo._PARTNER WITH (NOLOCK) WHERE N_USER = ?")) {
            statement.setString(1, partnerId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                String name = trimToNull(resultSet.getString(1));
                return name == null ? partnerId : name;
            }
        }
    }

    private void bind(CallableStatement statement,
                      String partnerId,
                      LocalDate dateFrom,
                      LocalDate dateTo,
                      List<Integer> warehouseIds,
                      boolean includeServicePayments) throws SQLException {
        statement.setNull(1, Types.INTEGER);
        String warehouseMembership = warehouseMembership(warehouseIds);
        if (warehouseMembership == null) {
            statement.setNull(2, Types.VARCHAR);
        } else {
            statement.setString(2, warehouseMembership);
        }
        statement.setString(3, FOLIO_DATE.format(dateFrom));
        statement.setString(4, FOLIO_DATE.format(dateTo));
        statement.setString(5, partnerId);
        statement.setBoolean(6, false);

        registerFloatInOut(statement, 7);
        registerFloatInOut(statement, 8);
        statement.registerOutParameter(9, Types.VARCHAR);
        statement.setString(9, "");
        registerFloatInOut(statement, 10);
        registerFloatInOut(statement, 11);

        statement.setInt(12, 2);
        statement.setBoolean(13, includeServicePayments);
    }

    private static void registerFloatInOut(CallableStatement statement, int index) throws SQLException {
        statement.registerOutParameter(index, Types.DOUBLE);
        statement.setDouble(index, 0D);
    }

    private static boolean isDetailedBalanceResult(ResultSet resultSet) throws SQLException {
        if (resultSet == null) {
            return false;
        }
        ResultSetMetaData metadata = resultSet.getMetaData();
        if (metadata.getColumnCount() < 41) {
            return false;
        }
        return "DATE_P_POR".equalsIgnoreCase(metadata.getColumnLabel(1))
                && "TYPE_DOC".equalsIgnoreCase(metadata.getColumnLabel(2));
    }

    private static RawRow mapRow(ResultSet resultSet, int sourceOrder) throws SQLException {
        return new RawRow(
                sourceOrder,
                toLocalDateTime(resultSet, 1),
                trimToNull(resultSet.getString(2)),
                trimToNull(resultSet.getString(3)),
                trimToNull(resultSet.getString(4)),
                decimal(resultSet, 5),
                nullableLong(resultSet, 8),
                nullableInteger(resultSet, 9),
                trimToNull(resultSet.getString(10)),
                trimToNull(resultSet.getString(11)),
                decimal(resultSet, 14),
                decimal(resultSet, 15),
                trimToNull(resultSet.getString(16)),
                trimToNull(resultSet.getString(17)),
                toLocalDateTime(resultSet, 18),
                toLocalDateTime(resultSet, 19),
                trimToNull(resultSet.getString(27)),
                trimToNull(resultSet.getString(28))
        );
    }

    private static BigDecimal decimal(ResultSet resultSet, int column) throws SQLException {
        BigDecimal value = resultSet.getBigDecimal(column);
        return money(value);
    }

    private static BigDecimal outDecimal(CallableStatement statement, int index) throws SQLException {
        BigDecimal value = statement.getBigDecimal(index);
        return money(value);
    }

    private static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private static Long nullableLong(ResultSet resultSet, int column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() || value == 0L ? null : value;
    }

    private static Integer nullableInteger(ResultSet resultSet, int column) throws SQLException {
        String raw = trimToNull(resultSet.getString(column));
        if (raw == null) {
            return null;
        }
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static LocalDateTime toLocalDateTime(ResultSet resultSet, int column) throws SQLException {
        java.sql.Timestamp value = resultSet.getTimestamp(column);
        return value == null ? null : value.toLocalDateTime();
    }

    private static String warehouseMembership(List<Integer> warehouseIds) {
        if (warehouseIds == null || warehouseIds.isEmpty()) {
            return null;
        }
        StringBuilder value = new StringBuilder(",");
        for (Integer warehouseId : warehouseIds) {
            value.append(warehouseId).append(',');
        }
        return value.toString();
    }

    private void disposeConnection(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            if (dataSource instanceof HikariDataSource hikariDataSource) {
                // I_DOLG_DOC executes SET DATEFORMAT dmy. Do not return that session state to the pool.
                hikariDataSource.evictConnection(connection);
            }
        } catch (RuntimeException ignored) {
            // close below remains the fallback
        } finally {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // the original SQL exception, if any, is more useful
            }
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public record ProcedureResult(
            String partnerId,
            String partnerName,
            BigDecimal openingBalance,
            BigDecimal openingCurrencyBalance,
            String openingCurrencyCode,
            List<RawRow> rows,
            List<Preorder> preorders
    ) {
        public ProcedureResult(String partnerId, String partnerName, BigDecimal openingBalance,
                BigDecimal openingCurrencyBalance, String openingCurrencyCode, List<RawRow> rows) {
            this(partnerId, partnerName, openingBalance, openingCurrencyBalance, openingCurrencyCode, rows, List.of());
        }
    }

    public record PartnerCandidate(
            String shortName,
            String name,
            String type,
            String city,
            String phone
    ) {
    }

    public record PartnerBalanceResult(
            PartnerCandidate partner,
            ProcedureResult balance,
            LocalDateTime readAt
    ) {
        public PartnerBalanceResult(PartnerCandidate partner, ProcedureResult balance) {
            this(partner, balance, null);
        }
    }

    public record RawRow(
            int sourceOrder,
            LocalDateTime documentDate,
            String documentType,
            String documentNumber,
            String basis,
            BigDecimal amount,
            Long documentId,
            Integer warehouseId,
            String warehouseName,
            String folioDocumentKind,
            BigDecimal rawCashPayment,
            BigDecimal rawBankPayment,
            String myOrganization,
            String invoiceNumber,
            LocalDateTime invoiceDate,
            LocalDateTime controlDate,
            String payerName,
            String note
    ) {
    }
}
