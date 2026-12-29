import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.bson.Document;
import org.bson.types.Decimal128;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.mongodb.MongoException;

/**
 * Migration of the Oracle procedure settle_daily_orders(p_region). NOT READY TO SHIP:
 * resolve every TODO(migration) first.
 *
 * Requires a replica set or sharded cluster (multi-document transactions).
 * Assumes collections orders, settlements, customer_balances and settlement_errors
 * with field names equal to the Oracle column names.
 */
@Component
public class SettleDailyOrdersJob {

    /** Stands in for fee_pkg.calculate_fee, whose source was not provided. May return null. */
    public interface FeeCalculator {
        // TODO(migration): [other] Port fee_pkg.calculate_fee. Confirm it has no side effects
        // or database writes: this job can call it more than once for the same order (see run()).
        BigDecimal calculateFee(Object customerId, BigDecimal totalAmount);
    }

    /** Stands in for settlement_seq and error_seq. */
    public interface IdSource {
        // TODO(migration): [sequence_identity] Choose ObjectId, a counter collection or another
        // generator, and check what downstream code expects (numeric, ordered, unique against
        // already migrated IDs). Oracle sequences are not rolled back, so a counter must be
        // incremented OUTSIDE the settlement transaction.
        Object next(String sequenceName);
    }

    private static final int BATCH_SIZE = 500;
    private static final int MAX_FAILURES = 10;
    /** Pauses double from 100 ms, so the attempts span about 3 seconds. */
    private static final int MAX_ATTEMPTS = 6;
    private static final int WRITE_CONFLICT = 112;

    private final MongoTemplate mongo;
    private final TransactionTemplate tx;
    private final TransactionTemplate outsideTx;
    private final FeeCalculator fees;
    private final IdSource ids;
    // TODO(migration): [date_truncation] SYSDATE uses the Oracle server's clock and time zone.
    // The zone of this clock decides where "yesterday" begins; set it to match the database server.
    private final Clock clock;

    public SettleDailyOrdersJob(MongoTemplate mongo, MongoTransactionManager txManager,
                                FeeCalculator fees, IdSource ids, Clock clock) {
        this.mongo = mongo;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outsideTx = new TransactionTemplate(txManager);
        this.outsideTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        this.fees = fees;
        this.ids = ids;
        this.clock = clock;
    }

    /** Signals that one order failed, so the current transaction must be rolled back. */
    private static final class OrderFailed extends RuntimeException {
        private final transient Object orderKey;
        private final transient Object orderId;

        OrderFailed(Object orderKey, Object orderId, RuntimeException cause) {
            super(cause.getMessage(), cause);
            this.orderKey = orderKey;
            this.orderId = orderId;
        }
    }

    /** Signals that another session is writing this order, so it is left out of the run. */
    private static final class OrderLocked extends RuntimeException {
        private final transient Object orderKey;

        OrderLocked(Object orderKey, RuntimeException cause) {
            super(cause);
            this.orderKey = orderKey;
        }
    }

    public void run(String region) {
        // In Oracle, region = NULL (or '') matches nothing. In MongoDB, {region: null}
        // would match documents with a null or missing region.
        if (region == null || region.isEmpty()) {
            return;
        }

        List<Object> candidates = findCandidates(region);
        List<Object> failed = new ArrayList<>();
        List<Object> locked = new ArrayList<>();
        int attempt = 1;

        // TODO(migration): [multi_table_transaction] Oracle runs the whole job as one transaction:
        // more than 10 failures undoes every settlement. This keeps that behavior with one MongoDB
        // transaction, which is limited by transactionLifetimeLimitSeconds (default 60s) and by
        // cache pressure. A large run will abort with nothing committed. Decide whether to keep
        // all-or-nothing or move to per-order or per-batch commits with compensation.
        //
        // TODO(migration): [other] MongoDB has no SAVEPOINT. To undo one failed order, the whole
        // transaction is aborted and replayed without that order. Cost grows with the number of
        // failures, and fee_pkg is called again for orders that are replayed.
        while (true) {
            try {
                tx.executeWithoutResult(status -> {
                    for (Object orderKey : candidates) {
                        if (!failed.contains(orderKey) && !locked.contains(orderKey)) {
                            settleOne(region, orderKey);
                        }
                    }
                    if (failed.size() > MAX_FAILURES) {
                        // Thrown inside the callback, so every settlement is rolled back.
                        // Replaces RAISE_APPLICATION_ERROR(-20001, ...).
                        throw new IllegalStateException("ORA-20001: Too many settlement failures");
                    }
                });
                return;
            } catch (OrderFailed e) {
                // The transaction has been rolled back at this point.
                logError(e.orderId, e.getMessage());
                failed.add(e.orderKey);
            } catch (OrderLocked e) {
                locked.add(e.orderKey);
            } catch (RuntimeException e) {
                // Any other conflict: Oracle would wait for the other writer. Nothing was
                // committed, so start again. Sequence numbers already drawn are not reused.
                if (attempt == MAX_ATTEMPTS || !isTransient(e)) {
                    throw e;
                }
                pause(100L << (attempt++ - 1));
            }
        }
    }

    private List<Object> findCandidates(String region) {
        // TODO(migration): [date_truncation] TRUNC(SYSDATE) - 1 is midnight at the start of
        // yesterday. There is no upper bound, as in the source.
        Date since = Date.from(LocalDate.now(clock).minusDays(1).atStartOfDay(clock.getZone()).toInstant());

        Query query = Query.query(Criteria.where("region").is(region)
                .and("status").is("SHIPPED")
                .and("order_date").gte(since));
        query.fields().include("_id");
        // TODO(migration): [bulk_operation] The source fetches 500 rows at a time but writes row by
        // row. Writes are kept row by row so failures stay per order; consider bulkWrite if slow.
        query.cursorBatchSize(BATCH_SIZE);

        return mongo.find(query, Document.class, "orders").stream()
                .map(d -> d.get("_id"))
                .toList();
    }

    private void settleOne(String region, Object orderKey) {
        Object orderId = null;
        try {
            // TODO(migration): [rowid_usage] ROWID is replaced by _id. Confirm that each Oracle row
            // maps to exactly one document with a stable _id.
            //
            // TODO(migration): [row_locking] FOR UPDATE SKIP LOCKED has no equivalent. A write
            // conflict on this claim leaves the order out, as SKIP LOCKED would. Unlike Oracle,
            // orders are not locked up front, so a writer arriving mid-run also causes a skip.
            // Decide whether concurrent runs need a lease/claim field.
            Query claim = Query.query(Criteria.where("_id").is(orderKey)
                    .and("region").is(region)
                    .and("status").is("SHIPPED"));
            Document order;
            try {
                order = mongo.findAndModify(claim, Update.update("status", "SETTLED"),
                        Document.class, "orders");
            } catch (RuntimeException e) {
                if (isWriteConflict(e)) {
                    throw new OrderLocked(orderKey, e);
                }
                throw e;
            }
            if (order == null) {
                return; // Already settled or changed since the candidate list was read.
            }
            orderId = order.get("order_id");
            Object customerId = order.get("customer_id");

            // TODO(migration): [other] In Oracle a NULL total_amount gives a NULL net and, if the
            // constraints allow it, NULLs the customer balance. Here it throws and counts as a
            // failure. Confirm which is wanted.
            BigDecimal total = toBigDecimal(order.get("total_amount"));
            BigDecimal fee = fees.calculateFee(customerId, total);

            // TODO(migration): [number_precision] Mirrors Oracle rounding on assignment:
            // l_fee NUMBER(12,4), l_net NUMBER(10,2), half up. Oracle raises on overflow.
            fee = fee == null ? BigDecimal.ZERO : checkPrecision(fee.setScale(4, RoundingMode.HALF_UP), 12);
            BigDecimal net = checkPrecision(total.subtract(fee).setScale(2, RoundingMode.HALF_UP), 10);

            // TODO(migration): [null_empty_string] The source tests coupon_code = ''. Oracle treats
            // '' as NULL, so this is never true and ROUND(l_net, 0) never runs. That behavior is
            // kept: no whole-unit rounding. If the intent was "coupon_code IS NULL" or a non-null
            // empty value, add the rounding here.

            // TODO(migration): [sequence_identity] settlement_id replaces settlement_seq.NEXTVAL,
            // see IdSource. Fetched outside the transaction: like a sequence, it is not rolled back.
            Object settlementId = outsideTx.execute(status -> ids.next("settlement_seq"));

            mongo.insert(new Document("settlement_id", settlementId)
                    .append("order_id", orderId)
                    .append("net_amount", new Decimal128(net))
                    .append("settled_on", Date.from(clock.instant())), "settlements");

            // TODO(migration): [merge_upsert] MERGE becomes an upsert with $inc. It needs a unique
            // index on customer_balances.customer_id. A NULL customer_id or NULL existing balance
            // behaves differently from Oracle.
            mongo.upsert(Query.query(Criteria.where("customer_id").is(customerId)),
                    new Update().inc("balance", new Decimal128(net)), "customer_balances");
        } catch (OrderLocked e) {
            throw e;
        } catch (RuntimeException e) {
            // Write conflicts and other transient transaction errors are not bad orders:
            // fail the run (nothing is committed) rather than count them.
            if (isTransient(e)) {
                throw e;
            }
            throw new OrderFailed(orderKey, orderId != null ? orderId : orderKey, e);
        }
    }

    private void logError(Object orderId, String message) {
        // TODO(migration): [autonomous_transaction] Written outside the settlement transaction so it
        // survives the final rollback. Unlike Oracle, it is written after the rollback, so a crash
        // in between loses the entry. Replays add no duplicates because failed orders are excluded,
        // but a rerun of the job logs them again (as Oracle does).
        // TODO(migration): [sequence_identity] error_id replaces error_seq.NEXTVAL, see IdSource.
        // Suspends any caller transaction too, so the entry survives its rollback.
        outsideTx.executeWithoutResult(status -> mongo.insert(new Document("error_id", ids.next("error_seq"))
                .append("order_id", orderId)
                .append("message", message)
                .append("logged_at", Date.from(clock.instant())), "settlement_errors"));
    }

    private static boolean isTransient(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof MongoException m
                    && m.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                return true;
            }
            if (t instanceof TransientDataAccessException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWriteConflict(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof MongoException m && m.getCode() == WRITE_CONFLICT) {
                return true;
            }
        }
        return false;
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry", e);
        }
    }

    private static BigDecimal toBigDecimal(Object value) {
        if (value instanceof Decimal128 d) {
            return d.bigDecimalValue();
        }
        if (value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double d) {
            return BigDecimal.valueOf(d);
        }
        throw new IllegalArgumentException("total_amount is missing or not numeric: " + value);
    }

    private static BigDecimal checkPrecision(BigDecimal value, int precision) {
        if (value.precision() > precision) {
            throw new ArithmeticException("Value exceeds NUMBER precision " + precision + ": " + value);
        }
        return value;
    }
}
