import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Set;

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

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;

class SettleDailyOrdersJobTest {

    private static final Instant NOW = Instant.parse("2026-03-10T12:00:00Z");

    private static MongoClient client;
    private static MongoTemplate mongo;
    private static MongoTransactionManager txManager;

    @BeforeAll
    static void connect() {
        client = MongoClients.create(System.getenv("MONGODB_URI"));
        MongoDatabaseFactory factory = new SimpleMongoClientDatabaseFactory(client, "verify");
        mongo = new MongoTemplate(factory);
        txManager = new MongoTransactionManager(factory);
    }

    @AfterAll
    static void disconnect() {
        client.close();
    }

    @BeforeEach
    void reset() {
        mongo.getDb().drop();
        for (String name : new String[] {"orders", "settlements", "customer_balances", "settlement_errors", "counters"}) {
            mongo.createCollection(name);
        }
        mongo.getCollection("customer_balances")
                .createIndex(new Document("customer_id", 1), new IndexOptions().unique(true));
    }

    /** A counter collection on the same MongoTemplate: the risky case for transaction handling. */
    private static Object nextId(String name) {
        return mongo.findAndModify(Query.query(Criteria.where("_id").is(name)), new Update().inc("value", 1L),
                FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, "counters")
                .get("value");
    }

    /** Fee is 1.23456; the listed customers make the fee calculation fail. */
    private static SettleDailyOrdersJob job(Set<Object> failingCustomers) {
        return new SettleDailyOrdersJob(mongo, txManager,
                (customer, total) -> {
                    if (failingCustomers.contains(customer)) {
                        throw new IllegalStateException("fee failed for " + customer);
                    }
                    return new BigDecimal("1.23456");
                },
                SettleDailyOrdersJobTest::nextId,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static void order(int id, String customer, String region, Instant date, String coupon) {
        mongo.insert(new Document("order_id", id)
                .append("customer_id", customer)
                .append("region", region)
                .append("status", "SHIPPED")
                .append("order_date", Date.from(date))
                .append("coupon_code", coupon)
                .append("total_amount", new Decimal128(new BigDecimal("100.00"))), "orders");
    }

    private static long count(String collection) {
        return mongo.getCollection(collection).countDocuments();
    }

    private static long settledOrders() {
        return mongo.getCollection("orders").countDocuments(new Document("status", "SETTLED"));
    }

    private static BigDecimal balance(String customer) {
        Document doc = mongo.findOne(Query.query(Criteria.where("customer_id").is(customer)),
                Document.class, "customer_balances");
        return ((Decimal128) doc.get("balance")).bigDecimalValue();
    }

    @Test
    void settlesOrdersWithOracleRounding() {
        order(1, "a", "EU", NOW, "");
        order(2, "a", "EU", NOW, null);

        job(Set.of()).run("EU");

        assertEquals(2, settledOrders());
        assertEquals(2, count("settlements"));
        // fee 1.2346 (4 places), net 98.77 (2 places), no whole-unit rounding for ''
        assertEquals(new BigDecimal("197.54"), balance("a"));
    }

    @Test
    void onlyPicksTheRegionFromYesterdayOn() {
        order(1, "a", "EU", NOW.truncatedTo(ChronoUnit.DAYS).minus(1, ChronoUnit.DAYS), null);
        order(2, "a", "EU", NOW.minus(2, ChronoUnit.DAYS), null);
        order(3, "a", "US", NOW, null);

        job(Set.of()).run("EU");

        assertEquals(1, settledOrders());
    }

    @Test
    void oneFailedOrderIsUndoneAndLogged() {
        order(1, "a", "EU", NOW, null);
        order(2, "bad", "EU", NOW, null);
        order(3, "c", "EU", NOW, null);

        job(Set.of("bad")).run("EU");

        assertEquals(2, settledOrders());
        assertEquals(2, count("settlements"));
        assertEquals(1, count("settlement_errors"));
    }

    @Test
    void moreThanTenFailuresRollsBackEverythingButTheErrorLog() {
        order(0, "good", "EU", NOW, null);
        for (int i = 1; i <= 11; i++) {
            order(i, "bad", "EU", NOW, null);
        }

        assertThrows(IllegalStateException.class, () -> job(Set.of("bad")).run("EU"));

        assertEquals(0, settledOrders());
        assertEquals(0, count("settlements"));
        assertEquals(0, count("customer_balances"));
        assertEquals(11, count("settlement_errors"));
    }

    @Test
    void settlementIdsAreNotRolledBack() {
        order(0, "good", "EU", NOW, null);
        for (int i = 1; i <= 11; i++) {
            order(i, "bad", "EU", NOW, null);
        }

        assertThrows(IllegalStateException.class, () -> job(Set.of("bad")).run("EU"));

        // An Oracle sequence keeps its value after a rollback; so must the counter.
        Document counter = mongo.findById("settlement_seq", Document.class, "counters");
        assertEquals(true, counter != null && counter.getLong("value") >= 1);
    }
}
