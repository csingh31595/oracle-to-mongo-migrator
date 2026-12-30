import com.mongodb.MongoException;
import com.mongodb.client.result.UpdateResult;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Translation of the PL/SQL procedure process_stock_transfers.
 *
 * <p>Collections and fields carry the Oracle table and column names. Requires a unique index on
 * stock (warehouse_id, sku), and on transfer_requests.request_id.
 */
@Component
public class ProcessStockTransfers {

    private static final String REQUESTS = "transfer_requests";
    private static final String STOCK = "stock";
    private static final String LEDGER = "stock_ledger";
    private static final String RESERVATIONS = "reservations";
    private static final String RUNS = "transfer_runs";
    private static final String ERRORS = "transfer_errors";
    private static final String COUNTERS = "counters";

    private static final int DEFAULT_MAX_QTY = 100;
    private static final long MAX_NUMBER_10 = 9_999_999_999L;
    // NUMBER(12,2) holds magnitudes below 10^10.
    private static final BigDecimal NUMBER_12_2_LIMIT = BigDecimal.TEN.pow(10);
    private static final long RETRY_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final MongoTemplate mongo;
    private final TransactionTemplate transaction;
    private final TransactionTemplate outsideTransaction;

    public ProcessStockTransfers(MongoTemplate mongo, MongoTransactionManager transactionManager) {
        this.mongo = mongo;
        this.transaction = new TransactionTemplate(transactionManager);
        this.outsideTransaction = new TransactionTemplate(transactionManager);
        this.outsideTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    /** Applies the source's default for p_max_qty. */
    public void run(LocalDateTime runDate) {
        run(runDate, DEFAULT_MAX_QTY);
    }

    /** A null maxQty means no upper limit, as "r.qty > NULL" is never true in the source. */
    public void run(LocalDateTime runDate, Integer maxQty) {
        // In the source a null run date selects nothing and then fails on transfer_runs.run_date.
        Objects.requireNonNull(runDate, "runDate");
        // The source commits and rolls back itself, so it must not join a caller's transaction.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ProcessStockTransfers must not run inside a transaction");
        }

        Attempt attempt = new Attempt();
        try {
            runWithRetry(runDate, maxQty, attempt);
        } catch (RuntimeException | Error failure) {
            // WHEN OTHERS: the transaction is already rolled back; log, then rethrow.
            try {
                // TODO(migration): [autonomous_transaction] this row is written outside the rolled
                // back transaction, as log_error did. The text is the Java exception message, not
                // SQLERRM: decide whether anything reads these messages.
                logError(null, String.valueOf(failure.getMessage()), runDate);
            } catch (RuntimeException loggingFailure) {
                failure.addSuppressed(loggingFailure);
            }
            throw failure;
        }
    }

    private void runWithRetry(LocalDateTime runDate, Integer maxQty, Attempt attempt) {
        long deadline = System.nanoTime() + RETRY_LIMIT_NANOS;
        long backoffMillis = 10;
        while (true) {
            try {
                // TODO(migration): [multi_table_transaction] the whole batch is one transaction,
                // ending where the source commits. MongoDB limits a transaction to 60 seconds by
                // default and large ones strain the cache: decide the largest batch to support,
                // or whether to commit per request (which changes what a failure leaves behind).
                transaction.executeWithoutResult(status -> processBatch(runDate, maxQty, attempt));
                return;
            } catch (RuntimeException e) {
                // TODO(migration): [row_locking] Oracle waits for a locked row; here the
                // transaction aborts and is retried for up to 30 seconds, then fails. Confirm
                // the limit. An unknown commit result is not retried and needs a manual check.
                if (!isRetryable(e) || System.nanoTime() >= deadline) {
                    throw e;
                }
                pause(backoffMillis + ThreadLocalRandom.current().nextLong(backoffMillis));
                backoffMillis = Math.min(backoffMillis * 2, 1_000);
            }
        }
    }

    private void processBatch(LocalDateTime runDate, Integer maxQty, Attempt attempt) {
        ObjectId lockToken = new ObjectId();
        BigDecimal total = BigDecimal.ZERO;
        long moved = 0;
        long rejected = 0;

        for (Document request : openCursor(runDate, lockToken, attempt)) {
            // TODO(migration): [row_locking] on a retry the first attempt's rows are reused. A row
            // that another writer changed in between is skipped and not counted. Oracle would have
            // held it locked: confirm that skipping is acceptable.
            if (!lockRequest(request, lockToken)) {
                continue;
            }

            Object requestId = request.get("request_id");
            Object fromWarehouse = request.get("from_warehouse");
            Object toWarehouse = request.get("to_warehouse");
            String sku = request.getString("sku");
            Long qty = toLong(request.get("qty"));
            BigDecimal unitCost = toDecimal(request.get("unit_cost"));

            // TODO(migration): [number_precision] NUMBER(12,2) is kept as Decimal128, rounded
            // half up to 2 places, and overflow aborts the run. Confirm stored scales match.
            BigDecimal value = qty == null || unitCost == null
                    ? null
                    : number12_2(unitCost.multiply(BigDecimal.valueOf(qty)));

            // TODO(migration): [savepoint] MongoDB has no savepoints. Instead of writing and then
            // rolling back to before_request, every rejection test runs before the first data
            // write. Any new rejection rule must also be placed before the writes.

            // The source runs the MERGE before testing qty, so a quantity that would break
            // stock_not_negative or NUMBER(10) there fails the whole run instead of rejecting.
            // TODO(migration): [merge_upsert] MongoDB has no CHECK constraint here; this code
            // enforces it. Decide whether to add a schema validator for other writers.
            lockStock(toWarehouse, sku, lockToken);
            Document destination = mongo.findOne(stockQuery(toWarehouse, sku), Document.class, STOCK);
            long credited = (destination == null ? 0 : toLong(destination.get("on_hand")))
                    + (qty == null ? 0 : qty);
            if (credited < 0 || credited > MAX_NUMBER_10) {
                throw new IllegalStateException(
                        "stock.on_hand out of range for request " + requestId + ": " + credited);
            }

            boolean accepted = qty != null && qty > 0 && (maxQty == null || qty <= maxQty);
            boolean sameWarehouse = Objects.equals(toLong(fromWarehouse), toLong(toWarehouse));
            Long onHand = null;
            if (accepted) {
                // FOR UPDATE: write to the source row before reading it.
                boolean found = lockStock(fromWarehouse, sku, lockToken);
                if (sameWarehouse) {
                    // The source reads after the MERGE, so it sees the credit (even a new row).
                    onHand = credited;
                } else if (found) {
                    Document source =
                            mongo.findOne(stockQuery(fromWarehouse, sku), Document.class, STOCK);
                    onHand = toLong(source.get("on_hand"));
                }
                // A missing row is the source's NO_DATA_FOUND.
                accepted = onHand != null && onHand >= qty;
            }

            if (!accepted) {
                mongo.updateFirst(
                        Query.query(Criteria.where("request_id").is(requestId)),
                        new Update().set("status", "REJECTED").set("processed_on", toDate(runDate)),
                        REQUESTS);
                rejected++;
                // As log_error: written and committed now, so it survives a later rollback, and a
                // failure to write it fails the whole run. A retry must not write it twice.
                // TODO(migration): [autonomous_transaction] a row written by an aborted attempt
                // stays, even if the retry finds that request changed and accepts or skips it.
                // Decide whether that is acceptable.
                if (attempt.logged.add(requestId)) {
                    logError(requestId, "rejected: qty " + (qty == null ? "" : qty), runDate);
                }
                continue;
            }

            if (value == null) {
                // stock_ledger.value_change is NOT NULL, so the source fails the whole run.
                throw new IllegalStateException("unit_cost is null for request " + requestId);
            }

            // TODO(migration): [merge_upsert] MERGE is an upsert on (warehouse_id, sku). Without
            // the unique index, concurrent upserts can create duplicate stock rows.
            creditStock(toWarehouse, sku, qty, runDate);

            Query guardedSource = Query.query(Criteria.where("warehouse_id").is(fromWarehouse)
                    .and("sku").is(sku)
                    .and("on_hand").is(onHand));
            UpdateResult debit = mongo.updateFirst(
                    guardedSource,
                    new Update().inc("on_hand", -qty).set("updated_on", toDate(runDate)),
                    STOCK);
            if (debit.getMatchedCount() != 1) {
                throw new IllegalStateException("source stock changed for request " + requestId);
            }

            insertLedger(requestId, fromWarehouse, sku, -qty, value.negate(), runDate);
            insertLedger(requestId, toWarehouse, sku, qty, value, runDate);

            mongo.remove(Query.query(Criteria.where("request_id").is(requestId)), RESERVATIONS);

            mongo.updateFirst(
                    Query.query(Criteria.where("_id").is(request.get("_id"))),
                    new Update().set("status", "DONE").set("processed_on", toDate(runDate)),
                    REQUESTS);

            moved++;
            total = number12_2(total.add(value));
        }

        // TODO(migration): [sequence_identity] run_seq.NEXTVAL is a counters document. Seed it
        // above the current Oracle value, or decide to use ObjectId instead.
        mongo.insert(
                new Document("run_id", nextValue("run_seq"))
                        .append("run_date", toDate(runDate))
                        .append("moved", moved)
                        .append("rejected", rejected)
                        .append("total_value", new Decimal128(total)),
                RUNS);
    }

    /** The FOR UPDATE cursor: locks and reads the pending requests once per run. */
    private List<Document> openCursor(LocalDateTime runDate, ObjectId lockToken, Attempt attempt) {
        if (attempt.cursor != null) {
            return attempt.cursor;
        }
        Date cutoff = toDate(runDate.toLocalDate().plusDays(1).atStartOfDay());
        Criteria pending = Criteria.where("status").is("PENDING").and("requested_on").lt(cutoff);

        // TODO(migration): [row_locking] FOR UPDATE becomes a write to each row before it is read.
        // Readers are unaffected, but other writers get a write conflict instead of waiting.
        mongo.updateMulti(Query.query(pending), new Update().set("lock_token", lockToken), REQUESTS);
        attempt.cursor = mongo.find(
                Query.query(pending).with(Sort.by("requested_on", "request_id")),
                Document.class,
                REQUESTS);
        return attempt.cursor;
    }

    /** Locks a request, only if it still holds the values the cursor read. */
    private boolean lockRequest(Document request, ObjectId lockToken) {
        Criteria unchanged = Criteria.where("_id").is(request.get("_id")).and("status").is("PENDING");
        for (String field : new String[] {
                "from_warehouse", "to_warehouse", "sku", "qty", "unit_cost", "requested_on"}) {
            unchanged = unchanged.and(field).is(request.get(field));
        }
        return mongo.updateFirst(
                        Query.query(unchanged), new Update().set("lock_token", lockToken), REQUESTS)
                .getMatchedCount() == 1;
    }

    private boolean lockStock(Object warehouseId, String sku, ObjectId lockToken) {
        // TODO(migration): [row_locking] the lock is a write of lock_token. Unlike ROLLBACK TO in
        // the source, a rejected request keeps its stock rows locked until the run commits.
        return mongo.updateFirst(
                        stockQuery(warehouseId, sku),
                        new Update().set("lock_token", lockToken),
                        STOCK)
                .getMatchedCount() == 1;
    }

    private void creditStock(Object warehouseId, String sku, long qty, LocalDateTime runDate) {
        try {
            mongo.upsert(
                    stockQuery(warehouseId, sku),
                    new Update().inc("on_hand", qty).set("updated_on", toDate(runDate)),
                    STOCK);
        } catch (DuplicateKeyException e) {
            // Another writer inserted the same new stock row first.
            // TODO(migration): [merge_upsert] the run is retried and succeeds. Oracle's MERGE
            // raises ORA-00001 here and the whole run fails. Decide which is wanted.
            throw new StockInsertConflict(e);
        }
    }

    private static Query stockQuery(Object warehouseId, String sku) {
        return Query.query(Criteria.where("warehouse_id").is(warehouseId).and("sku").is(sku));
    }

    private void insertLedger(Object requestId, Object warehouseId, String sku, long qtyChange,
            BigDecimal valueChange, LocalDateTime runDate) {
        // TODO(migration): [sequence_identity] ledger_seq.NEXTVAL is a counters document. Seed it
        // above the current Oracle value, or decide to use ObjectId instead.
        mongo.insert(
                new Document("ledger_id", nextValue("ledger_seq"))
                        .append("request_id", requestId)
                        .append("warehouse_id", warehouseId)
                        .append("sku", sku)
                        .append("qty_change", qtyChange)
                        .append("value_change", new Decimal128(valueChange))
                        .append("created_on", toDate(runDate)),
                LEDGER);
    }

    private void logError(Object requestId, String message, LocalDateTime runDate) {
        // TODO(migration): [sequence_identity] error_seq.NEXTVAL is a counters document. Seed it
        // above the current Oracle value, or decide to use ObjectId instead.
        Document row = new Document("error_id", nextValue("error_seq"))
                .append("request_id", requestId)
                .append("message", message.substring(0, Math.min(message.length(), 200)))
                .append("logged_on", toDate(runDate));
        outsideTransaction.executeWithoutResult(status -> mongo.insert(row, ERRORS));
    }

    /** Like NEXTVAL, the increment is not undone by a rollback, so gaps are possible. */
    private long nextValue(String sequence) {
        // TODO(migration): [sequence_identity] the counter is advanced outside the transaction to
        // avoid write conflicts between runs. Confirm that gaps and this numbering are acceptable.
        return outsideTransaction.execute(status -> toLong(mongo.findAndModify(
                        Query.query(Criteria.where("_id").is(sequence)),
                        new Update().inc("value", 1L),
                        FindAndModifyOptions.options().returnNew(true).upsert(true),
                        Document.class,
                        COUNTERS)
                .get("value")));
    }

    private static boolean isRetryable(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof StockInsertConflict) {
                return true;
            }
            if (t instanceof MongoException mongoFailure
                    && mongoFailure.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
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

    private static BigDecimal number12_2(BigDecimal value) {
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        if (rounded.abs().compareTo(NUMBER_12_2_LIMIT) >= 0) {
            throw new ArithmeticException("value exceeds NUMBER(12,2): " + rounded);
        }
        return rounded;
    }

    private static Long toLong(Object value) {
        return value == null ? null : toDecimal(value).longValueExact();
    }

    private static BigDecimal toDecimal(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof Decimal128 decimal
                ? decimal.bigDecimalValue()
                : new BigDecimal(value.toString());
    }

    private static Date toDate(LocalDateTime dateTime) {
        // Oracle DATE has no time zone; this assumes migrated dates were stored as UTC.
        return Date.from(dateTime.toInstant(ZoneOffset.UTC));
    }

    private static final class Attempt {
        private List<Document> cursor;
        private final Set<Object> logged = new HashSet<>();
    }

    private static final class StockInsertConflict extends RuntimeException {
        private StockInsertConflict(Throwable cause) {
            super(cause);
        }
    }
}
