> **Later change:** a limited retry was added after this report. Current results
> are in [`README.md`](README.md); the text below describes the run before it.

# Verification report: renew_subscriptions

Results were **compared with a real Oracle database** (gvenzl/oracle-free 23) and MongoDB 7.
Passing tests do not prove the translation correct.

The fix was later copied into `migrated/RenewSubscriptions.java`, which now matches the
verified copy. "Original copy" below means the file before that fix.

## 1. Results

| Suite | Original copy | After fixes |
|---|---|---|
| Tests from expectations (MongoDB) | 18 of 21 pass | 20 of 21 pass |
| Oracle comparison | 9 of 10 pass | 10 of 10 pass |

- Original copy failures: `e5_nullRunDate` (Java wrong), `e17_e18_creditCases` (test wrong), `e22_concurrentWriterMakesJobWait` (open decision).
- Still failing: `e22_concurrentWriterMakesJobWait`. The job aborts with `WriteConflict` where the SQL waits.
- The 10th comparison test, `concurrentWriterDiffers`, **passes because it asserts the difference**: Oracle waits and ends with credit 90, the Java raises. It is not a match.
- The other comparisons matched on subscriptions, account credit, invoices (with IDs), job_runs and sequence use. `created_at` was not compared.
- They include 300 random datasets (174 invoices), and the NULL-referrer, NULL run date, dry run and rollback cases.
- No stand-ins were needed. The schema file was used as is.

Final compile check, on the fixed copy:

```
Class name   : pass
TODO markers : pass
Compile      : pass
This does not check behavior.
```

## 2. Changes to the Java

| What | Why | SQL |
|---|---|---|
| The NULL run date check now comes after `job_run_seq` is drawn | Oracle uses up the sequence number before the NOT NULL insert fails | lines 34-36 |

## 3. Test changes

`e17_e18_creditCases`: the account with credit -5.00 now has `referred_by` 99. With NULL, line 14 selects nothing at all, so the test had misread the SQL.

## 4. Expectations without a full test

- E21 (guarded update matching no row): reachable only through a concurrent change, which in the Java is a write conflict. Only the locking case (E22) is tested.
- E28 (all or nothing at any volume): the 60-second transaction limit was not tested. It depends on your data volume and the open decision.
- E8 time zone: both sides were loaded with the same wall-clock values, so a real load in another zone is untested.
- E19 `created_at`: only checked to be present.

## 5. Open decisions

1. **row_locking:** confirmed difference. Spring reported the conflict as `DataIntegrityViolationException`, although MongoDB labelled it `TransientTransactionError`. A retry should check the error label, not only the Spring exception type.
2. **multi_table_transaction:** one transaction, or a commit per subscription?
3. **sequence_identity:** counters or ObjectId, and the starting values.
4. **savepoint:** the reordered writes matched Oracle here. Confirm that no trigger depends on the original order.
5. **not_in_subquery:** confirmed on Oracle that one NULL referrer stops all renewals. Keep that?
6. **month_arithmetic:** data time zone, time of day in `LAST_DAY`, end-of-month rule.
7. **null_empty_string:** do readers of `job_runs.note` accept null?

## Limits

- The expectations list was written by the author of the translation, so it is not an independent reading of the SQL.
- The data was small and follows the column names the translation assumes. Your real target schema and data load were not tested.

Nothing was committed or pushed.
