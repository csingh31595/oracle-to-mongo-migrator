> **Later change (supersedes the stock-lock results below).** The stock document
> is now written before it is read, and conflicts are retried for up to 30
> seconds instead of 5 attempts. This adds a `lock_version` field to stock.
> Behavior tests: 23 of 23 pass. Oracle comparison: 19 of 21 pass. The two
> failures are the `detail` length in bytes (open decision) and a refund ID gap
> after a retry. The test hook for a mid-run hold change moved from `findOne` to
> `findAndModify`; no assertion changed.

# Verification: release_expired_holds

**The first version of `migrated/ReleaseExpiredHolds.java` ran with no transaction.** It has since been replaced by the fixed copy in
`migrated/verify-ReleaseExpiredHolds/src/main/java/ReleaseExpiredHolds.java`.

Results were compared with Oracle (23 Free, in a temporary container). Passing tests do not prove
the translation correct. The same session wrote the Java, the expectations and the tests.

## 1. Results

| Run | Passed | Failed |
|---|---|---|
| Unit tests, original copy | 15 of 22 | 7 |
| Unit tests, after fixes | 21 of 23 | 2 |
| Oracle comparison, fixed copy | 17 of 21 | 4 |

The comparison was not run on the original copy. `check` on the fixed copy:

```
Class name   : pass
TODO markers : pass
Compile      : pass
This does not check behavior.
```

### Remaining differences from Oracle

| Test | Oracle | Java | Cause |
|---|---|---|---|
| Stock locked for 5 s | Waits, releases the hold | Gives up after 5 attempts, run fails | Retry limit (row_locking) |
| Locked stock, `reserved` rises on commit | Reads the new value, releases | Reads the old snapshot, counts it as skipped | row_locking |
| Multibyte SKUs, `detail` over 200 bytes but under 200 characters | ORA-06502, whole run fails | Succeeds | Byte-sized `VARCHAR2(200)` in the schema |
| Hold changed during the run (comparison only) | `refund_id` 1 | Same rows, but `refund_id` 2 | The restart uses an extra sequence number (sequence_identity) |

The first two also fail in the unit tests.

## 2. Changes to the Java

| Change | Why | SQL |
|---|---|---|
| Removed `PROPAGATION_NEVER`; an explicit check now rejects a caller's transaction | `PROPAGATION_NEVER` ran the whole job without a transaction: a failed run left holds released and stock moved, locked holds were not skipped, and a stock lock ended in an error | 22, 51, 60 |
| Corrected the `row_locking` comment on the hold claim | It said Oracle locks all holds when the cursor opens. Oracle did not | 11 |

`check` passed on the broken version: it verifies the class name, TODO markers and compilation only.

## 3. Changes to tests

- **Month-end test:** holds expired on 2026-03-01, after some of the `p_as_of` dates, so nothing qualified (line 9). Each hold now expires the day before `p_as_of`.
- **Hold changed during the run:** I had expected it to be released. Oracle left it `HELD` (the other session committed without blocking). The test and expectation E16 now say so.
- **Added:** a call inside a caller's transaction is rejected.

## 4. Not tested

- A run longer than `transactionLifetimeLimitSeconds`, or a large volume.
- An unknown commit result, or a network error during the run.
- Extra sequence numbers from retries are checked only in one comparison case.

| ID | Case | Status |
|---|---|---|
| R1 | No matching rows | Tested |
| R2 | Several rows | Tested |
| R3 | NULL parameters | Tested, both |
| R4 | NULL nullable columns | Tested (`deposit`, the only one read) |
| R5 | Boundaries | Tested |
| R6 | Branches | Tested. No `DECODE` or `CASE` |
| R7 | Dates | Tested |
| R8 | Rounding, negatives, largest | Tested |
| R9 | Handlers and uncaught error | Tested |
| R10 | Commit, rollback, savepoint | Tested |
| R11 | Sequences | Tested |
| R12 | Concurrent sessions | Tested, differences above |
| R13 | Run twice | Tested |

Stand-ins: none. The tables come from `examples/release_expired_holds_schema.sql`.

## 5. Open decisions

1. **Stock locks:** should the Java wait like Oracle (write to the stock document before reading it, with a time-based retry limit), or keep the five-attempt limit and stale-read behavior?
2. **`detail` limit:** is the real column byte-sized? If so, should Java fail like Oracle, or is succeeding acceptable?
3. **IDs:** are extra gaps from retries acceptable?
4. **Still open from the migration:** transaction size, the savepoint replacement, counters or ObjectId, caller transactions, month-end rule, time zone, `Decimal128` money, null `detail`.
