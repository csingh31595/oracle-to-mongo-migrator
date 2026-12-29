import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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

class ReleaseExpiredHoldsTest {

    private static final LocalDateTime AS_OF = LocalDateTime.parse("2026-03-10T12:00:00");
    private static final LocalDateTime PAST = LocalDateTime.parse("2026-03-01T00:00:00");

    private static MongoClient client;
    private static MongoDatabaseFactory factory;
    private static MongoTemplate mongo;
    private static MongoTransactionManager tx;

    @BeforeAll
    static void connect() {
        client = MongoClients.create(System.getenv("MONGODB_URI"));
        factory = new SimpleMongoClientDatabaseFactory(client, "verify");
        mongo = new MongoTemplate(factory);
        tx = new MongoTransactionManager(factory, TransactionOptions.builder()
                .readConcern(ReadConcern.SNAPSHOT).writeConcern(WriteConcern.MAJORITY)
                .readPreference(ReadPreference.primary()).build());
    }

    @AfterAll
    static void disconnect() {
        client.close();
    }

    @BeforeEach
    void reset() {
        mongo.getDb().drop();
        for (String name : new String[] {"holds", "stock", "refunds", "release_log", "counters"}) {
            mongo.createCollection(name);
        }
        mongo.getCollection("holds").createIndex(new Document("hold_id", 1), new IndexOptions().unique(true));
        mongo.getCollection("stock").createIndex(new Document("sku", 1), new IndexOptions().unique(true));
        mongo.insert(new Document("_id", "refund_seq").append("value", 0L), "counters");
        mongo.insert(new Document("_id", "release_log_seq").append("value", 0L), "counters");
    }

    @Test
    void r1_noMatchingRowsStillLogs() {
        run(AS_OF);
        assertLog(0, 0, null);
        assertEquals(1, counter("release_log_seq"));
    }

    @Test
    void r2_severalRowsAreReleasedAndRefunded() {
        stock("A", 1, 10);
        hold(1, "A", 2, "10.00", PAST);
        hold(2, "A", 3, "20.00", PAST);
        run(AS_OF);
        assertEquals("EXPIRED", status(1));
        assertEquals("EXPIRED", status(2));
        assertStock("A", 6, 5);
        assertEquals(List.of("9.00", "18.00"), refunds());
        assertLog(2, 0, null);
    }

    @Test
    void r2_orderDecidesWhoGetsScarceStockAndDetail() {
        stock("A", 0, 2);
        stock("B", 0, 0);
        hold(3, "A", 2, "1", PAST);                 // same time as 4, lower id wins
        hold(4, "A", 2, "1", PAST);
        hold(1, "B", 1, "1", PAST.plusHours(1));    // later expiry, so last in detail
        run(AS_OF);
        assertEquals("EXPIRED", status(3));
        assertEquals("HELD", status(4));
        assertLog(1, 2, "A,B,");
    }

    @Test
    void r3_nullAsOfFailsAfterUsingTheSequence() {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        assertThrows(RuntimeException.class, () -> job().run(null));
        assertEquals("HELD", status(1));
        assertEquals(0, count("release_log"));
        assertEquals(1, counter("release_log_seq"));
    }

    @Test
    void r3_nullFeeRateReleasesWithoutRefund() {
        stock("A", 0, 5);
        hold(1, "A", 1, "10", PAST);
        job().run(AS_OF, null);
        assertEquals("EXPIRED", status(1));
        assertEquals(0, count("refunds"));
        assertLog(1, 0, null);
    }

    @Test
    void r4_nullDepositReleasesWithoutRefund() {
        stock("A", 0, 5);
        hold(1, "A", 1, null, PAST);
        run(AS_OF);
        assertEquals("EXPIRED", status(1));
        assertEquals(0, count("refunds"));
        assertEquals(0, counter("refund_seq"));
    }

    @Test
    void r5_expiryAndStatusBoundaries() {
        stock("A", 0, 10);
        hold(1, "A", 1, "1", AS_OF.minusSeconds(1));
        hold(2, "A", 1, "1", AS_OF);
        hold(3, "A", 1, "1", AS_OF.plusSeconds(1));
        hold(4, "A", 1, "1", PAST, "held");
        hold(5, "A", 1, "1", PAST, "EXPIRED");
        run(AS_OF);
        assertEquals(List.of("EXPIRED", "HELD", "HELD", "held", "EXPIRED"),
                List.of(status(1), status(2), status(3), status(4), status(5)));
        assertLog(1, 0, null);
    }

    @Test
    void r5_r6_r9_reservedBoundaryAndMissingStock() {
        stock("EQ", 0, 2);
        stock("MORE", 0, 3);
        stock("LESS", 0, 1);
        hold(1, "EQ", 2, "1", PAST);
        hold(2, "MORE", 2, "1", PAST);
        hold(3, "LESS", 2, "1", PAST);
        hold(4, "NONE", 2, "1", PAST);
        run(AS_OF);
        assertStock("EQ", 2, 0);
        assertStock("MORE", 2, 1);
        assertStock("LESS", 0, 1);
        assertEquals("HELD", status(3));
        assertEquals("HELD", status(4));
        assertEquals(2, count("refunds"));
        assertEquals(2, counter("refund_seq"));
        assertLog(2, 2, "LESS,NONE,");
    }

    @Test
    void r6_detailIsCutAt200() {
        for (int i = 10; i < 21; i++) {
            hold(i, "SKU-ABCDEFGHIJKLMN" + i, 1, "1", PAST);
        }
        run(AS_OF);
        assertEquals(200, log().getString("detail").length());
        assertEquals(11, log().getInteger("skipped"));
    }

    @Test
    void r7_monthEndAndTimeOfDay() {
        String[][] cases = {
            {"2026-01-31T23:59:59", "2026-02-28"}, {"2027-02-28T10:00:00", "2027-03-31"},
            {"2028-02-29T00:00:00", "2028-03-31"}, {"2028-01-30T08:00:00", "2028-02-29"},
            {"2026-04-15T17:30:00", "2026-05-15"}};
        for (String[] c : cases) {
            reset();
            stock("A", 0, 1);
            LocalDateTime asOf = LocalDateTime.parse(c[0]);
            hold(1, "A", 1, "1", asOf.minusDays(1));
            run(asOf);
            assertEquals(date(LocalDateTime.parse(c[1] + "T00:00:00")),
                    one("refunds").getDate("created_on"), c[0]);
            assertEquals(date(asOf), log().getDate("run_on"));
        }
    }

    @Test
    void r8_roundingZeroAndNegative() {
        stock("A", 0, 10);
        hold(1, "A", 1, "0.05", PAST);    // 0.025 -> 0.03
        hold(2, "A", 1, "0.01", PAST);    // 0.005 -> 0.01
        hold(3, "A", 1, "0.00", PAST);
        hold(4, "A", 1, "-5.00", PAST);
        job().run(AS_OF, new BigDecimal("0.5"));
        assertEquals(List.of("0.03", "0.01"), refunds());
        assertEquals(2, counter("refund_seq"));
    }

    @Test
    void r8_refundBelowHalfACentIsNotInserted() {
        stock("A", 0, 10);
        hold(1, "A", 1, "0.01", PAST);
        job().run(AS_OF, new BigDecimal("0.6"));
        assertEquals(0, count("refunds"));
    }

    @Test
    void r8_largestDeposit() {
        stock("A", 0, 1);
        hold(1, "A", 1, "99999999.99", PAST);
        job().run(AS_OF, BigDecimal.ZERO);
        assertEquals(List.of("99999999.99"), refunds());
    }

    @Test
    void r9_r10_r11_refundOverflowRollsEverythingBack() {
        stock("A", 0, 10);
        hold(1, "A", 1, "1.00", PAST);
        hold(2, "A", 1, "99999999.99", PAST);
        assertThrows(ArithmeticException.class, () -> job().run(AS_OF, new BigDecimal("-1")));
        assertNothingChanged();
        assertEquals(1, counter("refund_seq"));
        assertEquals(0, counter("release_log_seq"));
    }

    @Test
    void r8_r9_stockOverflowRollsEverythingBack() {
        stock("A", 0, 10);
        stock("B", 99999999, 10);
        hold(1, "A", 1, "1", PAST);
        hold(2, "B", 1, "1", PAST);
        assertThrows(ArithmeticException.class, () -> job().run(AS_OF));
        assertNothingChanged();
    }

    @Test
    void r10_savepointKeepsEarlierAndLaterHolds() {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "NONE", 1, "1", PAST.plusHours(1));
        hold(3, "A", 1, "1", PAST.plusHours(2));
        run(AS_OF);
        assertEquals(List.of("EXPIRED", "HELD", "EXPIRED"), List.of(status(1), status(2), status(3)));
        assertStock("A", 2, 3);
        assertLog(2, 1, "NONE,");
    }

    @Test
    void r12_lockedHoldIsLeftOutAndNotCounted() {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "A", 1, "1", PAST);
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("holds").updateOne(other,
                    Filters.eq("hold_id", 1), Updates.set("note", "x"));
            run(AS_OF);
            other.abortTransaction();
        }
        assertEquals("HELD", status(1));
        assertEquals("EXPIRED", status(2));
        assertLog(1, 0, null);
    }

    @Test
    void r12_briefStockLockIsWaitedFor() throws Exception {
        stockLockedFor(200, 0, 5);
        assertEquals("EXPIRED", status(1));
        assertStock("A", 101, 4);
    }

    @Test
    void r12_longStockLockIsWaitedFor() throws Exception {
        stockLockedFor(5000, 0, 5);
        assertEquals("EXPIRED", status(1));
    }

    /** reserved is too low until the other session commits; SELECT FOR UPDATE would see the new value. */
    @Test
    void r12_lockedStockIsReadAfterTheOtherSessionCommits() throws Exception {
        stockLockedFor(200, 0, 0);
        assertEquals("EXPIRED", status(1));
    }

    /** The other session adds 100 to available, sets reserved to 5 and commits after the delay. */
    private void stockLockedFor(long millis, int available, int reserved) throws Exception {
        stock("A", available, reserved);
        hold(1, "A", 1, "1", PAST);
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("stock").updateOne(other, Filters.eq("sku", "A"),
                    Updates.combine(Updates.inc("available", 100), Updates.set("reserved", 5)));
            Thread commit = new Thread(() -> {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                other.commitTransaction();
            });
            commit.start();
            try {
                run(AS_OF);
            } finally {
                commit.join();
            }
        }
    }

    /** Observed on Oracle: a hold changed before the job reaches it is left out. */
    @Test
    void r12_holdChangedDuringTheRunIsLeftOut() {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "A", 1, "1", PAST.plusHours(1));
        MongoTemplate hooked = new MongoTemplate(factory) {
            private boolean done;

            @Override
            public <T> T findAndModify(Query query, org.springframework.data.mongodb.core.query.UpdateDefinition update,
                    org.springframework.data.mongodb.core.FindAndModifyOptions options, Class<T> type, String collection) {
                if (!done) {
                    done = true;
                    client.getDatabase("verify").getCollection("holds")
                            .updateOne(Filters.eq("hold_id", 2), Updates.set("note", "x"));
                }
                return super.findAndModify(query, update, options, type, collection);
            }
        };
        new ReleaseExpiredHolds(hooked, tx, factory).run(AS_OF);
        assertEquals("EXPIRED", status(1));
        assertEquals("HELD", status(2));
        assertLog(1, 0, null);
    }

    @Test
    void r10_callerTransactionIsRejected() {
        var outer = new org.springframework.transaction.support.TransactionTemplate(tx);
        assertThrows(IllegalStateException.class, () -> outer.executeWithoutResult(s -> run(AS_OF)));
        assertEquals(0, count("release_log"));
    }

    @Test
    void r13_secondRunDoesNotRepeat() {
        stock("A", 0, 5);
        hold(1, "A", 1, "1", PAST);
        hold(2, "NONE", 1, "1", PAST);
        run(AS_OF);
        run(AS_OF);
        assertStock("A", 1, 4);
        assertEquals(1, count("refunds"));
        assertEquals(2, count("release_log"));
        assertEquals(2, counter("release_log_seq"));
        assertEquals(1, counter("refund_seq"));
    }

    private static ReleaseExpiredHolds job() {
        return new ReleaseExpiredHolds(mongo, tx, factory);
    }

    private static void run(LocalDateTime asOf) {
        job().run(asOf);
    }

    private static Date date(LocalDateTime t) {
        return Date.from(t.toInstant(ZoneOffset.UTC));
    }

    private static Decimal128 money(String s) {
        return s == null ? null : new Decimal128(new BigDecimal(s));
    }

    private static void stock(String sku, int available, int reserved) {
        mongo.insert(new Document("sku", sku).append("available", available).append("reserved", reserved), "stock");
    }

    private static void hold(int id, String sku, int qty, String deposit, LocalDateTime expires) {
        hold(id, sku, qty, deposit, expires, "HELD");
    }

    private static void hold(int id, String sku, int qty, String deposit, LocalDateTime expires, String status) {
        mongo.insert(new Document("hold_id", id).append("sku", sku).append("customer_id", 100 + id)
                .append("quantity", qty).append("status", status).append("expires_at", date(expires))
                .append("deposit", money(deposit)), "holds");
    }

    private static String status(int id) {
        return mongo.getCollection("holds").find(Filters.eq("hold_id", id)).first().getString("status");
    }

    private static void assertStock(String sku, int available, int reserved) {
        Document s = mongo.getCollection("stock").find(Filters.eq("sku", sku)).first();
        assertEquals(List.of(available, reserved), List.of(s.getInteger("available"), s.getInteger("reserved")));
    }

    private static void assertNothingChanged() {
        for (Document h : mongo.findAll(Document.class, "holds")) {
            assertEquals("HELD", h.getString("status"));
        }
        for (Document s : mongo.findAll(Document.class, "stock")) {
            assertEquals(10, s.getInteger("reserved"));
        }
        assertEquals(0, count("refunds"));
        assertEquals(0, count("release_log"));
    }

    private static List<String> refunds() {
        return mongo.getCollection("refunds").find().sort(new Document("hold_id", 1))
                .map(d -> d.get("amount", Decimal128.class).bigDecimalValue().toPlainString())
                .into(new java.util.ArrayList<>());
    }

    private static long count(String collection) {
        return mongo.getCollection(collection).countDocuments();
    }

    private static long counter(String name) {
        return ((Number) mongo.getCollection("counters").find(Filters.eq("_id", name)).first().get("value")).longValue();
    }

    private static Document one(String collection) {
        return mongo.getCollection(collection).find().first();
    }

    private static Document log() {
        return one("release_log");
    }

    private static void assertLog(int released, int skipped, String detail) {
        Document l = log();
        assertEquals(released, l.getInteger("released"));
        assertEquals(skipped, l.getInteger("skipped"));
        assertEquals(detail, l.getString("detail"));
    }
}
