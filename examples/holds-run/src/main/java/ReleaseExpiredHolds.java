import com.mongodb.MongoException;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Translation of the Oracle procedure release_expired_holds.
 *
 * Assumes: collections named after the tables, fields named after the columns (lower case), money
 * stored as Decimal128, DATE stored as UTC wall-clock time, unique indexes on holds.hold_id and
 * stock.sku, and sequences held in "counters" as {_id: name, value: last used}. The
 * MongoTemplate, MongoTransactionManager and MongoDatabaseFactory must share one factory. The
 * transaction manager must be configured with read concern "snapshot", write concern "majority"
 * and read preference "primary".
 */
@Component
public class ReleaseExpiredHolds {

    private static final BigDecimal DEFAULT_FEE_RATE = new BigDecimal("0.1");
    /** How long conflicts are retried. Oracle would wait without limit. */
    private static final Duration MAX_WAIT = Duration.ofSeconds(30);
    private static final long MAX_BACKOFF_MILLIS = 1000;
    private static final long BASE_BACKOFF_MILLIS = 50;
    private static final int WRITE_CONFLICT = 112;

    private final MongoTemplate mongo;
    private final MongoDatabaseFactory factory;
    private final TransactionTemplate transaction;

    public ReleaseExpiredHolds(MongoTemplate mongo, MongoTransactionManager transactionManager,
            MongoDatabaseFactory factory) {
        this.mongo = mongo;
        this.factory = factory;
        this.transaction = new TransactionTemplate(transactionManager);
        // TODO(migration): [multi_table_transaction] The source's COMMIT would also commit any
        // uncommitted work of its caller. Here a call made inside a transaction is rejected, because
        // joining it would neither commit at this point nor be retryable. Decide if callers need that.
    }

    public void run(LocalDateTime asOf) {
        run(asOf, DEFAULT_FEE_RATE);
    }

    /** A null fee rate releases holds without refunds, as NULL arithmetic does in the source. */
    public void run(LocalDateTime asOf, BigDecimal feeRate) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("release_expired_holds commits, so it cannot join a transaction");
        }
        Cursor cursor = new Cursor();
        int attempt = 1;
        Instant deadline = Instant.now().plus(MAX_WAIT);
        // TODO(migration): [multi_table_transaction] One COMMIT covers every hold, stock row, refund
        // and the log, so the whole run is one transaction. MongoDB aborts a transaction that exceeds
        // transactionLifetimeLimitSeconds (default 60), and large ones strain the cache. Decide: keep
        // all-or-nothing (bounded volume only), or commit per hold and make the job restartable.
        while (true) {
            int lockedBefore = cursor.locked.size();
            try {
                transaction.executeWithoutResult(status -> release(asOf, feeRate, cursor));
                return;
            } catch (RuntimeException e) {
                if (!isTransient(e)) {
                    // Includes an unknown commit result: rerunning could not tell whether it committed.
                    throw e;
                }
                if (cursor.locked.size() > lockedBefore) {
                    continue; // SKIP LOCKED: restart without that hold; not counted as an attempt
                }
                if (Instant.now().isAfter(deadline)) {
                    throw e;
                }
                backOff(attempt++);
            }
        }
    }

    private void release(LocalDateTime asOf, BigDecimal feeRate, Cursor cursor) {
        int released = 0;
        int skipped = 0;
        String detail = null;

        if (cursor.holds == null) {
            cursor.holds = expiredHolds(asOf);
        }

        for (Hold h : cursor.holds) {
            if (cursor.locked.contains(h.holdId())) {
                continue;
            }

            // TODO(migration): [row_locking] FOR UPDATE SKIP LOCKED leaves out, without counting it, a
            // hold that another session has locked or has changed since the cursor opened. A write
            // conflict is handled the same way here, but it restarts the run, which uses extra sequence
            // numbers. Other writers of a claimed hold get a write conflict instead of waiting.
            // Confirm that they cope with that.
            if (!claim(h, cursor)) {
                continue;
            }

            // TODO(migration): [row_locking] SELECT ... FOR UPDATE on stock. Writing first locks the
            // document before it is read: a busy or newly changed row conflicts, and the run retries
            // with a fresh snapshot. Unlike Oracle it stops after MAX_WAIT. Adds a lock_version
            // field to stock; confirm that other readers tolerate it.
            Document stock = mongo.findAndModify(
                    Query.query(Criteria.where("sku").is(h.sku())),
                    new Update().inc("lock_version", 1),
                    FindAndModifyOptions.options().returnNew(true),
                    Document.class, "stock");

            if (stock == null || number(stock, "reserved").compareTo(h.quantity()) < 0) {
                // TODO(migration): [savepoint] MongoDB has no savepoints. ROLLBACK TO before_hold only
                // had to undo the status change, so it is written back. The document stays
                // write-locked until commit. Confirm nothing (e.g. a trigger or change stream
                // consumer) reacts to the intermediate write.
                mongo.updateFirst(
                        Query.query(Criteria.where("hold_id").is(h.holdId())),
                        Update.update("status", "HELD"),
                        "holds");
                skipped++;
                detail = appendDetail(detail, h.sku());
                continue;
            }

            BigDecimal reserved = number(stock, "reserved");
            BigDecimal available = number(stock, "available");
            // NUMBER(8): fail the run on overflow, as Oracle would.
            fit(available.add(h.quantity()), 8, 0);
            fit(reserved.subtract(h.quantity()), 8, 0);
            int quantity = h.quantity().intValueExact();
            long matched = mongo.updateFirst(
                    Query.query(Criteria.where("sku").is(h.sku())
                            .and("reserved").is(stock.get("reserved"))
                            .and("available").is(stock.get("available"))),
                    new Update().inc("reserved", -quantity).inc("available", quantity),
                    "stock").getMatchedCount();
            if (matched != 1) {
                throw new IllegalStateException("stock changed within the transaction: " + h.sku());
            }

            // TODO(migration): [number_precision] BigDecimal stands in for NUMBER, rounded half up to
            // NUMBER(10,2). Confirm deposit is loaded as Decimal128, not double.
            BigDecimal refund = h.deposit() == null || feeRate == null
                    ? null
                    : fit(h.deposit().multiply(BigDecimal.ONE.subtract(feeRate)), 10, 2);

            if (refund != null && refund.signum() > 0) {
                // TODO(migration): [sequence_identity] refund_seq.NEXTVAL is replaced by a counter
                // incremented outside the transaction. Failed runs leave gaps as in Oracle, and so
                // does every retry here. Decide: counter or ObjectId. Seed it from the live sequence.
                long refundId = nextValue("refund_seq");
                // TRUNC(NULL) is unreachable: a null asOf selects no holds.
                // TODO(migration): [month_arithmetic] ADD_MONTHS maps the last day of a month to the
                // last day of the next (28 Feb -> 31 Mar), reproduced here. Confirm that rule.
                mongo.insert(new Document("refund_id", refundId)
                        .append("hold_id", h.holdId())
                        .append("customer_id", h.customerId())
                        .append("amount", new Decimal128(refund))
                        .append("created_on", toDate(addOneMonth(asOf.toLocalDate()).atStartOfDay())),
                        "refunds");
            }

            released++;
        }

        // TODO(migration): [sequence_identity] release_log_seq.NEXTVAL: same decision as above.
        long logId = nextValue("release_log_seq");
        // After NEXTVAL: in Oracle the NOT NULL insert fails with the number already used.
        Objects.requireNonNull(asOf, "p_as_of: release_log.run_on is NOT NULL");
        // TODO(migration): [null_empty_string] With nothing skipped, detail is an explicit null, as in
        // the column. Confirm readers do not expect "" or a missing field.
        mongo.insert(new Document("log_id", logId)
                .append("run_on", toDate(asOf))
                .append("released", released)
                .append("skipped", skipped)
                .append("detail", detail), "release_log");
    }

    /** The c_holds cursor, read in full by the first attempt and reused by retries. */
    private List<Hold> expiredHolds(LocalDateTime asOf) {
        if (asOf == null) {
            return List.of(); // "expires_at < NULL" is true for no row
        }
        Query query = Query.query(Criteria.where("status").is("HELD")
                        .and("expires_at").lt(toDate(asOf)))
                .with(Sort.by("expires_at", "hold_id"));
        List<Hold> holds = new ArrayList<>();
        for (Document d : mongo.find(query, Document.class, "holds")) {
            holds.add(new Hold(
                    d.get("hold_id"),
                    d.getString("sku"),
                    d.get("customer_id"),
                    number(d, "quantity"),
                    d.get("deposit") == null ? null : number(d, "deposit"),
                    d));
        }
        return holds;
    }

    /** UPDATE holds SET status = 'EXPIRED', guarded by the values the cursor read. */
    private boolean claim(Hold h, Cursor cursor) {
        Document read = h.read();
        Query guard = Query.query(Criteria.where("hold_id").is(h.holdId())
                .and("status").is("HELD")
                .and("expires_at").is(read.get("expires_at"))
                .and("sku").is(h.sku())
                .and("customer_id").is(h.customerId())
                .and("quantity").is(read.get("quantity"))
                .and("deposit").is(read.get("deposit")));
        try {
            return mongo.updateFirst(guard, Update.update("status", "EXPIRED"), "holds")
                    .getMatchedCount() == 1;
        } catch (RuntimeException e) {
            if (isWriteConflict(e)) {
                cursor.locked.add(h.holdId());
            }
            throw e;
        }
    }

    private static boolean isTransient(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof MongoException m
                    && m.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWriteConflict(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof MongoException m && m.getCode() == WRITE_CONFLICT) {
                return true;
            }
        }
        return false;
    }

    private static void backOff(int attempt) {
        long delay = Math.min(MAX_BACKOFF_MILLIS, BASE_BACKOFF_MILLIS << Math.min(attempt - 1, 10));
        try {
            Thread.sleep(delay + ThreadLocalRandom.current().nextLong(delay));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry", e);
        }
    }

    /** SUBSTR(detail || sku || ',', 1, 200). */
    private static String appendDetail(String detail, String sku) {
        String joined = (detail == null ? "" : detail) + sku + ",";
        return joined.substring(0, Math.min(joined.length(), 200));
    }

    /** Oracle ADD_MONTHS(date, 1). */
    private static LocalDate addOneMonth(LocalDate date) {
        LocalDate result = date.plusMonths(1);
        return date.getDayOfMonth() == date.lengthOfMonth()
                ? result.withDayOfMonth(result.lengthOfMonth())
                : result;
    }

    /** NUMBER(precision, scale): round half up, and fail on overflow. */
    private static BigDecimal fit(BigDecimal value, int precision, int scale) {
        BigDecimal rounded = value.setScale(scale, RoundingMode.HALF_UP);
        if (rounded.abs().compareTo(BigDecimal.ONE.movePointRight(precision - scale)) >= 0) {
            throw new ArithmeticException(
                    "value exceeds NUMBER(" + precision + "," + scale + "): " + rounded);
        }
        return rounded;
    }

    private static BigDecimal number(Document document, String field) {
        Object value = Objects.requireNonNull(document.get(field), field + " is NOT NULL");
        if (value instanceof Decimal128 decimal) {
            return decimal.bigDecimalValue();
        }
        return new BigDecimal(value.toString());
    }

    /** Runs on the raw driver without the session, so it is not rolled back. */
    private long nextValue(String sequence) {
        Document counter = factory.getMongoDatabase().getCollection("counters").findOneAndUpdate(
                Filters.eq("_id", sequence),
                Updates.inc("value", 1L),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (counter == null) {
            throw new IllegalStateException("counter not seeded: " + sequence);
        }
        return ((Number) counter.get("value")).longValue();
    }

    private static Date toDate(LocalDateTime value) {
        return Date.from(value.toInstant(ZoneOffset.UTC));
    }

    /** What survives a retry: the first result of the driving query, and holds found locked. */
    private static final class Cursor {
        private List<Hold> holds;
        private final Set<Object> locked = new HashSet<>();
    }

    private record Hold(Object holdId, String sku, Object customerId, BigDecimal quantity,
            BigDecimal deposit, Document read) {
    }
}
