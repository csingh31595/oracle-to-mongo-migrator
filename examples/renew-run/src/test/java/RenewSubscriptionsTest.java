import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

/** One test per expectation in expectations.md (E numbers). */
class RenewSubscriptionsTest {

    static MongoClient client;
    static MongoDatabaseFactory factory;
    static MongoTemplate mongo;
    static final LocalDateTime RUN = at("2026-03-15T00:00");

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
        mongo.getDb().drop();
        for (String name : new String[] {"plans", "subscriptions", "accounts", "invoices", "job_runs", "counters"}) {
            mongo.createCollection(name);
        }
        mongo.insert(new Document("_id", "job_run_seq").append("value", 0L), "counters");
        mongo.insert(new Document("_id", "invoice_seq").append("value", 0L), "counters");
        plan("M1", 1, "10.00");
    }

    // ---- run record and parameters ----

    @Test
    void e1_runRow() {
        run(at("2026-03-15T13:45"), "N");
        Document r = one("job_runs", "run_id", 1L);
        assertEquals(date("2026-03-15T00:00"), r.getDate("run_date"));
        assertEquals(0, r.getInteger("renewed"));
        assertEquals(0, r.getInteger("failed"));
    }

    @Test
    void e2_onlyUpperCaseYIsDry() {
        run(RUN, "y");
        run(RUN, "N");
        run(RUN, null);
        new RenewSubscriptions(mongo, factory).run(RUN);
        assertEquals(4, count("job_runs"));
    }

    @Test
    void e3_e4_dryRunWritesNothingButUsesSequences() {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00");
        run(RUN, "Y");
        assertEquals(0, count("job_runs"));
        assertEquals(0, count("invoices"));
        assertEquals(date("2026-03-20T00:00"), end(1));
        assertEquals(1L, counter("job_run_seq"));
        assertEquals(1L, counter("invoice_seq"));
    }

    @Test
    void e5_nullRunDate() {
        assertThrows(RuntimeException.class, () -> run(null, "N"));
        assertEquals(0, count("job_runs"));
        assertEquals(1L, counter("job_run_seq"));
    }

    // ---- selection ----

    @Test
    void e6_e7_statusAndAutoRenew() {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00", "ACTIVE", null, null, "M1");
        sub(2, 1, "2026-03-20T00:00", "ACTIVE", null, "Y", "M1");
        sub(3, 1, "2026-03-20T00:00", "ACTIVE", null, "X", "M1");
        sub(4, 1, "2026-03-20T00:00", "ACTIVE", null, "N", "M1");
        sub(5, 1, "2026-03-20T00:00", "PAUSED", null, "Y", "M1");
        run(RUN, "N");
        assertEquals(3, renewed());
        assertEquals(date("2026-03-20T00:00"), end(4));
        assertEquals(date("2026-03-20T00:00"), end(5));
    }

    @Test
    void e8_lastDayKeepsTimeOfDay() {
        account(1, "0");
        sub(1, 1, "2026-03-31T00:00");
        sub(2, 1, "2026-03-31T12:00");
        run(RUN, "N");
        assertEquals(1, renewed());
        assertEquals(date("2026-03-31T12:00"), end(2));
    }

    @Test
    void e9_unknownPlan() {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00", "ACTIVE", null, "Y", "NOPE");
        run(RUN, "N");
        assertEquals(0, renewed());
    }

    @Test
    void e10_referrerOfNegativeAccountIsExcluded() {
        account(1, "0");
        account(2, "-1.00", 1);
        sub(1, 1, "2026-03-20T00:00");
        sub(2, 2, "2026-03-20T00:00");
        run(RUN, "N");
        assertEquals(1, renewed());
        assertEquals(date("2026-03-20T00:00"), end(1));
    }

    @Test
    void e11_nullReferrerBlocksEveryone() {
        account(1, "0");
        account(2, "-1.00", null);
        sub(1, 1, "2026-03-20T00:00");
        run(RUN, "N");
        assertEquals(0, renewed());
    }

    @Test
    void e12_e20_orderDecidesCreditAndNumbers() {
        account(1, "15.00");
        account(2, "0");
        sub(1, 2, "2026-03-01T00:00");
        sub(2, 1, "2026-03-20T00:00");
        sub(3, 1, "2026-03-10T00:00");
        run(RUN, "N");
        assertEquals(2L, num(one("invoices", "invoice_id", 1L), "sub_id"));
        assertMoney("5.00", one("invoices", "invoice_id", 1L), "amount");
        assertEquals(1L, num(one("invoices", "invoice_id", 2L), "sub_id"));
        assertMoney("0", one("accounts", "account_id", 1), "credit");
    }

    // ---- price and dates ----

    @Test
    void e13_discounts() {
        account(1, "0");
        int id = 1;
        for (String type : new String[] {"LOYAL", "STAFF", null, "OTHER"}) {
            sub(id++, 1, "2026-03-20T00:00", "ACTIVE", type, "Y", "M1");
        }
        run(RUN, "N");
        List<String> expected = List.of("9.00", "5.00", "10.00", "10.00");
        for (int i = 0; i < 4; i++) {
            assertMoney(expected.get(i), one("invoices", "sub_id", i + 1), "amount");
        }
    }

    @Test
    void e14_roundingAndFreeMonths() {
        plan("HALF", 1, "0.25");
        plan("Y1", 12, "10.00");
        plan("Y2", 23, "10.00");
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00", "ACTIVE", "STAFF", "Y", "HALF");
        sub(2, 1, "2026-03-20T00:00", "ACTIVE", null, "Y", "Y1");
        sub(3, 1, "2026-03-20T00:00", "ACTIVE", null, "Y", "Y2");
        run(RUN, "N");
        assertMoney("0.13", one("invoices", "sub_id", 1), "amount");
        assertMoney("116.67", one("invoices", "sub_id", 2), "amount");
        assertMoney("226.67", one("invoices", "sub_id", 3), "amount");
    }

    @Test
    void e15_addMonths() {
        account(1, "0");
        sub(1, 1, "2026-02-28T08:30");
        sub(2, 1, "2026-01-30T00:00");
        sub(3, 1, "2026-03-15T00:00");
        run(RUN, "N");
        assertEquals(date("2026-03-31T08:30"), end(1));
        assertEquals(date("2026-02-28T00:00"), end(2));
        assertEquals(date("2026-04-15T00:00"), end(3));
    }

    // ---- credit and invoice ----

    @Test
    void e16_missingAccount() {
        sub(7, 99, "2026-03-20T00:00");
        run(RUN, "N");
        Document r = one("job_runs", "run_id", 1L);
        assertEquals(1, r.getInteger("failed"));
        assertEquals(0, r.getInteger("renewed"));
        assertEquals("7;", r.getString("note"));
        assertEquals(date("2026-03-20T00:00"), end(7));
        assertEquals(0, count("invoices"));
    }

    @Test
    void e17_e18_creditCases() {
        account(1, null);
        account(2, "-5.00", 99);
        account(3, "25.00");
        account(4, "4.00");
        for (int i = 1; i <= 4; i++) {
            sub(i, i, "2026-03-20T00:00");
        }
        run(RUN, "N");
        assertMoney("0", one("accounts", "account_id", 1), "credit");
        assertMoney("-5.00", one("accounts", "account_id", 2), "credit");
        assertMoney("15.00", one("accounts", "account_id", 3), "credit");
        assertMoney("0", one("accounts", "account_id", 4), "credit");
        assertMoney("6.00", one("invoices", "sub_id", 4), "amount");
        assertEquals(3, count("invoices"));
        assertEquals(4, renewed());
    }

    @Test
    void e19_invoiceDates() {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00");
        run(at("2026-03-15T09:00"), "N");
        Document i = one("invoices", "sub_id", 1);
        assertEquals(date("2026-03-29T09:00"), i.getDate("due_date"));
        assertEquals(true, i.getDate("created_at") != null);
    }

    /** E21, E22: another writer holds the account while the job runs. Open decision. */
    @Test
    void e22_concurrentWriterMakesJobWait() throws Exception {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00");
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("accounts").updateOne(other, Filters.eq("account_id", 1),
                    Updates.set("credit", new Decimal128(new BigDecimal("100.00"))));
            Thread commit = new Thread(() -> {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                other.commitTransaction();
            });
            commit.start();
            try {
                run(RUN, "N");
            } finally {
                commit.join();
            }
        }
        assertMoney("90.00", one("accounts", "account_id", 1), "credit");
    }

    /** The writer never finishes in time: the run gives up and commits nothing. */
    @Test
    void retriesAreLimited() {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00");
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("accounts").updateOne(other, Filters.eq("account_id", 1),
                    Updates.set("credit", new Decimal128(new BigDecimal("100.00"))));
            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> run(RUN, "N"));
            other.abortTransaction();
        }
        assertEquals(0, mongo.getDb().getCollection("job_runs").countDocuments());
        assertEquals(0, mongo.getDb().getCollection("invoices").countDocuments());
    }

    // ---- note, expiry, transaction ----

    @Test
    void e23_e25_noteNullAndCounters() {
        account(1, "0");
        sub(1, 1, "2026-03-20T00:00");
        run(RUN, "N");
        Document r = one("job_runs", "run_id", 1L);
        assertNull(r.get("note"));
        assertEquals(1, r.getInteger("renewed"));
    }

    @Test
    void e24_noteTruncated() {
        StringBuilder all = new StringBuilder();
        for (int i = 1000; i < 1100; i++) {
            sub(i, 99, "2026-03-20T00:00");
            all.append(i).append(';');
        }
        run(RUN, "N");
        Document r = one("job_runs", "run_id", 1L);
        assertEquals(100, r.getInteger("failed"));
        assertEquals(all.substring(0, 400), r.getString("note"));
    }

    @Test
    void e26_expiry() {
        sub(1, 1, "2026-03-15T08:00", "ACTIVE", null, "N", "M1");
        sub(2, 1, "2026-03-15T10:00", "ACTIVE", null, "N", "M1");
        sub(3, 1, "2026-01-01T00:00", "PAUSED", null, "N", "M1");
        sub(4, 99, "2026-01-01T00:00", "ACTIVE", null, null, "M1");
        run(at("2026-03-15T09:00"), "N");
        assertEquals("EXPIRED", status(1));
        assertEquals("ACTIVE", status(2));
        assertEquals("PAUSED", status(3));
        assertEquals("ACTIVE", status(4));
    }

    @Test
    void e27_otherErrorRollsEverythingBack() {
        mongo.getDb().getCollection("invoices").createIndex(new Document("invoice_id", 1),
                new IndexOptions().unique(true));
        mongo.insert(new Document("invoice_id", 2L), "invoices");
        account(1, "1.00");
        account(2, "1.00");
        sub(1, 1, "2026-03-20T00:00");
        sub(2, 2, "2026-03-20T00:00");
        assertThrows(RuntimeException.class, () -> run(RUN, "N"));
        assertEquals(1, count("invoices"));
        assertEquals(0, count("job_runs"));
        assertEquals(date("2026-03-20T00:00"), end(1));
        assertMoney("1.00", one("accounts", "account_id", 1), "credit");
        assertEquals(2L, counter("invoice_seq"));
    }

    // ---- helpers ----

    static LocalDateTime at(String s) {
        return LocalDateTime.parse(s);
    }

    static Date date(String s) {
        return Date.from(at(s).toInstant(ZoneOffset.UTC));
    }

    static void run(LocalDateTime when, String dry) {
        new RenewSubscriptions(mongo, factory).run(when, dry);
    }

    static Decimal128 money(String v) {
        return v == null ? null : new Decimal128(new BigDecimal(v));
    }

    static void plan(String code, int months, String price) {
        mongo.insert(new Document("plan_code", code).append("term_months", months)
                .append("monthly_price", money(price)), "plans");
    }

    static void account(int id, String credit) {
        account(id, credit, null);
    }

    static void account(int id, String credit, Integer referredBy) {
        mongo.insert(new Document("account_id", id).append("credit", money(credit))
                .append("referred_by", referredBy), "accounts");
    }

    static void sub(int id, int account, String end) {
        sub(id, account, end, "ACTIVE", null, "Y", "M1");
    }

    static void sub(int id, int account, String end, String status, String discount, String auto, String plan) {
        mongo.insert(new Document("sub_id", id).append("account_id", account).append("plan_code", plan)
                .append("status", status).append("end_date", date(end)).append("discount_type", discount)
                .append("auto_renew", auto), "subscriptions");
    }

    static Document one(String collection, String key, Object value) {
        List<Document> found = mongo.getDb().getCollection(collection)
                .find(Filters.eq(key, value)).into(new java.util.ArrayList<>());
        assertEquals(1, found.size(), collection + " " + key + "=" + value);
        return found.get(0);
    }

    static long num(Document d, String key) {
        return ((Number) d.get(key)).longValue();
    }

    static void assertMoney(String expected, Document d, String key) {
        assertEquals(0, new BigDecimal(expected).compareTo(d.get(key, Decimal128.class).bigDecimalValue()),
                key + " expected " + expected + " was " + d.get(key));
    }

    static long count(String collection) {
        return mongo.getDb().getCollection(collection).countDocuments();
    }

    static long counter(String name) {
        return num(one("counters", "_id", name), "value");
    }

    static Date end(int sub) {
        return one("subscriptions", "sub_id", sub).getDate("end_date");
    }

    static String status(int sub) {
        return one("subscriptions", "sub_id", sub).getString("status");
    }

    static int renewed() {
        return one("job_runs", "run_id", 1L).getInteger("renewed");
    }
}
