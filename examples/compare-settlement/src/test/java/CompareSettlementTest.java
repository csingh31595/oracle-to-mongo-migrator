import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;

class CompareSettlementTest {

    /** What a run leaves behind. Generated IDs, timestamps and error text are left out. */
    record Outcome(boolean raised, Map<Integer, String> orderStatus, Map<Integer, String> netByOrder,
                   Map<Integer, String> balances, List<Integer> failedOrders) {}

    record Order(int id, Integer customer, String region, Instant date, String total, String coupon) {}

    private static Connection oracle;
    private static MongoClient client;
    private static MongoTemplate mongo;
    private static MongoTransactionManager txManager;
    private static Instant now;
    private static Instant today;

    @BeforeAll
    static void connect() throws Exception {
        oracle = DriverManager.getConnection(System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"));
        for (String block : Files.readString(Path.of("oracle/schema.sql")).split("(?m)^/\\s*$")) {
            if (!block.isBlank()) {
                ddl(block);
            }
        }
        // The procedure under comparison is the unmodified sample file.
        ddl(Files.readString(Path.of("../settle_daily_orders.sql")).replaceAll("(?m)^/\\s*$", ""));
        try (Statement s = oracle.createStatement();
             ResultSet r = s.executeQuery("SELECT name, line, text FROM user_errors")) {
            if (r.next()) {
                throw new IllegalStateException(r.getString(1) + " line " + r.getInt(2) + ": " + r.getString(3));
            }
        }
        try (Statement s = oracle.createStatement();
             ResultSet r = s.executeQuery("SELECT SYSDATE FROM dual")) {
            r.next();
            now = r.getTimestamp(1).toLocalDateTime().toInstant(ZoneOffset.UTC);
            today = now.truncatedTo(ChronoUnit.DAYS);
        }
        oracle.setAutoCommit(false);

        client = MongoClients.create(System.getenv("MONGODB_URI"));
        MongoDatabaseFactory factory = new SimpleMongoClientDatabaseFactory(client, "compare");
        mongo = new MongoTemplate(factory);
        txManager = new MongoTransactionManager(factory);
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
        try (Statement s = oracle.createStatement()) {
            for (String table : new String[] {"orders", "settlements", "customer_balances", "settlement_errors"}) {
                s.execute("DELETE FROM " + table);
            }
        }
        oracle.commit();
        mongo.getDb().drop();
        for (String name : new String[] {"orders", "settlements", "customer_balances", "settlement_errors", "counters"}) {
            mongo.createCollection(name);
        }
    }

    // ---- scenarios -------------------------------------------------------

    @Test
    void roundingAndRepeatCustomers() throws Exception {
        assertSame(List.of(
                order(1, 1, "100.00"), order(2, 1, "0.01"), order(3, 2, "999999.99"),
                order(4, 3, "40.50"), order(5, 4, "-25.55")), "EU");
    }

    @Test
    void existingBalanceIsAddedTo() throws Exception {
        try (Statement s = oracle.createStatement()) {
            s.execute("INSERT INTO customer_balances VALUES (1, 500.25)");
        }
        oracle.commit();
        mongo.insert(new Document("customer_id", 1)
                .append("balance", new Decimal128(new BigDecimal("500.25"))), "customer_balances");

        assertSame(List.of(order(1, 1, "100.00")), "EU");
    }

    @Test
    void regionStatusAndDateFilters() throws Exception {
        assertSame(List.of(
                new Order(1, 1, "EU", today.minus(1, ChronoUnit.DAYS), "10.00", null),
                new Order(2, 1, "EU", today.minus(1, ChronoUnit.DAYS).minusSeconds(1), "10.00", null),
                new Order(3, 1, "US", now, "10.00", null),
                new Order(4, 1, "EU", today.plus(5, ChronoUnit.DAYS), "10.00", null)), "EU");
    }

    @Test
    void nullRegionMatchesNothing() throws Exception {
        assertSame(List.of(new Order(1, 1, null, now, "10.00", null)), null);
    }

    @Test
    void emptyAndSetCoupons() throws Exception {
        assertSame(List.of(
                new Order(1, 1, "EU", now, "10.55", ""),
                new Order(2, 2, "EU", now, "10.55", "SAVE")), "EU");
    }

    @Test
    void oneFailedOrderIsSkippedAndLogged() throws Exception {
        assertSame(List.of(order(1, 1, "10.00"), order(2, 999, "10.00"), order(3, 3, "10.00")), "EU");
    }

    @Test
    void tenFailuresStillCommit() throws Exception {
        assertSame(failures(10), "EU");
    }

    @Test
    void elevenFailuresRollEverythingBack() throws Exception {
        assertSame(failures(11), "EU");
    }

    /**
     * A known difference, listed as an open TODO in the Java: Oracle settles a
     * NULL amount (these tables allow it) and the Java counts it as a failure.
     */
    @Test
    void nullTotalDiffersAsDocumented() throws Exception {
        List<Order> orders = List.of(order(1, 1, null));
        seed(orders);

        Outcome fromOracle = runOracle("EU");
        Outcome fromJava = runJava("EU");

        assertEquals("SETTLED", fromOracle.orderStatus().get(1));
        assertEquals(List.of(), fromOracle.failedOrders());
        assertEquals("SHIPPED", fromJava.orderStatus().get(1));
        assertEquals(List.of(1), fromJava.failedOrders());
    }

    /** Another session is editing order 1: SKIP LOCKED leaves it and settles the rest. */
    @Test
    void orderLockedByAnotherSessionIsSkipped() throws Exception {
        seed(List.of(order(1, 1, "10.00"), order(2, 2, "10.00")));

        Outcome fromOracle;
        try (Connection other = DriverManager.getConnection(
                System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"))) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                s.execute("UPDATE orders SET coupon_code = 'EDIT' WHERE order_id = 1");
            }
            fromOracle = runOracle("EU");
            other.rollback();
        }

        Outcome fromJava;
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("orders").updateOne(other, Filters.eq("order_id", 1),
                    Updates.set("coupon_code", "EDIT"));
            fromJava = runJava("EU");
            other.abortTransaction();
        }

        assertEquals("SHIPPED", fromOracle.orderStatus().get(1));
        assertEquals("SETTLED", fromOracle.orderStatus().get(2));
        assertEquals(fromOracle, fromJava);
    }

    /** Another session is editing a balance the job adds to: both wait, then finish. */
    @Test
    void busyBalanceIsWaitedFor() throws Exception {
        seed(List.of(order(1, 1, "100.00")));
        try (Statement s = oracle.createStatement()) {
            s.execute("INSERT INTO customer_balances VALUES (1, 5)");
        }
        oracle.commit();
        mongo.insert(new Document("customer_id", 1)
                .append("balance", new Decimal128(new BigDecimal("5"))), "customer_balances");

        Outcome fromOracle;
        try (Connection other = DriverManager.getConnection(
                System.getenv("ORACLE_URL"), "compare", System.getenv("ORACLE_PASSWORD"))) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                s.execute("UPDATE customer_balances SET balance = 50 WHERE customer_id = 1");
            }
            Thread commit = later(() -> {
                try {
                    other.commit();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            fromOracle = runOracle("EU");
            commit.join();
        }

        Outcome fromJava;
        try (ClientSession other = client.startSession()) {
            other.startTransaction();
            mongo.getDb().getCollection("customer_balances").updateOne(other, Filters.eq("customer_id", 1),
                    Updates.set("balance", new Decimal128(new BigDecimal("50"))));
            Thread commit = later(other::commitTransaction);
            fromJava = runJava("EU");
            commit.join();
        }

        assertEquals(fromOracle, fromJava);
    }

    // ---- helpers ---------------------------------------------------------

    private static Thread later(Runnable action) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            action.run();
        });
        thread.start();
        return thread;
    }

    private static Order order(int id, int customer, String total) {
        return new Order(id, customer, "EU", now, total, null);
    }

    private static List<Order> failures(int count) {
        List<Order> orders = new ArrayList<>(List.of(order(100, 1, "10.00")));
        for (int i = 1; i <= count; i++) {
            orders.add(order(i, 999, "10.00"));
        }
        return orders;
    }

    private static void assertSame(List<Order> orders, String region) throws Exception {
        seed(orders);
        Outcome expected = runOracle(region);
        Outcome actual = runJava(region);
        assertEquals(expected, actual);
    }

    private static void seed(List<Order> orders) throws SQLException {
        try (PreparedStatement insert = oracle.prepareStatement(
                "INSERT INTO orders VALUES (?, ?, ?, 'SHIPPED', ?, ?, ?)")) {
            for (Order o : orders) {
                insert.setInt(1, o.id());
                insert.setObject(2, o.customer());
                insert.setString(3, o.region());
                insert.setTimestamp(4, Timestamp.valueOf(LocalDateTime.ofInstant(o.date(), ZoneOffset.UTC)));
                insert.setBigDecimal(5, o.total() == null ? null : new BigDecimal(o.total()));
                insert.setString(6, o.coupon());
                insert.executeUpdate();
            }
        }
        oracle.commit();
        for (Order o : orders) {
            mongo.insert(new Document("order_id", o.id())
                    .append("customer_id", o.customer())
                    .append("region", o.region())
                    .append("status", "SHIPPED")
                    .append("order_date", Date.from(o.date()))
                    .append("total_amount", o.total() == null ? null : new Decimal128(new BigDecimal(o.total())))
                    .append("coupon_code", o.coupon()), "orders");
        }
    }

    private static Outcome runOracle(String region) throws SQLException {
        boolean raised = false;
        try (CallableStatement call = oracle.prepareCall("{call settle_daily_orders(?)}")) {
            call.setString(1, region);
            call.execute();
        } catch (SQLException e) {
            if (e.getErrorCode() != 20001) {
                throw e;
            }
            raised = true;
            oracle.rollback();
        }
        return new Outcome(raised,
                query("SELECT order_id, status FROM orders"),
                query("SELECT order_id, net_amount FROM settlements"),
                query("SELECT customer_id, balance FROM customer_balances"),
                query("SELECT order_id, 'x' FROM settlement_errors").keySet().stream().toList());
    }

    private static Map<Integer, String> query(String sql) throws SQLException {
        Map<Integer, String> rows = new TreeMap<>();
        try (Statement s = oracle.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                Object value = r.getObject(2);
                assertEquals(null, rows.put(r.getInt(1),
                        value instanceof BigDecimal d ? plain(d) : String.valueOf(value)), "duplicate row: " + sql);
            }
        }
        return rows;
    }

    private static Outcome runJava(String region) {
        boolean raised = false;
        SettleDailyOrdersJob job = new SettleDailyOrdersJob(mongo, txManager,
                (customer, total) -> {
                    if (Integer.valueOf(999).equals(customer)) {
                        throw new IllegalStateException("fee failed");
                    }
                    return total.multiply(new BigDecimal("0.0123456"));
                },
                name -> mongo.findAndModify(Query.query(Criteria.where("_id").is(name)),
                        new Update().inc("value", 1L),
                        FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, "counters")
                        .get("value"),
                Clock.fixed(now, ZoneOffset.UTC));
        try {
            job.run(region);
        } catch (IllegalStateException e) {
            if (!e.getMessage().startsWith("ORA-20001")) {
                throw e;
            }
            raised = true;
        }
        return new Outcome(raised,
                collect("orders", "order_id", "status"),
                collect("settlements", "order_id", "net_amount"),
                collect("customer_balances", "customer_id", "balance"),
                collect("settlement_errors", "order_id", "order_id").keySet().stream().toList());
    }

    private static Map<Integer, String> collect(String collection, String key, String value) {
        Map<Integer, String> rows = new TreeMap<>();
        for (Document d : mongo.findAll(Document.class, collection)) {
            Object v = d.get(value);
            assertEquals(null, rows.put(d.getInteger(key),
                    v instanceof Decimal128 n ? plain(n.bigDecimalValue()) : String.valueOf(v)),
                    "duplicate document: " + collection);
        }
        return rows;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
