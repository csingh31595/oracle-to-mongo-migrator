import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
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
import org.springframework.data.mongodb.core.query.Query;

class CompareReleaseExpiredHoldsTest {

    private static final LocalDateTime AS_OF = LocalDateTime.parse("2026-03-10T12:00:00");
    private static final LocalDateTime PAST = LocalDateTime.parse("2026-03-01T00:00:00");
    private static final Path EXAMPLES = Path.of("../../../examples");

    private static Connection oracle;
    private static MongoClient client;
    private static MongoDatabaseFactory factory;
    private static MongoTemplate mongo;
    private static MongoTransactionManager tx;

    @BeforeAll
    static void connect() throws Exception {
        oracle = open();
        String schema = Files.readString(EXAMPLES.resolve("release_expired_holds_schema.sql"));
        for (String statement : schema.split(";")) {
            if (!statement.isBlank()) {
                sql(statement);
            }
        }
        try (Statement s = oracle.createStatement()) {
            s.setEscapeProcessing(false);
            s.execute(Files.readString(EXAMPLES.resolve("release_expired_holds.sql")).replaceAll("(?m)^/\\s*$", ""));
            try (ResultSet r = s.executeQuery("SELECT line, text FROM user_errors")) {
                if (r.next()) {
                    throw new IllegalStateException("line " + r.getInt(1) + ": " + r.getString(2));
                }
            }
        }
        oracle.setAutoCommit(false);
        client = MongoClients.create(System.getenv("MONGODB_URI"));
        factory = new SimpleMongoClientDatabaseFactory(client, "compare");
        mongo = new MongoTemplate(factory);
        tx = new MongoTransactionManager(factory, TransactionOptions.builder()
                .readConcern(ReadConcern.SNAPSHOT).writeConcern(WriteConcern.MAJORITY)
                .readPreference(ReadPreference.primary()).build());
    }

    @AfterAll
    static void disconnect() throws SQLException {
        oracle.close();
        client.close();
    }

    @BeforeEach
    void reset() throws SQLException {
        for (String table : new String[] {"holds", "stock", "refunds", "release_log"}) {
            sql("DELETE FROM " + table);
        }
        oracle.commit();
        for (String sequence : new String[] {"refund_seq", "release_log_seq"}) {
            sql("DROP SEQUENCE " + sequence);
            sql("CREATE SEQUENCE " + sequence);
        }
        mongo.getDb().drop();
        for (String name : new String[] {"holds", "stock", "refunds", "release_log", "counters"}) {
            mongo.createCollection(name);
        }
        mongo.getCollection("holds").createIndex(new Document("hold_id", 1), new IndexOptions().unique(true));
        mongo.getCollection("stock").createIndex(new Document("sku", 1), new IndexOptions().unique(true));
        mongo.insert(new Document("_id", "refund_seq").append("value", 0L), "counters");
        mongo.insert(new Document("_id", "release_log_seq").append("value", 0L), "counters");
    }

    // ---- scenarios -------------------------------------------------------

    @Test
    void noRows() throws Exception {
        same(AS_OF, "0.1");
    }

    @Test
    void severalRowsAndScarceStock() throws Exception {
        stock("A", 0, 4);
        stock("B", 0, 0);
        hold(3, "A", 2, "10.00", PAST);
        hold(4, "A", 2, "20.00", PAST);
        hold(5, "A", 2, "30.00", PAST);
        hold(1, "B", 1, "1", PAST.plusHours(1));
        hold(2, "NONE", 1, "1", PAST.plusHours(2));
        same(AS_OF, "0.1");
    }

    @Test
    void defaultFeeRate() throws Exception {
        stock("A", 0, 1);
        hold(1, "A", 1, "10.05", PAST);
        seedDone();
        assertEquals(oracleRun(AS_OF, null, true), javaRun(AS_OF, null, true));
    }

    @Test
    void nullAsOf() throws Exception {
        stock("A", 0, 1);
        hold(1, "A", 1, "1", PAST);
        same(null, "0.1");
    }

    @Test
    void nullFeeRate() throws Exception {
        stock("A", 0, 1);
        hold(1, "A", 1, "1", PAST);
        same(AS_OF, null);
    }

    @Test
    void nullDeposit() throws Exception {
        stock("A", 0, 1);
        hold(1, "A", 1, null, PAST);
        same(AS_OF, "0.1");
    }

    @Test
    void expiryAndStatusBoundaries() throws Exception {
        stock("A", 0, 10);
        hold(1, "A", 1, "1", AS_OF.minusSeconds(1));
        hold(2, "A", 1, "1", AS_OF);
        hold(3, "A", 1, "1", AS_OF.plusSeconds(1));
        hold(4, "A", 1, "1", PAST, "held");
        hold(5, "A", 1, "1", PAST, "EXPIRED");
        same(AS_OF, "0.1");
    }

    @Test
    void roundingZeroAndNegative() throws Exception {
        stock("A", 0, 10);
        hold(1, "A", 1, "0.05", PAST);
        hold(2, "A", 1, "0.01", PAST);
        hold(3, "A", 1, "0.00", PAST);
        hold(4, "A", 1, "-5.00", PAST);
        same(AS_OF, "0.5");
    }

    @Test
    void feeAboveOne() throws Exception {
        stock("A", 0, 1);
        hold(1, "A", 1, "10", PAST);
        same(AS_OF, "1.5");
    }

    @Test
    void longDecimalFeeAndLargestDeposit() throws Exception {
        stock("A", 0, 2);
        hold(1, "A", 1, "99999999.99", PAST);
        hold(2, "A", 1, "100.00", PAST);
        same(AS_OF, "0.333333333333333333");
    }

    @Test
    void refundOverflow() throws Exception {
        stock("A", 0, 10);
        hold(1, "A", 1, "1.00", PAST);
        hold(2, "A", 1, "99999999.99", PAST);
        same(AS_OF, "-1");
    }

    @Test
    void stockOverflow() throws Exception {
        stock("A", 0, 10);
        stock("B", 99999999, 10);
        hold(1, "A", 1, "1", PAST);
        hold(2, "B", 1, "1", PAST);
        same(AS_OF, "0.1");
    }

    @Test
    void detailCutAt200() throws Exception {
        for (int i = 10; i < 21; i++) {
            hold(i, "SKU-ABCDEFGHIJKLMN" + i, 1, "1", PAST);
        }
        same(AS_OF, "0.1");
    }

    /** Under 200 characters but over 200 bytes. */
    @Test
    void multibyteDetail() throws Exception {
        for (int i = 10; i < 21; i++) {
            hold(i, "ééééééééé" + i, 1, "1", PAST);
        }
        same(AS_OF, "0.1");
    }

    @Test
    void monthEnds() throws Exception {
        for (String when : new String[] {"2026-01-31T23:59:59", "2027-02-28T10:00:00",
                "2028-02-29T00:00:00", "2028-01-30T08:00:00", "2026-04-15T17:30:00"}) {
            reset();
            LocalDateTime asOf = LocalDateTime.parse(when);
            stock("A", 0, 1);
            hold(1, "A", 1, "1", asOf.minusDays(1));
            same(asOf, "0.1");
        }
    }

    @Test
    void runTwice() throws Exception {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "NONE", 1, "1", PAST);
        same(AS_OF, "0.1");
        assertEquals(oracleRun(AS_OF, "0.1", false), javaRun(AS_OF, "0.1", false));
    }

    @Test
    void lockedHold() throws Exception {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "A", 1, "1", PAST);
        seedDone();
        Outcome expected;
        try (Connection other = open()) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                s.execute("UPDATE holds SET customer_id = customer_id WHERE hold_id = 1");
            }
            expected = oracleRun(AS_OF, "0.1", false);
            other.rollback();
        }
        Outcome actual;
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("holds").updateOne(other, Filters.eq("hold_id", 1), Updates.set("note", "x"));
            actual = javaRun(AS_OF, "0.1", false);
            other.abortTransaction();
        }
        assertEquals(expected, actual);
    }

    @Test
    void briefStockLock() throws Exception {
        stockLock(200, 5);
    }

    @Test
    void longStockLock() throws Exception {
        stockLock(5000, 5);
    }

    @Test
    void lockedStockWithNewValue() throws Exception {
        stockLock(200, 0);
    }

    /** Hold 2 is changed by another session after the run has started. */
    @Test
    void holdChangedDuringTheRun() throws Exception {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "A", 1, "1", PAST.plusHours(1));
        seedDone();
        Outcome expected;
        try (Connection blocker = open(); Connection changer = open()) {
            blocker.setAutoCommit(false);
            try (Statement s = blocker.createStatement()) {
                s.execute("UPDATE stock SET available = available WHERE sku = 'A'");
            }
            // The job opens its cursor, then blocks on stock; the change to hold 2 then blocks on the job.
            Thread change = after(700, () -> {
                try (Statement s = changer.createStatement()) {
                    s.execute("UPDATE holds SET customer_id = 555 WHERE hold_id = 2"); // autocommit
                }
            });
            Thread release = after(1500, blocker::commit);
            expected = oracleRun(AS_OF, "0.1", false);
            change.join();
            release.join();
        }
        MongoTemplate hooked = new MongoTemplate(factory) {
            private boolean done;

            @Override
            public <T> T findAndModify(Query query, org.springframework.data.mongodb.core.query.UpdateDefinition update,
                    org.springframework.data.mongodb.core.FindAndModifyOptions options, Class<T> type, String collection) {
                if (!done) {
                    done = true;
                    client.getDatabase("compare").getCollection("holds")
                            .updateOne(Filters.eq("hold_id", 2), Updates.set("note", "x"));
                }
                return super.findAndModify(query, update, options, type, collection);
            }
        };
        new ReleaseExpiredHolds(hooked, tx, factory).run(AS_OF, new BigDecimal("0.1"));
        assertEquals(expected, outcome(false));
    }

    private void stockLock(long millis, int reserved) throws Exception {
        stock("A", 0, reserved);
        hold(1, "A", 1, "1", PAST);
        seedDone();
        Outcome expected;
        try (Connection other = open()) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                s.execute("UPDATE stock SET available = available + 100, reserved = 5 WHERE sku = 'A'");
            }
            Thread commit = after(millis, other::commit);
            expected = oracleRun(AS_OF, "0.1", false);
            commit.join();
        }
        Outcome actual;
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("stock").updateOne(other, Filters.eq("sku", "A"),
                    Updates.combine(Updates.inc("available", 100), Updates.set("reserved", 5)));
            Thread commit = after(millis, other::commitTransaction);
            try {
                actual = javaRun(AS_OF, "0.1", false);
            } finally {
                commit.join();
            }
        }
        assertEquals(expected, actual);
    }

    // ---- running and reading back ----------------------------------------

    record Outcome(boolean raised, List<String> holds, List<String> stock, List<String> refunds,
            List<String> log, long refundSeq, long logSeq) {}

    private void same(LocalDateTime asOf, String fee) throws Exception {
        seedDone();
        assertEquals(oracleRun(asOf, fee, false), javaRun(asOf, fee, false));
    }

    private static Outcome oracleRun(LocalDateTime asOf, String fee, boolean useDefault) throws SQLException {
        boolean raised = false;
        String call = useDefault ? "{call release_expired_holds(?)}" : "{call release_expired_holds(?, ?)}";
        try (CallableStatement c = oracle.prepareCall(call)) {
            if (asOf == null) {
                c.setNull(1, Types.TIMESTAMP);
            } else {
                c.setTimestamp(1, Timestamp.valueOf(asOf));
            }
            if (!useDefault) {
                c.setBigDecimal(2, fee == null ? null : new BigDecimal(fee));
            }
            c.execute();
        } catch (SQLException e) {
            System.out.println("Oracle raised: " + e.getMessage().lines().findFirst().orElse(""));
            raised = true;
            oracle.rollback();
        }
        return new Outcome(raised,
                rows("SELECT hold_id || '|' || status FROM holds ORDER BY hold_id"),
                rows("SELECT sku || '|' || available || '|' || reserved FROM stock ORDER BY sku"),
                rows("SELECT refund_id || '|' || hold_id || '|' || customer_id || '|' || "
                        + "TO_CHAR(amount, 'FM999999990.00') || '|' || TO_CHAR(created_on, 'YYYY-MM-DD\"T\"HH24:MI:SS') "
                        + "FROM refunds ORDER BY refund_id"),
                rows("SELECT log_id || '|' || TO_CHAR(run_on, 'YYYY-MM-DD\"T\"HH24:MI:SS') || '|' || released || '|' "
                        + "|| skipped || '|' || NVL(detail, '<null>') FROM release_log ORDER BY log_id"),
                lastValue("refund_seq"), lastValue("release_log_seq"));
    }

    /** Consumes a number, so put it back by recreating the sequence after the last value. */
    private static long lastValue(String sequence) throws SQLException {
        long next = Long.parseLong(rows("SELECT " + sequence + ".NEXTVAL FROM dual").get(0));
        sql("DROP SEQUENCE " + sequence);
        sql("CREATE SEQUENCE " + sequence + " START WITH " + next);
        return next - 1;
    }

    private static Outcome javaRun(LocalDateTime asOf, String fee, boolean useDefault) {
        boolean raised = false;
        ReleaseExpiredHolds job = new ReleaseExpiredHolds(mongo, tx, factory);
        try {
            if (useDefault) {
                job.run(asOf);
            } else {
                job.run(asOf, fee == null ? null : new BigDecimal(fee));
            }
        } catch (RuntimeException e) {
            System.out.println("Java raised: " + e.getClass().getSimpleName());
            raised = true;
        }
        return outcome(raised);
    }

    private static Outcome outcome(boolean raised) {
        return new Outcome(raised,
                docs("holds", "hold_id", d -> d.get("hold_id") + "|" + d.get("status")),
                docs("stock", "sku", d -> d.get("sku") + "|" + d.get("available") + "|" + d.get("reserved")),
                docs("refunds", "refund_id", d -> d.get("refund_id") + "|" + d.get("hold_id") + "|"
                        + d.get("customer_id") + "|"
                        + d.get("amount", Decimal128.class).bigDecimalValue().setScale(2).toPlainString()
                        + "|" + time(d.getDate("created_on"))),
                docs("release_log", "log_id", d -> d.get("log_id") + "|" + time(d.getDate("run_on")) + "|"
                        + d.get("released") + "|" + d.get("skipped") + "|"
                        + (d.getString("detail") == null ? "<null>" : d.getString("detail"))),
                counter("refund_seq"), counter("release_log_seq"));
    }

    private static List<String> docs(String collection, String order, java.util.function.Function<Document, String> f) {
        return mongo.getCollection(collection).find().sort(new Document(order, 1)).map(f::apply)
                .into(new ArrayList<>());
    }

    private static String time(Date date) {
        return date.toInstant().atZone(ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    private static long counter(String name) {
        return ((Number) mongo.getCollection("counters").find(Filters.eq("_id", name)).first().get("value")).longValue();
    }

    private static List<String> rows(String query) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement s = oracle.createStatement(); ResultSet r = s.executeQuery(query)) {
            while (r.next()) {
                rows.add(r.getString(1));
            }
        }
        return rows;
    }

    // ---- seeding ----------------------------------------------------------

    private static void seedDone() throws SQLException {
        oracle.commit();
    }

    private static void stock(String sku, int available, int reserved) throws SQLException {
        try (PreparedStatement p = oracle.prepareStatement("INSERT INTO stock VALUES (?, ?, ?)")) {
            p.setString(1, sku);
            p.setInt(2, available);
            p.setInt(3, reserved);
            p.executeUpdate();
        }
        mongo.insert(new Document("sku", sku).append("available", available).append("reserved", reserved), "stock");
    }

    private static void hold(int id, String sku, int qty, String deposit, LocalDateTime expires) throws SQLException {
        hold(id, sku, qty, deposit, expires, "HELD");
    }

    private static void hold(int id, String sku, int qty, String deposit, LocalDateTime expires, String status)
            throws SQLException {
        try (PreparedStatement p = oracle.prepareStatement("INSERT INTO holds VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            p.setInt(1, id);
            p.setString(2, sku);
            p.setInt(3, 100 + id);
            p.setInt(4, qty);
            p.setString(5, status);
            p.setTimestamp(6, Timestamp.valueOf(expires));
            p.setBigDecimal(7, deposit == null ? null : new BigDecimal(deposit));
            p.executeUpdate();
        }
        mongo.insert(new Document("hold_id", id).append("sku", sku).append("customer_id", 100 + id)
                .append("quantity", qty).append("status", status)
                .append("expires_at", Date.from(expires.toInstant(ZoneOffset.UTC)))
                .append("deposit", deposit == null ? null : new Decimal128(new BigDecimal(deposit))), "holds");
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"));
    }

    private static void sql(String statement) throws SQLException {
        try (Statement s = oracle.createStatement()) {
            s.execute(statement);
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    private static Thread after(long millis, Action action) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(millis);
                action.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.start();
        return thread;
    }
}
