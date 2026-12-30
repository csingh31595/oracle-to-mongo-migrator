# Verification report: process_stock_transfers

Results were compared with a real Oracle (`gvenzl/oracle-free:23-slim-faststart`) and MongoDB 7 replica set, both
temporary. Passing tests do not prove the translation correct.

The Java under test is the copy in `src/main/java/`. The first translation was not kept here; section 2
describes its defect.

## 1. Results

| Suite | Original Java | After the fix |
|---|---|---|
| Behavior tests (MongoDB) | 20 passed, 2 failed (first run: 19 and 3, see section 3) | 22 passed |
| Oracle comparison | 23 passed, 8 failed | 25 passed, 6 failed |

The comparison includes 300 random data sets (37 raised on Oracle, 586 ledger rows, 992 error rows). They matched
both before and after. One run of each suite per version.

### Transaction behavior (after the fix)

- Failures partway through left no data change, on both databases: stock check violation, NULL `unit_cost`, value,
  total and destination overflow, ledger key clash halfway through a move, run row clash at the last insert.
- On MongoDB only: an `Error` thrown mid-run, a failed commit, a lock held past the retry limit.
- A rejected request left no stock change.
- Error rows matched Oracle in every non-concurrent case, except the text of the catch-all row (difference 4).

### Remaining Oracle differences

| # | Test | Oracle | Java | Reason |
|---|---|---|---|---|
| 1 | `r12_destinationRowInsertedByAnotherSession` | ORA-00001, whole run rolls back, one error row | Retries, moves the stock | Open: `merge_upsert` |
| 2 | `r12_requestQtyChangedAfterTheRunStarted` | The other change waits; request 3 is moved with the old qty | Request 3 is skipped, stays `PENDING`, not counted | Open: `row_locking` |
| 3 | `r12_errorRowsVisibleDuringTheRun` | Ledger ids 1-6 | Ledger ids 17-22; all else matches, including what was visible mid-run | Open: `sequence_identity` (each retry uses numbers) |
| 4 | `r9_catchAllErrorRowTextIsSqlerrm` | `ORA-02290: check constraint (COMPARE.STOCK_NOT_NEGATIVE) violated` | `stock.on_hand out of range for request 1: -1` | Open: `autonomous_transaction` (message text) |
| 5 | `r11_sequencesAfterNullCost` | `ledger_seq` used 1 | used 0 | Open: `sequence_identity` |
| 6 | `r11_sequencesAfterNullRunDate` | `run_seq` 1, `error_seq` 1 | 0, 0 (rejected on entry) | Open: `sequence_identity` |

## 2. Change to the Java

One defect, one change: rejection rows are now written when the rejection happens (SQL lines 20-26 and 85), outside
the transaction. Before, they were written after commit or rollback. That meant:

- if writing one failed, the batch was already committed, while Oracle rolls the whole run back (lines 93-97);
- no rows were visible during the run;
- a process crash lost them (read from the code, not tested).

In the code: a `logged` set stops a retried attempt writing a row twice; `writeRejections` and the `Rejection` record
are gone; `logError` inserts through `outsideTransaction`. The `[autonomous_transaction]` TODO now states what is
left to decide. A `[merge_upsert]` TODO was added for difference 1, with no behavior change.

`check` after the fix:

```
Class name   : pass
Transaction  : pass
TODO markers : pass
Compile      : pass
This does not check behavior.
```

Guard. Fingerprints at recording: `38954a5dc93d` (behavior tests), `ab2f8c2c8baf` (after adding the comparison).

```
Baseline fingerprint: ab2f8c2c8baf
1 removal(s) or change(s) since recording.
CHANGED test r10_negativeQtyBreakingStockCheck (src/test/java/ProcessStockTransfersTest.java)
    @@ -3,3 +3,3 @@
     twoGoodRequests();
    -request(9, 1, 3, "A", -1, "1.00");
    +request(9, 1, 4, "A", -1, "1.00");
     assertRolledBack(List.of("3"), "1|2|rejected: qty 500|2026-03-15T10:30");
```

## 3. Test changed

`r10_negativeQtyBreakingStockCheck` misread the SQL. Warehouse 3 holds 3 units by the time request 9 runs, so
adding -1 does not break `CHECK (on_hand >= 0)`. Warehouse 4 has no row, so it does. The assertion is unchanged.

`run.sh` starts `mongod` with `enableTestCommands=1` so tests can make a commit fail.

## 4. Coverage

`expectations.md` was written after the Java and its migration report had been read, not before as the skill asks.

| ID | Status |
|---|---|
| R1-R7 | Tested on both |
| R8 | Tested: negative and largest values. Rounding at half: N/A (integer qty times a 2-place cost) |
| R9 | Tested |
| R10 | Tested |
| R11 | Tested (differences 5 and 6) |
| R12 | Tested: rows changed or locked by another session. Lock held too long: MongoDB only, Oracle waits without limit |
| R13 | Tested |

Not tested:

- A batch near MongoDB's 60-second transaction limit, or large volumes.
- An unknown commit result.
- A retry in which an already logged rejection is then accepted or skipped (its row stays).
- Two runs of the job at the same time.
- Sequence cache behavior, time zones other than the assumed UTC, a non-integer `p_max_qty` (Java takes `Integer`).
- A schema validator: other writers can still make `on_hand` negative.
- The concurrency comparisons compare the stored state, not whether each side raised.

## 5. Open decisions

1. Batch size: one transaction for the whole run, or commits per request.
2. Error text: must the catch-all row carry Oracle-style `SQLERRM` text? Does anything read it?
3. A request changed during the run: skip it (now), or something else.
4. A destination row inserted by someone else: retry and succeed (now), or fail as Oracle does.
5. Sequences: are extra gaps acceptable; seed the counters above Oracle's current values.
6. Retry limit of 30 seconds, after which the run fails where Oracle would wait.
7. An error row written by an aborted attempt stays even if the retry does not reject that request.
8. Data mapping, indexes and `CHECK` constraint: see the `TODO(migration)` comments in the Java.
