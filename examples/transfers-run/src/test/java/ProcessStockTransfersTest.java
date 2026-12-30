import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Updates;
import java.math.BigDecimal;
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
import org.springframework.transaction.support.TransactionTemplate;

/** Expectations from expectations.md on a real MongoDB replica set. */
class ProcessStockTransfersTest {

    static final LocalDateTime RUN = at("2026-03-15T10:30");
    static final String[] DATA = {"stock", "transfer_requests", "reservations", "stock_ledger", "transfer_runs"};

    static MongoClient client;
    static MongoDatabaseFactory factory;
    static MongoTemplate mongo;

    @BeforeAll
    static void connect() {
        client = MongoClients.create(System.getenv("MONGODB_URI"));
        factory = new SimpleMongoClientDatabaseFactory(client, "verify");
        mongo = new MongoTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        client.close();
    }

    @BeforeEach
    void reset() {
        failCommitOff();
        mongo.getDb().drop();
        unique("stock", new Document("warehouse_id", 1).append("sku", 1));
        unique("transfer_requests", new Document("request_id", 1));
        unique("reservations", new Document("reservation_id", 1));
        unique("stock_ledger", new Document("ledger_id", 1));
        unique("transfer_runs", new Document("run_id", 1));
        unique("transfer_errors", new Document("error_id", 1));
        mongo.createCollection("counters");
        for (String name : new String[] {"ledger_seq", "run_seq", "error_seq"}) {
            mongo.insert(new Document("_id", name).append("value", 0L), "counters");
        }
    }

    // ---- normal paths ----

    @Test
    void r1_noRows() {
        run(RUN, 100);
        assertEquals(List.of("1|2026-03-15T10:30|0|0|0"), runs());
        assertEquals(List.of(), errors());
    }

    @Test
    void r2_mixedRun() {
        stock(1, "A", 10);
        request(1, 1, 2, "A", 4, "2.50");
        request(2, 1, 2, "A", 500, "1.00");
        request(3, 1, 3, "A", 6, "1.00");
        reservation(1, 1);
        reservation(2, 2);
        run(RUN, 100);
        assertEquals(List.of("1|A|0", "2|A|4", "3|A|6"), stocks());
        assertEquals(List.of("1|DONE", "2|REJECTED", "3|DONE"), statuses());
        assertEquals(List.of("1|1|1|-4|-10", "2|1|2|4|10", "3|3|1|-6|-6", "4|3|3|6|6"), ledger());
        assertEquals(1, count("reservations"));
        assertEquals(List.of("1|2026-03-15T10:30|2|1|16"), runs());
        assertEquals(List.of("1|2|rejected: qty 500|2026-03-15T10:30"), errors());
    }

    @Test
    void r3_nullRunDate() {
        stock(1, "A", 10);
        request(1, 1, 2, "A", 4, "1.00");
        List<String> before = snapshot();
        assertThrows(RuntimeException.class, () -> run(null, 100));
        assertEquals(before, snapshot());
        assertEquals(List.of(), errors());
    }

    @Test
    void r3_nullAndDefaultMaxQty() {
        stock(1, "A", 1000);
        request(1, 1, 2, "A", 101, "1.00");
        new ProcessStockTransfers(mongo, manager()).run(RUN);
        assertEquals(List.of("1|REJECTED"), statuses());
        request(2, 1, 2, "A", 500, "1.00");
        run(RUN, null);
        assertEquals(List.of("1|REJECTED", "2|DONE"), statuses());
    }

    @Test
    void r4_nullQtyAndNullCostOnRejected() {
        stock(1, "A", 10);
        request(1, 1, 2, "A", null, "1.00");
        request(2, 1, 2, "A", 99, null);
        run(RUN, 100);
        assertEquals(List.of("1|REJECTED", "2|REJECTED"), statuses());
        assertEquals(List.of("1|A|10"), stocks());
        assertEquals(List.of("1|1|rejected: qty |2026-03-15T10:30", "2|2|rejected: qty 99|2026-03-15T10:30"), errors());
    }

    @Test
    void r5_boundaries() {
        stock(1, "A", 100);
        stock(1, "B", 4);
        request(1, 1, 2, "A", 0, "1.00");
        request(2, 1, 2, "A", 1, "1.00");
        request(3, 1, 2, "A", 10, "1.00");
        request(4, 1, 2, "A", 11, "1.00");
        request(5, 1, 2, "B", 5, "1.00");
        request(6, 1, 2, "B", 4, "1.00");
        request(7, 9, 2, "B", 1, "1.00");
        request(8, 1, 2, "A", 1, "1.00", at("2026-03-15T23:59:59"), "PENDING");
        request(9, 1, 2, "A", 1, "1.00", at("2026-03-16T00:00"), "PENDING");
        request(10, 1, 2, "A", 1, "1.00", at("2026-03-01T00:00"), "DONE");
        run(RUN, 10);
        assertEquals(List.of("1|REJECTED", "2|DONE", "3|DONE", "4|REJECTED", "5|REJECTED", "6|DONE",
                "7|REJECTED", "8|DONE", "9|PENDING", "10|DONE"), statuses());
        assertEquals(List.of("1|A|88", "1|B|0", "2|A|12", "2|B|4"), stocks());
    }

    @Test
    void r6_sameWarehouse() {
        request(1, 1, 1, "A", 5, "1.00");
        run(RUN, 100);
        assertEquals(List.of("1|DONE"), statuses());
        assertEquals(List.of("1|A|0"), stocks());
        assertEquals(2, count("stock_ledger"));
    }

    @Test
    void r7_leapDayAndTimeOfDay() {
        stock(1, "A", 10);
        request(1, 1, 2, "A", 1, "1.00", at("2028-02-29T23:00"), "PENDING");
        request(2, 1, 2, "A", 1, "1.00", at("2028-03-01T00:00"), "PENDING");
        run(at("2028-02-29T08:15:30"), 100);
        assertEquals(List.of("1|DONE", "2|PENDING"), statuses());
        assertEquals(date(at("2028-02-29T08:15:30")), one("stock", "warehouse_id", 2).getDate("updated_on"));
        assertEquals(date(at("2028-02-29T08:15:30")), one("stock_ledger", "ledger_id", 1L).getDate("created_on"));
    }

    @Test
    void r8_negativeCostAndLargestValue() {
        stock(1, "A", 9_999_999_999L);
        request(1, 1, 2, "A", 100, "99999999.99");
        request(2, 1, 2, "A", 1, "-3.33");
        run(RUN, 100);
        assertEquals(List.of("1|2026-03-15T10:30|2|0|9999999995.67"), runs());
    }

    @Test
    void r13_secondRunMovesNothing() {
        stock(1, "A", 10);
        request(1, 1, 2, "A", 4, "1.00");
        request(2, 1, 2, "A", 50, "1.00");
        run(RUN, 100);
        run(RUN, 100);
        assertEquals(List.of("1|A|6", "2|A|4"), stocks());
        assertEquals(2, count("stock_ledger"));
        assertEquals(1, count("transfer_errors"));
        assertEquals(2, count("transfer_runs"));
    }

    // ---- failures: nothing half written ----

    @Test
    void r10_negativeQtyBreakingStockCheck() {
        twoGoodRequests();
        request(9, 1, 4, "A", -1, "1.00");
        assertRolledBack(List.of("3"), "1|2|rejected: qty 500|2026-03-15T10:30");
    }

    @Test
    void r10_nullCostAfterEarlierMoves() {
        twoGoodRequests();
        request(9, 1, 2, "A", 1, null);
        assertRolledBack(List.of("3"), "1|2|rejected: qty 500|2026-03-15T10:30");
    }

    @Test
    void r10_valueOverflow() {
        twoGoodRequests();
        request(9, 1, 2, "A", 101, "99999999.99");
        assertRolledBack(List.of("3"), "1|2|rejected: qty 500|2026-03-15T10:30");
    }

    @Test
    void r10_ledgerKeyClashOnSecondLegOfSecondMove() {
        twoGoodRequests();
        mongo.insert(new Document("ledger_id", 4L).append("request_id", 0), "stock_ledger");
        assertRolledBack(List.of("3"), "1|2|rejected: qty 500|2026-03-15T10:30");
    }

    @Test
    void r10_runRowClashAtTheEnd() {
        twoGoodRequests();
        mongo.insert(new Document("run_id", 1L), "transfer_runs");
        assertRolledBack(List.of("3"), "1|2|rejected: qty 500|2026-03-15T10:30");
    }

    @Test
    void r10_errorMidRun() {
        twoGoodRequests();
        List<String> before = snapshot();
        MongoTemplate dying = new MongoTemplate(factory) {
            int ledgerRows;

            @Override
            public <T> T insert(T object, String collection) {
                if (collection.equals("stock_ledger") && ++ledgerRows == 3) {
                    throw new AssertionError("process dies");
                }
                return super.insert(object, collection);
            }
        };
        assertThrows(AssertionError.class,
                () -> new ProcessStockTransfers(dying, manager()).run(RUN, 100));
        assertEquals(before, snapshot());
    }

    @Test
    void r10_commitFails() {
        twoGoodRequests();
        List<String> before = snapshot();
        failCommit(1, new Document("errorCode", 2));
        assertThrows(RuntimeException.class, () -> run(RUN, 100));
        assertEquals(before, snapshot());
        assertEquals(2, count("transfer_errors"));
    }

    @Test
    void r10_transientCommitIsRetriedWithoutDuplicates() {
        twoGoodRequests();
        failCommit(2, new Document("errorCode", 251).append("errorLabels", List.of("TransientTransactionError")));
        run(RUN, 100);
        assertEquals(List.of("1|A|3", "2|A|4", "3|A|3"), stocks());
        assertEquals(4, count("stock_ledger"));
        assertEquals(1, count("transfer_runs"));
        assertEquals(List.of("1|2|rejected: qty 500|2026-03-15T10:30"), errors());
    }

    @Test
    void r10_callerTransactionRefused() {
        stock(1, "A", 10);
        assertThrows(IllegalStateException.class, () ->
                new TransactionTemplate(manager()).executeWithoutResult(s -> run(RUN, 100)));
        assertEquals(0, count("transfer_runs"));
    }

    @Test
    void r11_logFailureRollsBackTheBatch() {
        twoGoodRequests();
        mongo.insert(new Document("error_id", 1L), "transfer_errors");
        List<String> before = snapshot();
        assertThrows(RuntimeException.class, () -> run(RUN, 100));
        assertEquals(before, snapshot());
        assertEquals(2, count("transfer_errors"));
    }

    // ---- another session ----

    @Test
    void r12_rejectionRowVisibleWhileRunWaits() throws Exception {
        twoGoodRequests();
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("stock").updateOne(other,
                    Filters.and(Filters.eq("warehouse_id", 3), Filters.eq("sku", "A")), Updates.set("x", 1));
            // request 3 goes to warehouse 3, after the rejection of request 2
            List<Object> seen = new ArrayList<>();
            Thread peek = later(() -> {
                seen.add(count("transfer_errors"));
                seen.add(count("stock_ledger"));
                other.commitTransaction();
            });
            run(RUN, 100);
            peek.join();
            assertEquals(List.of(1L, 0L), seen);
        }
        assertEquals(1, count("transfer_errors"));
    }

    @Test
    void r12_lockHeldTooLongFailsWithNothingWritten() {
        twoGoodRequests();
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("stock").updateOne(other,
                    Filters.and(Filters.eq("warehouse_id", 3), Filters.eq("sku", "A")), Updates.set("x", 1));
            List<String> before = snapshot();
            assertThrows(RuntimeException.class, () -> run(RUN, 100));
            assertEquals(before, snapshot());
            other.abortTransaction();
        }
        assertEquals(2, count("transfer_errors"));
        assertDoesNotThrow(() -> run(RUN, 100));
    }

    // ---- helpers ----

    private void twoGoodRequests() {
        stock(1, "A", 10);
        stock(3, "A", 0);
        request(1, 1, 2, "A", 4, "1.00");
        request(2, 1, 2, "A", 500, "1.00");
        request(3, 1, 3, "A", 3, "1.00");
        reservation(1, 1);
    }

    /** The run raises, no data changes, the rejection rows stay and one row with no request is added. */
    private void assertRolledBack(List<String> expectedErrorCount, String firstError) {
        List<String> before = snapshot();
        assertThrows(RuntimeException.class, () -> run(RUN, 100));
        assertEquals(before, snapshot());
        List<String> errors = errors();
        assertEquals(2, errors.size(), errors.toString());
        assertEquals(firstError, errors.get(0));
        assertEquals(true, errors.get(1).startsWith("2|null|"), errors.toString());
    }

    private static List<String> snapshot() {
        List<String> all = new ArrayList<>();
        for (String name : DATA) {
            for (Document d : mongo.getDb().getCollection(name).find().sort(new Document("_id", 1))) {
                d.remove("x");
                all.add(name + d.toJson());
            }
        }
        return all;
    }

    private static void failCommit(int times, Document data) {
        client.getDatabase("admin").runCommand(new Document("configureFailPoint", "failCommand")
                .append("mode", new Document("times", times))
                .append("data", data.append("failCommands", List.of("commitTransaction"))));
    }

    private static void failCommitOff() {
        client.getDatabase("admin")
                .runCommand(new Document("configureFailPoint", "failCommand").append("mode", "off"));
    }

    private static Thread later(Runnable action) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            action.run();
        });
        t.start();
        return t;
    }

    private static MongoTransactionManager manager() {
        return new MongoTransactionManager(factory);
    }

    private static void run(LocalDateTime when, Integer max) {
        new ProcessStockTransfers(mongo, manager()).run(when, max);
    }

    private static void unique(String collection, Document keys) {
        mongo.createCollection(collection);
        mongo.getDb().getCollection(collection).createIndex(keys, new IndexOptions().unique(true));
    }

    private static void stock(int warehouse, String sku, long onHand) {
        mongo.insert(new Document("warehouse_id", warehouse).append("sku", sku).append("on_hand", onHand), "stock");
    }

    private static void request(int id, int from, int to, String sku, Integer qty, String cost) {
        request(id, from, to, sku, qty, cost, at("2026-03-01T00:00").plusMinutes(id), "PENDING");
    }

    private static void request(int id, int from, int to, String sku, Integer qty, String cost,
            LocalDateTime on, String status) {
        mongo.insert(new Document("request_id", id).append("from_warehouse", from).append("to_warehouse", to)
                .append("sku", sku).append("qty", qty)
                .append("unit_cost", cost == null ? null : new Decimal128(new BigDecimal(cost)))
                .append("requested_on", date(on)).append("status", status), "transfer_requests");
    }

    private static void reservation(int id, int request) {
        mongo.insert(new Document("reservation_id", id).append("request_id", request), "reservations");
    }

    private static Document one(String collection, String field, Object value) {
        return mongo.getDb().getCollection(collection).find(Filters.eq(field, value)).first();
    }

    private static long count(String collection) {
        return mongo.getDb().getCollection(collection).countDocuments();
    }

    private static List<String> stocks() {
        return rows("stock", new Document("warehouse_id", 1).append("sku", 1), "warehouse_id", "sku", "on_hand");
    }

    private static List<String> statuses() {
        return rows("transfer_requests", new Document("request_id", 1), "request_id", "status");
    }

    private static List<String> ledger() {
        return rows("stock_ledger", new Document("ledger_id", 1),
                "ledger_id", "request_id", "warehouse_id", "qty_change", "value_change");
    }

    private static List<String> runs() {
        return rows("transfer_runs", new Document("run_id", 1),
                "run_id", "run_date", "moved", "rejected", "total_value");
    }

    private static List<String> errors() {
        return rows("transfer_errors", new Document("error_id", 1),
                "error_id", "request_id", "message", "logged_on");
    }

    private static List<String> rows(String collection, Document sort, String... fields) {
        List<String> rows = new ArrayList<>();
        for (Document d : mongo.getDb().getCollection(collection).find().sort(sort)) {
            List<String> row = new ArrayList<>();
            for (String field : fields) {
                Object v = d.get(field);
                if (v instanceof Decimal128 n) {
                    row.add(n.bigDecimalValue().stripTrailingZeros().toPlainString());
                } else if (v instanceof Date date) {
                    row.add(LocalDateTime.ofInstant(date.toInstant(), ZoneOffset.UTC).toString());
                } else {
                    row.add(String.valueOf(v));
                }
            }
            rows.add(String.join("|", row));
        }
        return rows;
    }

    private static LocalDateTime at(String s) {
        return LocalDateTime.parse(s);
    }

    private static Date date(LocalDateTime t) {
        return Date.from(t.toInstant(ZoneOffset.UTC));
    }
}
