import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

/** The original PL/SQL on Oracle and the Java on MongoDB, same rows, results compared. */
class CompareRenewTest {

    record Plan(String code, int months, String price) {}
    record Account(int id, String credit, Integer referredBy) {}
    record Sub(int id, int account, String plan, String status, LocalDateTime end, String discount, String auto) {}
    record Data(List<Plan> plans, List<Account> accounts, List<Sub> subs) {}

    /** Everything a run leaves behind except invoices.created_at. */
    record Outcome(boolean raised, List<String> subs, List<String> accounts, List<String> invoices,
                   List<String> runs, long runSeqUsed, long invoiceSeqUsed) {}

    private static final LocalDateTime RUN = at("2026-03-15T00:00");

    private static Connection oracle;
    private static MongoClient client;
    private static MongoDatabaseFactory factory;
    private static MongoTemplate mongo;

    @BeforeAll
    static void connect() throws Exception {
        oracle = DriverManager.getConnection(System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"));
        Path examples = Path.of("../../../examples");
        for (String sql : Files.readString(examples.resolve("renew_subscriptions_schema.sql")).split(";")) {
            if (!sql.isBlank()) {
                ddl(sql);
            }
        }
        ddl(Files.readString(examples.resolve("renew_subscriptions.sql")).replaceAll("(?m)^/\\s*$", ""));
        try (Statement s = oracle.createStatement();
             ResultSet r = s.executeQuery("SELECT name, line, text FROM user_errors")) {
            if (r.next()) {
                throw new IllegalStateException(r.getString(1) + " line " + r.getInt(2) + ": " + r.getString(3));
            }
        }
        oracle.setAutoCommit(false);
        client = MongoClients.create(System.getenv("MONGODB_URI"));
        factory = new SimpleMongoClientDatabaseFactory(client, "compare");
        mongo = new MongoTemplate(factory);
        for (String name : new String[] {"plans", "subscriptions", "accounts", "invoices", "job_runs", "counters"}) {
            mongo.createCollection(name);
        }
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
            for (String table : new String[] {"plans", "subscriptions", "accounts", "invoices", "job_runs"}) {
                s.execute("DELETE FROM " + table);
            }
            oracle.commit();
            s.execute("ALTER SEQUENCE job_run_seq RESTART START WITH 1");
            s.execute("ALTER SEQUENCE invoice_seq RESTART START WITH 1");
        }
        for (String name : new String[] {"plans", "subscriptions", "accounts", "invoices", "job_runs", "counters"}) {
            mongo.getDb().getCollection(name).deleteMany(new Document());
        }
        mongo.getDb().getCollection("invoices").dropIndexes();
        mongo.insert(new Document("_id", "job_run_seq").append("value", 0L), "counters");
        mongo.insert(new Document("_id", "invoice_seq").append("value", 0L), "counters");
    }

    // ---- scenarios -------------------------------------------------------

    @Test
    void roundingAndDiscounts() throws Exception {
        List<Sub> subs = new ArrayList<>();
        String[] types = {"LOYAL", "STAFF", null, "OTHER"};
        int id = 1;
        for (String plan : new String[] {"HALF", "Y1", "Y2", "M1"}) {
            for (String type : types) {
                subs.add(new Sub(id++, 1, plan, "ACTIVE", at("2026-03-20T00:00"), type, "Y"));
            }
        }
        assertSame(new Data(plans(), List.of(new Account(1, "0", null)), subs), RUN, "N");
    }

    @Test
    void creditCasesAndOrder() throws Exception {
        assertSame(new Data(plans(),
                List.of(new Account(1, null, null), new Account(2, "-5.00", 99), new Account(3, "25.00", null),
                        new Account(4, "4.00", null)),
                List.of(sub(1, 1, "2026-03-20T00:00"), sub(2, 2, "2026-03-20T00:00"), sub(3, 3, "2026-03-20T00:00"),
                        sub(4, 3, "2026-03-01T00:00"), sub(5, 3, "2026-03-10T00:00"), sub(6, 4, "2026-03-20T00:00"),
                        sub(7, 50, "2026-03-20T00:00"))), RUN, "N");
    }

    @Test
    void monthEndsAndTimeOfDay() throws Exception {
        assertSame(new Data(plans(), List.of(new Account(1, "0", null)),
                List.of(sub(1, 1, "2026-02-28T08:30"), sub(2, 1, "2026-01-30T00:00"), sub(3, 1, "2026-03-31T00:00"),
                        sub(4, 1, "2026-03-31T12:00"), sub(5, 1, "2025-02-28T23:59:59"))),
                at("2026-03-15T09:00"), "N");
    }

    @Test
    void nullReferrerBlocksEveryoneButStillExpires() throws Exception {
        assertSame(new Data(plans(), List.of(new Account(1, "0", null), new Account(2, "-1.00", null)),
                List.of(sub(1, 1, "2026-03-20T00:00"),
                        new Sub(2, 1, "M1", "ACTIVE", at("2026-03-01T00:00"), null, "N"))), RUN, "N");
    }

    @Test
    void noteTruncation() throws Exception {
        List<Sub> subs = new ArrayList<>();
        for (int i = 1000; i < 1100; i++) {
            subs.add(sub(i, 99, "2026-03-20T00:00"));
        }
        assertSame(new Data(plans(), List.of(), subs), RUN, "N");
    }

    @Test
    void dryRunValues() throws Exception {
        Data data = new Data(plans(), List.of(new Account(1, "3.00", null)), List.of(sub(1, 1, "2026-03-20T00:00")));
        for (String dry : new String[] {"Y", "y", null}) {
            reset();
            assertSame(data, RUN, dry);
        }
    }

    @Test
    void nullRunDate() throws Exception {
        assertSame(new Data(plans(), List.of(), List.of()), null, "N");
    }

    @Test
    void duplicateInvoiceRollsEverythingBack() throws Exception {
        seed(new Data(plans(), List.of(new Account(1, "1.00", null), new Account(2, "1.00", null)),
                List.of(sub(1, 1, "2026-03-20T00:00"), sub(2, 2, "2026-03-20T00:00"))));
        try (Statement s = oracle.createStatement()) {
            s.execute("INSERT INTO invoices VALUES (2, 0, 0, 1, DATE '2026-01-01', SYSTIMESTAMP)");
        }
        oracle.commit();
        mongo.getDb().getCollection("invoices").createIndex(new Document("invoice_id", 1),
                new IndexOptions().unique(true));
        mongo.insert(new Document("invoice_id", 2L).append("sub_id", 0).append("account_id", 0)
                .append("amount", money("1")).append("due_date", date(at("2026-01-01T00:00"))), "invoices");

        Outcome expected = runOracle(RUN, "N");
        assertEquals(true, expected.raised());
        assertEquals(expected, runJava(RUN, "N"));
    }

    @Test
    void randomData() throws Exception {
        int renewedInvoices = 0;
        for (int seed = 1; seed <= 300; seed++) {
            reset();
            Random r = new Random(seed);
            Data data = random(r);
            LocalDateTime when = randomDate(r, 2026, 1, 4);
            String dry = r.nextInt(10) == 0 ? "Y" : "N";
            seed(data);
            Outcome expected = runOracle(when, dry);
            assertEquals(expected, runJava(when, dry), "seed " + seed + " " + data + " " + when);
            renewedInvoices += expected.invoices().size();
        }
        System.out.println("RANDOM invoices compared: " + renewedInvoices);
    }

    /** Oracle waits for the other writer; the Java hits a conflict and retries the run. */
    @Test
    void concurrentWriterEndsTheSame() throws Exception {
        seed(new Data(plans(), List.of(new Account(1, "0", null)), List.of(sub(1, 1, "2026-03-20T00:00"))));

        try (Connection other = DriverManager.getConnection(
                System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"))) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                s.execute("UPDATE accounts SET credit = 100 WHERE account_id = 1");
            }
            Thread commit = later(() -> {
                try {
                    other.commit();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            Outcome fromOracle = runOracle(RUN, "N");
            commit.join();
            assertEquals(false, fromOracle.raised());
            assertEquals(List.of("1|90"), fromOracle.accounts());
        }

        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("accounts").updateOne(other, Filters.eq("account_id", 1),
                    Updates.set("credit", money("100")));
            Thread commit = later(other::commitTransaction);
            new RenewSubscriptions(mongo, factory).run(RUN, "N");
            commit.join();
        }
        assertEquals(0, new java.math.BigDecimal("90").compareTo(mongo.getDb().getCollection("accounts")
                .find(Filters.eq("account_id", 1)).first().get("credit", Decimal128.class).bigDecimalValue()));
    }

    /** Another session moves end_date to a date that is still due: both skip it. */
    @Test
    void concurrentEndDateChangeIsSkipped() throws Exception {
        seed(new Data(plans(), List.of(new Account(1, "0", null)), List.of(sub(1, 1, "2026-03-20T00:00"))));

        try (Connection other = DriverManager.getConnection(
                System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"))) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                s.execute("UPDATE subscriptions SET end_date = DATE '2026-03-25' WHERE sub_id = 1");
            }
            Thread commit = later(() -> {
                try {
                    other.commit();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            Outcome fromOracle = runOracle(RUN, "N");
            commit.join();
            assertEquals(List.of(), fromOracle.invoices());
        }

        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("subscriptions").updateOne(other, Filters.eq("sub_id", 1),
                    Updates.set("end_date", date(at("2026-03-25T00:00"))));
            Thread commit = later(other::commitTransaction);
            new RenewSubscriptions(mongo, factory).run(RUN, "N");
            commit.join();
        }
        assertEquals(0, mongo.getDb().getCollection("invoices").countDocuments());
        assertEquals(date(at("2026-03-25T00:00")), mongo.getDb().getCollection("subscriptions")
                .find(Filters.eq("sub_id", 1)).first().getDate("end_date"));
        assertEquals(0, mongo.getDb().getCollection("job_runs").find().first().getInteger("renewed"));
    }

    // ---- data ------------------------------------------------------------

    private static Thread later(Runnable action) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            action.run();
        });
        t.start();
        return t;
    }

    private static List<Plan> plans() {
        return List.of(new Plan("M1", 1, "10.00"), new Plan("HALF", 1, "0.25"), new Plan("Y1", 12, "10.00"),
                new Plan("Y2", 23, "10.01"));
    }

    private static Sub sub(int id, int account, String end) {
        return new Sub(id, account, "M1", "ACTIVE", at(end), null, "Y");
    }

    @SafeVarargs
    private static <T> T pick(Random r, T... values) {
        return values[r.nextInt(values.length)];
    }

    private static String cents(Random r, int bound) {
        return BigDecimal.valueOf(r.nextInt(bound), 2).toPlainString();
    }

    private static LocalDateTime randomDate(Random r, int year, int firstMonth, int months) {
        LocalDateTime month = LocalDateTime.of(year, firstMonth, 1, 0, 0).plusMonths(r.nextInt(months));
        int last = month.toLocalDate().lengthOfMonth();
        int day = r.nextBoolean() ? last - r.nextInt(3) : 1 + r.nextInt(last);
        LocalDateTime result = month.withDayOfMonth(day);
        return r.nextInt(4) == 0 ? result.plusSeconds(r.nextInt(86400)) : result;
    }

    private static Data random(Random r) {
        List<Plan> plans = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            plans.add(new Plan("P" + i, pick(r, 1, 2, 3, 6, 12, 13, 24, 36), cents(r, 100_000)));
        }
        List<Account> accounts = new ArrayList<>();
        for (int id = 1; id <= 6; id++) {
            if (r.nextInt(8) == 0) {
                continue;
            }
            String credit = pick(r, null, "0", "-" + cents(r, 5000), cents(r, 5000), cents(r, 2_000_000));
            Integer referrer = r.nextInt(8) == 0 ? null : 1 + r.nextInt(12);
            accounts.add(new Account(id, credit, referrer));
        }
        List<Sub> subs = new ArrayList<>();
        int count = r.nextInt(14);
        for (int id = 1; id <= count; id++) {
            subs.add(new Sub(id, 1 + r.nextInt(7), pick(r, "P0", "P1", "P2", "P3", "P0", "P1", "GONE"),
                    pick(r, "ACTIVE", "ACTIVE", "ACTIVE", "ACTIVE", "PAUSED", "EXPIRED"),
                    randomDate(r, 2026, 1, 5),
                    pick(r, null, "LOYAL", "STAFF", "OTHER"), pick(r, null, "Y", "Y", "N")));
        }
        return new Data(plans, accounts, subs);
    }

    private static void seed(Data data) throws SQLException {
        for (Plan p : data.plans()) {
            insert("INSERT INTO plans VALUES (?, ?, ?)", p.code(), p.months(), new BigDecimal(p.price()));
            mongo.insert(new Document("plan_code", p.code()).append("term_months", p.months())
                    .append("monthly_price", money(p.price())), "plans");
        }
        for (Account a : data.accounts()) {
            insert("INSERT INTO accounts VALUES (?, ?, ?)", a.id(), decimal(a.credit()), a.referredBy());
            mongo.insert(new Document("account_id", a.id()).append("credit", money(a.credit()))
                    .append("referred_by", a.referredBy()), "accounts");
        }
        for (Sub s : data.subs()) {
            insert("INSERT INTO subscriptions VALUES (?, ?, ?, ?, DATE '2025-01-01', ?, ?, ?)",
                    s.id(), s.account(), s.plan(), s.status(), Timestamp.valueOf(s.end()), s.discount(), s.auto());
            mongo.insert(new Document("sub_id", s.id()).append("account_id", s.account())
                    .append("plan_code", s.plan()).append("status", s.status()).append("end_date", date(s.end()))
                    .append("discount_type", s.discount()).append("auto_renew", s.auto()), "subscriptions");
        }
        oracle.commit();
    }

    private static void insert(String sql, Object... values) throws SQLException {
        try (PreparedStatement s = oracle.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                s.setObject(i + 1, values[i]);
            }
            s.executeUpdate();
        }
    }

    // ---- running ---------------------------------------------------------

    private static void assertSame(Data data, LocalDateTime when, String dry) throws Exception {
        seed(data);
        Outcome expected = runOracle(when, dry);
        assertEquals(expected, runJava(when, dry));
    }

    private static Outcome runOracle(LocalDateTime when, String dry) throws SQLException {
        boolean raised = false;
        try (CallableStatement call = oracle.prepareCall("{call renew_subscriptions(?, ?)}")) {
            call.setTimestamp(1, when == null ? null : Timestamp.valueOf(when));
            call.setString(2, dry);
            call.execute();
        } catch (SQLException e) {
            System.out.println("ORACLE raised: " + e.getMessage().lines().findFirst().orElse(""));
            raised = true;
            oracle.rollback();
        }
        return new Outcome(raised,
                rows("SELECT sub_id, status, end_date FROM subscriptions ORDER BY sub_id"),
                rows("SELECT account_id, credit FROM accounts ORDER BY account_id"),
                rows("SELECT invoice_id, sub_id, account_id, amount, due_date FROM invoices ORDER BY invoice_id"),
                rows("SELECT run_id, run_date, renewed, failed, note FROM job_runs ORDER BY run_id"),
                used("job_run_seq"), used("invoice_seq"));
    }

    private static long used(String sequence) throws SQLException {
        try (Statement s = oracle.createStatement();
             ResultSet r = s.executeQuery("SELECT " + sequence + ".NEXTVAL FROM dual")) {
            r.next();
            return r.getLong(1) - 1;
        }
    }

    private static List<String> rows(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement s = oracle.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                    Object v = "DATE".equals(r.getMetaData().getColumnTypeName(i))
                            ? r.getTimestamp(i).toLocalDateTime() : r.getObject(i);
                    row.add(v instanceof BigDecimal d ? plain(d) : String.valueOf(v));
                }
                rows.add(String.join("|", row));
            }
        }
        return rows;
    }

    private static Outcome runJava(LocalDateTime when, String dry) {
        boolean raised = false;
        try {
            new RenewSubscriptions(mongo, factory).run(when, dry);
        } catch (RuntimeException e) {
            System.out.println("JAVA raised: " + e.getClass().getSimpleName());
            raised = true;
        }
        return new Outcome(raised,
                docs("subscriptions", "sub_id", "status", "end_date"),
                docs("accounts", "account_id", "credit"),
                docs("invoices", "invoice_id", "sub_id", "account_id", "amount", "due_date"),
                docs("job_runs", "run_id", "run_date", "renewed", "failed", "note"),
                counter("job_run_seq"), counter("invoice_seq"));
    }

    private static long counter(String name) {
        return ((Number) mongo.getDb().getCollection("counters").find(Filters.eq("_id", name)).first()
                .get("value")).longValue();
    }

    private static List<String> docs(String collection, String... fields) {
        List<String> rows = new ArrayList<>();
        for (Document d : mongo.getDb().getCollection(collection).find().sort(new Document(fields[0], 1))) {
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
            rows.add(String.join("|", row));
        }
        return rows;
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

    private static BigDecimal decimal(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    private static Decimal128 money(String v) {
        return v == null ? null : new Decimal128(new BigDecimal(v));
    }
}
