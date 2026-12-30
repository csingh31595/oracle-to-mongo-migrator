import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Updates;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Random;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

/** The original PL/SQL on Oracle and the Java on MongoDB, same rows, results compared. */
class CompareProcessStockTransfersTest {

    record Stock(int warehouse, String sku, long onHand) {}
    record Req(int id, int from, int to, String sku, Long qty, String cost, LocalDateTime on, String status) {}
    record Res(int id, int request) {}
    record Data(List<Stock> stock, List<Req> requests, List<Res> reservations) {}

    /** Everything a run leaves behind. The text of the catch-all error row is compared separately. */
    record Outcome(boolean raised, List<String> stock, List<String> requests, List<String> reservations,
                   List<String> ledger, List<String> runs, List<String> errors) {}

    /** Arranges a clash: a row already holding a key the job will use. */
    enum Clash { NONE, LEDGER_4, RUN_1, ERROR_1, ERROR_2 }

    private static final LocalDateTime RUN = at("2026-03-15T10:30");
    private static final String[] TABLES =
            {"stock", "transfer_requests", "reservations", "stock_ledger", "transfer_runs", "transfer_errors"};
    private static final String[] SEQUENCES = {"ledger_seq", "run_seq", "error_seq"};

    private static Connection oracle;
    private static MongoClient client;
    private static MongoDatabaseFactory factory;
    private static MongoTemplate mongo;
    private static String oracleError;
    private static String javaError;

    @BeforeAll
    static void connect() throws Exception {
        oracle = open();
        Path examples = Path.of("../../../examples");
        for (String sql : Files.readString(examples.resolve("process_stock_transfers_schema.sql")).split(";")) {
            if (!sql.isBlank()) {
                ddl(sql);
            }
        }
        ddl(Files.readString(examples.resolve("process_stock_transfers.sql")).replaceAll("(?m)^/\\s*$", ""));
        try (Statement s = oracle.createStatement();
             ResultSet r = s.executeQuery("SELECT name, line, text FROM user_errors")) {
            if (r.next()) {
                throw new IllegalStateException(r.getString(1) + " line " + r.getInt(2) + ": " + r.getString(3));
            }
        }
        client = MongoClients.create(System.getenv("MONGODB_URI"));
        factory = new SimpleMongoClientDatabaseFactory(client, "compare");
        mongo = new MongoTemplate(factory);
    }

    private static Connection open() throws SQLException {
        Connection c = DriverManager.getConnection(
                System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"));
        c.setAutoCommit(false);
        return c;
    }

    private static void ddl(String sql) throws SQLException {
        try (Statement s = oracle.createStatement()) {
            s.setEscapeProcessing(false);
            s.execute(sql);
        }
    }

    @AfterAll
    static void disconnect() throws SQLException {
        oracle.close();
        client.close();
    }

    @BeforeEach
    void reset() throws SQLException {
        oracle.rollback();
        try (Statement s = oracle.createStatement()) {
            for (String table : TABLES) {
                s.execute("DELETE FROM " + table);
            }
            oracle.commit();
            for (String sequence : SEQUENCES) {
                s.execute("ALTER SEQUENCE " + sequence + " RESTART START WITH 1");
            }
        }
        mongo.getDb().drop();
        unique("stock", new Document("warehouse_id", 1).append("sku", 1));
        unique("transfer_requests", new Document("request_id", 1));
        unique("reservations", new Document("reservation_id", 1));
        unique("stock_ledger", new Document("ledger_id", 1));
        unique("transfer_runs", new Document("run_id", 1));
        unique("transfer_errors", new Document("error_id", 1));
        mongo.createCollection("counters");
        for (String sequence : SEQUENCES) {
            mongo.insert(new Document("_id", sequence).append("value", 0L), "counters");
        }
    }

    // ---- scenarios -------------------------------------------------------

    @Test
    void r1_noRows() throws Exception {
        assertSame(new Data(List.of(), List.of(), List.of()), Clash.NONE, RUN, 100);
    }

    @Test
    void r2_mixedRun() throws Exception {
        assertSame(mixed(), Clash.NONE, RUN, 100);
    }

    @Test
    void r3_nullRunDate() throws Exception {
        assertSame(mixed(), Clash.NONE, null, 100);
    }

    @Test
    void r3_nullMaxQty() throws Exception {
        assertSame(mixed(), Clash.NONE, RUN, null);
    }

    @Test
    void r3_defaultMaxQty() throws Exception {
        seed(new Data(List.of(new Stock(1, "A", 1000)),
                List.of(req(1, 1, 2, 100L, "1.00"), req(2, 1, 2, 101L, "1.00")), List.of()), Clash.NONE);
        try (CallableStatement call = oracle.prepareCall("{call process_stock_transfers(?)}")) {
            call.setTimestamp(1, Timestamp.valueOf(RUN));
            call.execute();
        }
        Outcome expected = oracleState(false);
        new ProcessStockTransfers(mongo, new MongoTransactionManager(factory)).run(RUN);
        assertEquals(expected, javaState(false));
    }

    @Test
    void r4_nulls() throws Exception {
        assertSame(data(req(1, 1, 2, null, "1.00"), req(2, 1, 2, 500L, null), req(3, 1, 2, null, null)),
                Clash.NONE, RUN, 100);
    }

    @Test
    void r5_boundaries() throws Exception {
        List<Req> requests = new ArrayList<>(List.of(
                req(1, 1, 2, 0L, "1.00"), req(2, 1, 2, 1L, "1.00"), req(3, 1, 2, 10L, "1.00"),
                req(4, 1, 2, 11L, "1.00"), new Req(5, 1, 2, "B", 5L, "1.00", at("2026-03-02T00:00"), "PENDING"),
                new Req(6, 1, 2, "B", 3L, "1.00", at("2026-03-02T00:00"), "PENDING"),
                new Req(7, 1, 2, "B", 1L, "1.00", at("2026-03-02T00:00"), "PENDING"),
                req(8, 9, 2, 1L, "1.00"),
                new Req(9, 1, 2, "A", 1L, "1.00", at("2026-03-15T23:59:59"), "PENDING"),
                new Req(10, 1, 2, "A", 1L, "1.00", at("2026-03-16T00:00"), "PENDING"),
                new Req(11, 1, 2, "A", 1L, "1.00", at("2026-03-01T00:00"), "DONE")));
        assertSame(new Data(List.of(new Stock(1, "A", 100), new Stock(1, "B", 4)), requests, List.of()),
                Clash.NONE, RUN, 10);
    }

    @Test
    void r6_sameWarehouse() throws Exception {
        assertSame(new Data(List.of(new Stock(2, "A", 3)),
                List.of(req(1, 1, 1, 5L, "1.00"), req(2, 2, 2, 50L, "1.00"), req(3, 3, 3, 500L, "1.00")),
                List.of()), Clash.NONE, RUN, 100);
    }

    @Test
    void r7_leapDayMonthEndAndTime() throws Exception {
        for (String run : new String[] {"2028-02-29T08:15:30", "2026-03-31T23:59:59", "2026-12-31T00:00"}) {
            reset();
            LocalDateTime when = at(run);
            LocalDateTime next = when.toLocalDate().plusDays(1).atStartOfDay();
            assertSame(new Data(List.of(new Stock(1, "A", 10)), List.of(
                    new Req(1, 1, 2, "A", 1L, "1.00", next.minusSeconds(1), "PENDING"),
                    new Req(2, 1, 2, "A", 1L, "1.00", next, "PENDING")), List.of()), Clash.NONE, when, 100);
        }
    }

    @Test
    void r8_negativeCostAndLargestValue() throws Exception {
        assertSame(new Data(List.of(new Stock(1, "A", 9_999_999_999L)),
                List.of(req(1, 1, 2, 100L, "99999999.99"), req(2, 1, 2, 1L, "-3.33")), List.of()),
                Clash.NONE, RUN, 100);
    }

    @Test
    void r10_negativeQtyBreaksStockCheck() throws Exception {
        assertSame(data(req(1, 1, 2, 4L, "1.00"), req(2, 1, 2, 500L, "1.00"), req(3, 1, 4, -1L, "1.00")),
                Clash.NONE, RUN, 100);
    }

    @Test
    void r10_nullCostOnValidRequest() throws Exception {
        assertSame(data(req(1, 1, 2, 4L, "1.00"), req(2, 1, 2, 500L, "1.00"), req(3, 1, 2, 1L, null)),
                Clash.NONE, RUN, 100);
    }

    @Test
    void r10_valueOverflow() throws Exception {
        assertSame(data(req(1, 1, 2, 4L, "1.00"), req(2, 1, 2, 101L, "99999999.99")), Clash.NONE, RUN, 100);
    }

    @Test
    void r10_totalOverflow() throws Exception {
        assertSame(new Data(List.of(new Stock(1, "A", 1000)),
                List.of(req(1, 1, 2, 100L, "99999999.99"), req(2, 1, 2, 100L, "99999999.99")), List.of()),
                Clash.NONE, RUN, 100);
    }

    @Test
    void r10_destinationOverflow() throws Exception {
        assertSame(new Data(List.of(new Stock(1, "A", 10), new Stock(2, "A", 9_999_999_999L)),
                List.of(req(1, 1, 2, 1L, "1.00")), List.of()), Clash.NONE, RUN, 100);
    }

    @Test
    void r10_ledgerClashHalfwayThroughAMove() throws Exception {
        assertSame(mixed(), Clash.LEDGER_4, RUN, 100);
    }

    @Test
    void r10_runRowClashAtTheEnd() throws Exception {
        assertSame(mixed(), Clash.RUN_1, RUN, 100);
    }

    @Test
    void r11_loggingFirstRejectionFails() throws Exception {
        assertSame(mixed(), Clash.ERROR_1, RUN, 100);
    }

    @Test
    void r11_loggingSecondRejectionFails() throws Exception {
        assertSame(mixed(), Clash.ERROR_2, RUN, 100);
    }

    @Test
    void r11_sequencesAfterSuccess() throws Exception {
        assertSequences(mixed(), Clash.NONE, RUN);
    }

    @Test
    void r11_sequencesAfterLedgerClash() throws Exception {
        assertSequences(mixed(), Clash.LEDGER_4, RUN);
    }

    @Test
    void r11_sequencesAfterNullCost() throws Exception {
        assertSequences(data(req(1, 1, 2, 1L, null)), Clash.NONE, RUN);
    }

    @Test
    void r11_sequencesAfterNullRunDate() throws Exception {
        assertSequences(mixed(), Clash.NONE, null);
    }

    @Test
    void r9_catchAllErrorRowTextIsSqlerrm() throws Exception {
        seed(data(req(1, 1, 4, -1L, "1.00")), Clash.NONE);
        runOracle(RUN, 100);
        runJava(RUN, 100);
        String text = "SELECT message FROM transfer_errors WHERE request_id IS NULL";
        assertEquals(rows(text), List.of(String.valueOf(mongo.getDb().getCollection("transfer_errors")
                .find(Filters.eq("request_id", null)).first().getString("message"))));
    }

    @Test
    void r13_twice() throws Exception {
        seed(mixed(), Clash.NONE);
        runOracle(RUN, 100);
        runOracle(RUN, 100);
        runJava(RUN, 100);
        runJava(RUN, 100);
        assertEquals(oracleState(false), javaState(false));
    }

    @Test
    void randomData() throws Exception {
        int raised = 0;
        int ledgerRows = 0;
        int errorRows = 0;
        for (int seed = 1; seed <= 300; seed++) {
            reset();
            Random r = new Random(seed);
            Data data = random(r);
            Integer max = r.nextInt(8) == 0 ? null : r.nextInt(30);
            seed(data, Clash.NONE);
            Outcome expected = runOracle(RUN, max);
            assertEquals(expected, runJava(RUN, max), "seed " + seed + " " + data + " max " + max);
            raised += expected.raised() ? 1 : 0;
            ledgerRows += expected.ledger().size();
            errorRows += expected.errors().size();
        }
        System.out.println("RANDOM raised " + raised + ", ledger rows " + ledgerRows + ", error rows " + errorRows);
    }

    // ---- another session -------------------------------------------------

    /** What another session sees of the error log and ledger while the run waits on a locked row. */
    @Test
    void r12_errorRowsVisibleDuringTheRun() throws Exception {
        seed(mixed(), Clash.NONE);
        List<Object> fromOracle = new ArrayList<>();
        try (Connection other = open(); Connection reader = open()) {
            execute(other, "UPDATE stock SET updated_on = NULL WHERE warehouse_id = 3");
            Thread peek = later(2500, () -> {
                fromOracle.add(count(reader, "transfer_errors"));
                fromOracle.add(count(reader, "stock_ledger"));
                other.commit();
            });
            runOracle(RUN, 100);
            peek.join();
        }
        List<Object> fromJava = new ArrayList<>();
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            lockStock(other, 3, Updates.set("x", 1));
            Thread peek = later(2500, () -> {
                fromJava.add(mongo.getDb().getCollection("transfer_errors").countDocuments());
                fromJava.add(mongo.getDb().getCollection("stock_ledger").countDocuments());
                other.commitTransaction();
            });
            runJava(RUN, 100);
            peek.join();
        }
        assertEquals(fromOracle.toString(), fromJava.toString());
        assertEquals(oracleState(false), javaState(false));
    }

    @Test
    void r12_sourceStockLoweredWhileRunWaits() throws Exception {
        seed(mixed(), Clash.NONE);
        try (Connection other = open()) {
            execute(other, "UPDATE stock SET on_hand = 5 WHERE warehouse_id = 1");
            Thread commit = later(1500, other::commit);
            runOracle(RUN, 100);
            commit.join();
        }
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            lockStock(other, 1, Updates.set("on_hand", 5L));
            Thread commit = later(1500, other::commitTransaction);
            runJava(RUN, 100);
            commit.join();
        }
        assertEquals(oracleState(false), javaState(false));
    }

    @Test
    void r12_requestQtyChangedBeforeTheRunLocksIt() throws Exception {
        seed(mixed(), Clash.NONE);
        try (Connection other = open()) {
            execute(other, "UPDATE transfer_requests SET qty = 2 WHERE request_id = 1");
            Thread commit = later(1500, other::commit);
            runOracle(RUN, 100);
            commit.join();
        }
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("transfer_requests")
                    .updateOne(other, Filters.eq("request_id", 1), Updates.set("qty", 2L));
            Thread commit = later(1500, other::commitTransaction);
            runJava(RUN, 100);
            commit.join();
        }
        assertEquals(oracleState(false), javaState(false));
    }

    /** A change to a request made after the run has started, while the run waits for stock. */
    @Test
    void r12_requestQtyChangedAfterTheRunStarted() throws Exception {
        seed(mixed(), Clash.NONE);
        try (Connection holder = open(); Connection changer = open()) {
            execute(holder, "UPDATE stock SET updated_on = NULL WHERE warehouse_id = 3");
            Thread change = later(1000, () -> {
                // waits for the run's lock on the request, so it applies after the run commits
                execute(changer, "UPDATE transfer_requests SET qty = 2 WHERE request_id = 3");
                changer.commit();
            });
            Thread commit = later(2500, holder::commit);
            runOracle(RUN, 100);
            commit.join();
            change.join();
        }
        try (ClientSession holder = client.startSession()) {
            holder.startTransaction();
            lockStock(holder, 3, Updates.set("x", 1));
            Thread change = later(1000, () -> mongo.getDb().getCollection("transfer_requests")
                    .updateOne(Filters.eq("request_id", 3), Updates.set("qty", 2L)));
            Thread commit = later(2500, holder::commitTransaction);
            runJava(RUN, 100);
            commit.join();
            change.join();
        }
        assertEquals(oracleState(false), javaState(false));
    }

    @Test
    void r12_destinationRowInsertedByAnotherSession() throws Exception {
        Data data = data(req(1, 1, 4, 2L, "1.00"));
        seed(data, Clash.NONE);
        try (Connection other = open()) {
            execute(other, "INSERT INTO stock VALUES (4, 'A', 7, NULL)");
            Thread commit = later(1500, other::commit);
            runOracle(RUN, 100);
            commit.join();
        }
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("stock").insertOne(other,
                    new Document("warehouse_id", 4).append("sku", "A").append("on_hand", 7L));
            Thread commit = later(1500, other::commitTransaction);
            runJava(RUN, 100);
            commit.join();
        }
        assertEquals(oracleState(false), javaState(false));
    }

    // ---- data ------------------------------------------------------------

    private static Req req(int id, int from, int to, Long qty, String cost) {
        return new Req(id, from, to, "A", qty, cost, at("2026-03-01T00:00").plusMinutes(id), "PENDING");
    }

    private static Data data(Req... requests) {
        return new Data(List.of(new Stock(1, "A", 10), new Stock(3, "A", 0)), List.of(requests),
                List.of(new Res(1, 1), new Res(2, 2)));
    }

    /** Move, reject, move, reject (no source row), move. */
    private static Data mixed() {
        return data(req(1, 1, 2, 4L, "2.50"), req(2, 1, 2, 500L, "1.00"), req(3, 1, 3, 3L, "1.00"),
                req(4, 9, 2, 1L, "1.00"), req(5, 1, 2, 2L, "1.00"));
    }

    private static Data random(Random r) {
        List<Stock> stock = new ArrayList<>();
        for (int w = 1; w <= 4; w++) {
            for (String sku : new String[] {"A", "B"}) {
                if (r.nextInt(3) != 0) {
                    stock.add(new Stock(w, sku, r.nextInt(30)));
                }
            }
        }
        List<Req> requests = new ArrayList<>();
        List<Res> reservations = new ArrayList<>();
        int count = r.nextInt(12);
        for (int id = 1; id <= count; id++) {
            Long qty = r.nextInt(12) == 0 ? null : (long) (r.nextInt(25) - (r.nextInt(8) == 0 ? 5 : 0));
            String cost = r.nextInt(20) == 0 ? null : BigDecimal.valueOf(r.nextInt(100_000) - 100, 2).toPlainString();
            requests.add(new Req(id, 1 + r.nextInt(5), 1 + r.nextInt(5), r.nextBoolean() ? "A" : "B", qty, cost,
                    at("2026-03-13T00:00").plusHours(r.nextInt(6) * 12L), r.nextInt(8) == 0 ? "DONE" : "PENDING"));
            if (r.nextBoolean()) {
                reservations.add(new Res(id, id));
            }
        }
        return new Data(stock, requests, reservations);
    }

    private static void seed(Data data, Clash clash) throws SQLException {
        for (Stock s : data.stock()) {
            insert("INSERT INTO stock VALUES (?, ?, ?, NULL)", s.warehouse(), s.sku(), s.onHand());
            mongo.insert(new Document("warehouse_id", s.warehouse()).append("sku", s.sku())
                    .append("on_hand", s.onHand()), "stock");
        }
        for (Req q : data.requests()) {
            insert("INSERT INTO transfer_requests VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL)", q.id(), q.from(), q.to(),
                    q.sku(), q.qty(), q.cost() == null ? null : new BigDecimal(q.cost()),
                    Timestamp.valueOf(q.on()), q.status());
            mongo.insert(new Document("request_id", q.id()).append("from_warehouse", q.from())
                    .append("to_warehouse", q.to()).append("sku", q.sku()).append("qty", q.qty())
                    .append("unit_cost", money(q.cost())).append("requested_on", date(q.on()))
                    .append("status", q.status()), "transfer_requests");
        }
        for (Res v : data.reservations()) {
            insert("INSERT INTO reservations VALUES (?, ?)", v.id(), v.request());
            mongo.insert(new Document("reservation_id", v.id()).append("request_id", v.request()), "reservations");
        }
        LocalDateTime old = at("2026-01-01T00:00");
        switch (clash) {
            case LEDGER_4 -> {
                insert("INSERT INTO stock_ledger VALUES (4, 0, 0, 'Z', 0, 0, ?)", Timestamp.valueOf(old));
                mongo.insert(new Document("ledger_id", 4L).append("request_id", 0).append("warehouse_id", 0)
                        .append("sku", "Z").append("qty_change", 0L).append("value_change", money("0"))
                        .append("created_on", date(old)), "stock_ledger");
            }
            case RUN_1 -> {
                insert("INSERT INTO transfer_runs VALUES (1, ?, 0, 0, 0)", Timestamp.valueOf(old));
                mongo.insert(new Document("run_id", 1L).append("run_date", date(old)).append("moved", 0L)
                        .append("rejected", 0L).append("total_value", money("0")), "transfer_runs");
            }
            case ERROR_1, ERROR_2 -> {
                long id = clash == Clash.ERROR_1 ? 1 : 2;
                insert("INSERT INTO transfer_errors VALUES (?, 0, 'old', ?)", id, Timestamp.valueOf(old));
                mongo.insert(new Document("error_id", id).append("request_id", 0).append("message", "old")
                        .append("logged_on", date(old)), "transfer_errors");
            }
            default -> { }
        }
        oracle.commit();
    }

    private static void insert(String sql, Object... values) throws SQLException {
        try (PreparedStatement s = oracle.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                if (values[i] == null) {
                    s.setNull(i + 1, Types.NUMERIC);
                } else {
                    s.setObject(i + 1, values[i]);
                }
            }
            s.executeUpdate();
        }
    }

    // ---- running ---------------------------------------------------------

    private static void assertSame(Data data, Clash clash, LocalDateTime when, Integer max) throws Exception {
        seed(data, clash);
        Outcome expected = runOracle(when, max);
        assertEquals(expected, runJava(when, max), "oracle: " + oracleError + " java: " + javaError);
    }

    private static void assertSequences(Data data, Clash clash, LocalDateTime when) throws Exception {
        seed(data, clash);
        runOracle(when, 100);
        runJava(when, 100);
        List<String> used = new ArrayList<>();
        List<String> java = new ArrayList<>();
        for (String sequence : SEQUENCES) {
            used.add(sequence + "=" + (Long.parseLong(rows("SELECT " + sequence + ".NEXTVAL FROM dual").get(0)) - 1));
            java.add(sequence + "=" + mongo.getDb().getCollection("counters")
                    .find(Filters.eq("_id", sequence)).first().get("value"));
        }
        assertEquals(used, java);
    }

    private static Outcome runOracle(LocalDateTime when, Integer max) throws SQLException {
        boolean raised = false;
        oracleError = null;
        try (CallableStatement call = oracle.prepareCall("{call process_stock_transfers(?, ?)}")) {
            call.setTimestamp(1, when == null ? null : Timestamp.valueOf(when));
            if (max == null) {
                call.setNull(2, Types.NUMERIC);
            } else {
                call.setInt(2, max);
            }
            call.execute();
        } catch (SQLException e) {
            oracleError = e.getMessage().lines().findFirst().orElse("");
            System.out.println("ORACLE raised: " + oracleError);
            raised = true;
            oracle.rollback();
        }
        return oracleState(raised);
    }

    private static Outcome runJava(LocalDateTime when, Integer max) {
        boolean raised = false;
        javaError = null;
        try {
            new ProcessStockTransfers(mongo, new MongoTransactionManager(factory)).run(when, max);
        } catch (RuntimeException e) {
            javaError = e.getClass().getSimpleName();
            System.out.println("JAVA raised: " + javaError);
            raised = true;
        }
        return javaState(raised);
    }

    private static Outcome oracleState(boolean raised) throws SQLException {
        return new Outcome(raised,
                rows("SELECT warehouse_id, sku, on_hand, updated_on FROM stock ORDER BY warehouse_id, sku"),
                rows("SELECT request_id, qty, status, processed_on FROM transfer_requests ORDER BY request_id"),
                rows("SELECT reservation_id, request_id FROM reservations ORDER BY reservation_id"),
                rows("SELECT ledger_id, request_id, warehouse_id, sku, qty_change, value_change, created_on "
                        + "FROM stock_ledger ORDER BY ledger_id"),
                rows("SELECT run_id, run_date, moved, rejected, total_value FROM transfer_runs ORDER BY run_id"),
                rows("SELECT error_id, request_id, CASE WHEN request_id IS NULL THEN '(sqlerrm)' ELSE message END, "
                        + "logged_on FROM transfer_errors ORDER BY error_id"));
    }

    private static Outcome javaState(boolean raised) {
        List<String> errors = new ArrayList<>();
        for (Document d : mongo.getDb().getCollection("transfer_errors").find().sort(new Document("error_id", 1))) {
            if (d.get("request_id") == null) {
                d.put("message", "(sqlerrm)");
            }
            errors.add(row(d, "error_id", "request_id", "message", "logged_on"));
        }
        return new Outcome(raised,
                docs("stock", new Document("warehouse_id", 1).append("sku", 1),
                        "warehouse_id", "sku", "on_hand", "updated_on"),
                docs("transfer_requests", new Document("request_id", 1),
                        "request_id", "qty", "status", "processed_on"),
                docs("reservations", new Document("reservation_id", 1), "reservation_id", "request_id"),
                docs("stock_ledger", new Document("ledger_id", 1), "ledger_id", "request_id", "warehouse_id",
                        "sku", "qty_change", "value_change", "created_on"),
                docs("transfer_runs", new Document("run_id", 1),
                        "run_id", "run_date", "moved", "rejected", "total_value"),
                errors);
    }

    private static List<String> rows(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement s = oracle.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                    Object v = "DATE".equals(r.getMetaData().getColumnTypeName(i))
                            ? (r.getTimestamp(i) == null ? null : r.getTimestamp(i).toLocalDateTime())
                            : r.getObject(i);
                    row.add(v instanceof BigDecimal d ? plain(d) : String.valueOf(v));
                }
                rows.add(String.join("|", row));
            }
        }
        return rows;
    }

    private static List<String> docs(String collection, Document sort, String... fields) {
        List<String> rows = new ArrayList<>();
        for (Document d : mongo.getDb().getCollection(collection).find().sort(sort)) {
            rows.add(row(d, fields));
        }
        return rows;
    }

    private static String row(Document d, String... fields) {
        List<String> row = new ArrayList<>();
        for (String field : fields) {
            Object v = d.get(field);
            if (v instanceof Decimal128 n) {
                row.add(plain(n.bigDecimalValue()));
            } else if (v instanceof Date date) {
                row.add(LocalDateTime.ofInstant(date.toInstant(), ZoneOffset.UTC).toString());
            } else {
                row.add(String.valueOf(v));
            }
        }
        return String.join("|", row);
    }

    // ---- helpers ---------------------------------------------------------

    interface Action {
        void run() throws Exception;
    }

    private static Thread later(long millis, Action action) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(millis);
                action.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        return t;
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.execute(sql);
        }
    }

    private static long count(Connection connection, String table) throws SQLException {
        try (Statement s = connection.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            r.next();
            return r.getLong(1);
        }
    }

    private static void lockStock(ClientSession session, int warehouse, org.bson.conversions.Bson update) {
        mongo.getDb().getCollection("stock").updateOne(session,
                Filters.and(Filters.eq("warehouse_id", warehouse), Filters.eq("sku", "A")), update);
    }

    private static void unique(String collection, Document keys) {
        mongo.createCollection(collection);
        mongo.getDb().getCollection(collection).createIndex(keys, new IndexOptions().unique(true));
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static LocalDateTime at(String s) {
        return LocalDateTime.parse(s);
    }

    private static Date date(LocalDateTime t) {
        return Date.from(t.toInstant(ZoneOffset.UTC));
    }

    private static Decimal128 money(String v) {
        return v == null ? null : new Decimal128(new BigDecimal(v));
    }
}
