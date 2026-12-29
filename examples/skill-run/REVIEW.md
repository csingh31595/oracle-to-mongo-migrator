# Review of one `/plsql-migrate` run (2026-12-29)

Input: [`../settle_daily_orders.sql`](../settle_daily_orders.sql).
Output, unedited: [`SettleDailyOrdersJob.java`](SettleDailyOrdersJob.java).

This came from the Claude Code skill, not from the `migrate` command or the
eval harness. It is one run on one procedure, so it is not a measure of
quality. The session could read the repo, including the sample and its labels.

## Checked

- **Compiles** with release 17, spring-data-mongodb 4.4.0 and
  mongodb-driver-sync 5.2.1.
- **Behavior** was tested afterwards; see the two sections at the end.
- The scan reported 12 risks, 6 needing a decision. Every category needing a
  decision has a `TODO(migration)` in the file.

## Risks the scan had no rule for at the time

| Risk | Handling in the output |
|---|---|
| Logic hidden in `fee_pkg` | Left as an interface with a TODO |
| Per-order `SAVEPOINT` | Aborts the transaction and replays it without the failed order |
| `FOR UPDATE SKIP LOCKED` | Claims each order by status; conflicts now fail the run |
| Rollback after more than 10 failures | Settlements roll back, error log is kept |
| Money rounding | Scale and precision set explicitly (the scan flags the declarations) |

It also noticed that `coupon_code = ''` is never true in Oracle, and kept that
behavior.

## Problems found on review

- `ids.next("settlement_seq")` is called inside the transaction, although the
  file's own TODO says a counter must be incremented outside it.
- That call has no TODO on its line; the note sits on the `IdSource` interface.
- The whole job is one transaction, limited to 60 seconds by default. The file
  flags this, but it needs a decision before real volumes.

## Tests against MongoDB

[`../verify-settlement/`](../verify-settlement) holds a copy of the output with
the first two problems fixed, and five tests that run it on a single-node
MongoDB 7 replica set (`./run.sh`).

| Test | Original output | Fixed copy |
|---|---|---|
| Settles orders, with Oracle-style rounding | pass | pass |
| Picks only the region, from yesterday on | pass | pass |
| Undoes and logs one failed order | pass | pass |
| More than 10 failures rolls back all but the error log | pass | pass |
| Settlement IDs are not rolled back | **fail** | pass |

The expected values in these tests come from reading the PL/SQL. Large volumes
and the 60-second transaction limit are not tested.

## Comparison with Oracle

[`../compare-settlement/`](../compare-settlement) runs the unmodified procedure on
Oracle Database Free 23 and the fixed Java on MongoDB 7 with the same rows. It
compares order statuses, net amounts, balances, which orders were logged as
failed, and whether the run raised an error.

- **Same result in 10 scenarios:** rounding, existing balances, the region, status
  and date filters, a NULL region, coupons, one failed order, 10 failures, 11
  failures, an order locked by another session, and a balance another session is
  writing.
- **One known difference, asserted as such:** with a NULL `total_amount`, Oracle
  settles the order (the test tables allow NULL) and the Java logs a failure.
  This is one of the open TODOs.
- **A deliberate rounding error** in a scratch copy made 6 scenarios fail, so the
  comparison can detect differences.

**Concurrency change (added later to the fixed copy):** the original output
failed the whole run on any write conflict. A conflict on an order claim now
leaves that order out, as `SKIP LOCKED` does, and other conflicts retry the run,
up to 6 attempts over about 3 seconds. What still differs: a writer that stays
busy elsewhere fails the run where Oracle would wait; an order edited after the
run starts is skipped, where Oracle would have locked it first; retries leave
gaps in sequence numbers.

Limits: generated IDs, timestamps and error text are not compared, so this does
not catch the sequence ID bug above. `fee_pkg` and the table definitions are
stand-ins, because the real ones are not available.
