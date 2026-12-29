import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Translation of the Oracle procedure renew_subscriptions.
 *
 * Assumes collections named after the tables, fields named after the columns (lower case),
 * money stored as Decimal128, and sequences held in "counters" as {_id: name, value: last used}.
 * The MongoTemplate must be built on the same MongoDatabaseFactory passed here, or its
 * operations will not join the transaction.
 */
public class RenewSubscriptions {

    private static final MathContext ORACLE_NUMBER = new MathContext(40, RoundingMode.HALF_UP);

    /** Pauses double from 100 ms, so the attempts span about 3 seconds. */
    private static final int MAX_ATTEMPTS = 6;

    private final MongoTemplate mongo;
    private final MongoDatabaseFactory factory;
    private final TransactionTemplate transaction;

    public RenewSubscriptions(MongoTemplate mongo, MongoDatabaseFactory factory) {
        this.mongo = mongo;
        this.factory = factory;
        TransactionOptions options = TransactionOptions.builder()
                .readConcern(ReadConcern.SNAPSHOT)
                .writeConcern(WriteConcern.MAJORITY)
                .readPreference(ReadPreference.primary())
                .build();
        this.transaction = new TransactionTemplate(new MongoTransactionManager(factory, options));
    }

    public void run(LocalDateTime runDate) {
        run(runDate, "N");
    }

    /** Only the exact value "Y" is a dry run, as in the source; "y" or null commits. */
    public void run(LocalDateTime runDate, String dryRun) {
        // TODO(migration): [multi_table_transaction] The procedure commits once, so the whole run
        // is one transaction here too. MongoDB aborts a transaction that exceeds
        // transactionLifetimeLimitSeconds (default 60) and large ones strain the cache. Decide:
        // keep all-or-nothing (bounded volume only), or commit per subscription and make the job
        // restartable, which changes what a failed or dry run leaves behind.
        // Filled by the first attempt and reused by retries, like a cursor that stays open.
        AtomicReference<List<Candidate>> cursor = new AtomicReference<>();
        for (int attempt = 1; ; attempt++) {
            try {
                transaction.executeWithoutResult(status -> {
                    renew(runDate, cursor);
                    if ("Y".equals(dryRun)) {
                        status.setRollbackOnly();
                    }
                });
                return;
            } catch (RuntimeException e) {
                // Nothing was committed, so the whole run can safely start again. Sequence
                // numbers drawn by the failed attempt are not reused.
                if (attempt == MAX_ATTEMPTS || !isTransient(e)) {
                    throw e;
                }
                pause(100L << (attempt - 1));
            }
        }
    }

    /** Checks MongoDB's label: Spring can report a write conflict as a non-transient type. */
    private static boolean isTransient(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof MongoException m
                    && m.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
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

    private void renew(LocalDateTime runDate, AtomicReference<List<Candidate>> cursor) {
        // TODO(migration): [sequence_identity] job_run_seq.NEXTVAL is replaced by a counter
        // incremented outside the transaction, so dry and failed runs consume numbers as in Oracle.
        // Decide: counter or ObjectId. The counter must be seeded from the live sequence.
        long runId = nextValue("job_run_seq");
        // After NEXTVAL: in Oracle the NOT NULL insert fails with the number already used.
        Objects.requireNonNull(runDate, "p_run_date: job_runs.run_date is NOT NULL");
        mongo.insert(new Document("run_id", runId)
                .append("run_date", toDate(runDate.truncatedTo(ChronoUnit.DAYS)))
                .append("renewed", 0)
                .append("failed", 0), "job_runs");

        int renewed = 0;
        int failed = 0;
        String note = null;

        if (cursor.get() == null) {
            cursor.set(dueSubscriptions(runDate));
        }
        for (Candidate r : cursor.get()) {
            // TODO(migration): [number_precision] BigDecimal and Decimal128 stand in for NUMBER.
            // Confirm the loaded data stores money as Decimal128, not double or string: a string
            // credit would silently escape the "credit < 0" filter.
            BigDecimal amount = termPrice(r.monthlyPrice(), r.termMonths(), r.priceRate());
            LocalDateTime newEnd = addMonths(r.endDate(), r.termMonths());

            // TODO(migration): [row_locking] SELECT ... FOR UPDATE makes other writers wait. MongoDB
            // takes no lock on a read: a concurrent write raises a write conflict, and run() starts
            // the whole run again with the same list of due subscriptions, so one whose end_date was
            // changed fails the guarded update below and is skipped, as in Oracle. A writer that
            // stays busy through every attempt still fails the run.
            Document account = mongo.findOne(
                    Query.query(Criteria.where("account_id").is(r.accountId())), Document.class, "accounts");

            // TODO(migration): [savepoint] MongoDB has no savepoints. Both paths that rolled back to
            // before_sub are handled by writing nothing until they are ruled out: the missing
            // account is checked first and the guarded subscription update runs before the account
            // update. Confirm that nothing (e.g. a trigger) depended on the original write order.
            if (account == null) {
                failed++;
                note = append(note, r.subId());
                continue;
            }

            BigDecimal credit = decimalOrZero(account.get("credit"));
            BigDecimal used = credit.min(amount).max(BigDecimal.ZERO);

            long matched = mongo.updateFirst(
                    Query.query(Criteria.where("sub_id").is(r.subId())
                            .and("end_date").is(toDate(r.endDate()))),
                    Update.update("end_date", toDate(newEnd)),
                    "subscriptions").getMatchedCount();
            if (matched == 0) {
                continue;
            }

            // Written even when nothing is used: the source turns a NULL credit into 0.
            mongo.updateFirst(
                    Query.query(Criteria.where("account_id").is(r.accountId())),
                    Update.update("credit", new Decimal128(number12x2(credit.subtract(used)))),
                    "accounts");

            BigDecimal due = amount.subtract(used);
            if (due.signum() > 0) {
                // TODO(migration): [sequence_identity] invoice_seq.NEXTVAL: same decision as above.
                // Invoice numbers may be visible to customers or finance; confirm that gaps and the
                // starting value are acceptable.
                mongo.insert(new Document("invoice_id", nextValue("invoice_seq"))
                        .append("sub_id", r.subId())
                        .append("account_id", r.accountId())
                        .append("amount", new Decimal128(number12x2(due)))
                        .append("due_date", toDate(runDate.plusDays(14)))
                        // SYSTIMESTAMP: now the application clock, to the millisecond.
                        .append("created_at", Date.from(Instant.now())), "invoices");
            }
            renewed++;
        }

        // Compares against the untruncated run date; a NULL auto_renew is not expired.
        mongo.updateMulti(
                Query.query(Criteria.where("status").is("ACTIVE")
                        .and("auto_renew").is("N")
                        .and("end_date").lt(toDate(runDate))),
                Update.update("status", "EXPIRED"),
                "subscriptions");

        // TODO(migration): [null_empty_string] Oracle stores the initial '' note as NULL, so a run
        // with no failures writes an explicit null. Confirm readers do not expect "" or no field.
        mongo.updateFirst(
                Query.query(Criteria.where("run_id").is(runId)),
                new Update().set("renewed", renewed).set("failed", failed).set("note", note),
                "job_runs");
    }

    private record Candidate(Object subId, Object accountId, LocalDateTime endDate,
            BigDecimal priceRate, int termMonths, BigDecimal monthlyPrice) {
    }

    /** The c_due cursor, read in full before any change, as an Oracle cursor sees it. */
    private List<Candidate> dueSubscriptions(LocalDateTime runDate) {
        // TODO(migration): [not_in_subquery] In Oracle, one NULL referred_by among accounts with
        // credit < 0 makes NOT IN true for no row, so nothing is renewed. That is reproduced here.
        // It is probably a bug: decide whether to keep it or to ignore NULL referrers.
        List<Object> blocked = new ArrayList<>();
        for (Document a : mongo.find(
                Query.query(Criteria.where("credit").lt(0)), Document.class, "accounts")) {
            blocked.add(a.get("referred_by"));
        }
        if (blocked.contains(null)) {
            return List.of();
        }

        Map<Object, Document> plans = new HashMap<>();
        for (Document p : mongo.findAll(Document.class, "plans")) {
            plans.put(p.get("plan_code"), p);
        }

        // TODO(migration): [month_arithmetic] LAST_DAY keeps p_run_date's time of day, so a
        // subscription ending later on the month's last day is excluded. DATE values are read as
        // UTC wall-clock time. Confirm the time zone used when the data was loaded.
        LocalDateTime cutoff = runDate.with(TemporalAdjusters.lastDayOfMonth());
        Query due = Query.query(Criteria.where("status").is("ACTIVE")
                        .and("auto_renew").ne("N")
                        .and("end_date").lte(toDate(cutoff))
                        .and("account_id").nin(blocked))
                .with(Sort.by("account_id", "end_date", "sub_id"));

        List<Candidate> candidates = new ArrayList<>();
        for (Document s : mongo.find(due, Document.class, "subscriptions")) {
            Document plan = plans.get(s.get("plan_code"));
            if (plan == null) {
                continue; // inner join
            }
            candidates.add(new Candidate(
                    s.get("sub_id"),
                    s.get("account_id"),
                    LocalDateTime.ofInstant(s.getDate("end_date").toInstant(), ZoneOffset.UTC),
                    priceRate(s.getString("discount_type")),
                    decimalOrZero(plan.get("term_months")).intValueExact(),
                    decimalOrZero(plan.get("monthly_price"))));
        }
        return candidates;
    }

    /** DECODE: NULL and unknown discount types pay full price. */
    private static BigDecimal priceRate(String discountType) {
        if ("LOYAL".equals(discountType)) {
            return new BigDecimal("0.9");
        }
        if ("STAFF".equals(discountType)) {
            return new BigDecimal("0.5");
        }
        return BigDecimal.ONE;
    }

    private static BigDecimal termPrice(BigDecimal monthly, int months, BigDecimal rate) {
        BigDecimal gross = monthly.multiply(BigDecimal.valueOf(months));
        BigDecimal freeMonths = BigDecimal.valueOf(months / 12)
                .multiply(monthly)
                .divide(BigDecimal.valueOf(3), ORACLE_NUMBER);
        return number12x2(gross.multiply(rate).subtract(freeMonths));
    }

    /** Oracle ADD_MONTHS: the last day of a month maps to the last day of the target month. */
    private static LocalDateTime addMonths(LocalDateTime from, int months) {
        // TODO(migration): [month_arithmetic] ADD_MONTHS is reproduced, including end-of-month
        // stickiness (28 Feb + 1 month = 31 Mar), which plusMonths alone does not do. Confirm this
        // is the billing rule you want.
        LocalDate date = from.toLocalDate();
        LocalDate result = date.plusMonths(months);
        if (date.getDayOfMonth() == date.lengthOfMonth()) {
            result = result.withDayOfMonth(result.lengthOfMonth());
        }
        return result.atTime(from.toLocalTime());
    }

    /** NUMBER(12,2): round half up, and fail on overflow as Oracle would. */
    private static BigDecimal number12x2(BigDecimal value) {
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        if (rounded.precision() > 12) {
            throw new ArithmeticException("value exceeds NUMBER(12,2): " + rounded);
        }
        return rounded;
    }

    private static BigDecimal decimalOrZero(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof Decimal128 decimal) {
            return decimal.bigDecimalValue();
        }
        return new BigDecimal(value.toString());
    }

    /** SUBSTR(note || sub_id || ';', 1, 400). */
    private static String append(String note, Object subId) {
        String joined = (note == null ? "" : note) + subId + ";";
        return joined.substring(0, Math.min(joined.length(), 400));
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
}
