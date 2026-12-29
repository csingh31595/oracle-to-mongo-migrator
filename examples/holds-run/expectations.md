# Expected behavior of release_expired_holds (from the SQL)

Line numbers refer to `examples/release_expired_holds.sql`. The same session wrote the Java earlier,
so this list is not independent of it.

| # | Expectation | SQL | Open decision |
|---|---|---|---|
| E1 | Only holds with status exactly `HELD` and `expires_at < p_as_of` (time included) are processed | 8-9 | |
| E2 | Holds are processed by `expires_at`, then `hold_id`; this decides who gets scarce stock and the `detail` order | 10, 31, 53 | |
| E3 | A released hold becomes `EXPIRED`; its quantity moves from `reserved` to `available` | 24, 35-38 | |
| E4 | `reserved < quantity` skips the hold; `reserved = quantity` releases it | 31-33 | |
| E5 | A missing stock row skips the hold | 26-29, 50 | |
| E6 | A skipped hold stays `HELD`, with no stock change or refund; `skipped` counts it; `sku,` is appended to `detail`, cut to 200 | 50-53 | savepoint |
| E7 | Refund = `deposit * (1 - fee)` rounded half up to 2 places; inserted only if > 0 | 16, 40-46 | number_precision |
| E8 | NULL deposit or NULL fee: released, no refund | 40, 42 | |
| E9 | Omitted fee rate is 0.1 | 3 | |
| E10 | `created_on` = `ADD_MONTHS(TRUNC(p_as_of), 1)`, month end maps to month end | 45 | month_arithmetic |
| E11 | One `release_log` row per successful run, `run_on = p_as_of` with time, `detail` NULL if nothing skipped | 57-58 | null_empty_string |
| E12 | NULL `p_as_of`: no holds selected, then the log insert fails (NOT NULL); the sequence number is used | 9, 57-58 | |
| E13 | Any other error (refund over NUMBER(10,2), stock over NUMBER(8)) leaves nothing changed | 16, 35-37, 50 | multi_table_transaction |
| E14 | `refund_seq` is used once per inserted refund; `release_log_seq` once per run; neither is rolled back | 44, 58 | sequence_identity |
| E15 | A hold locked by another session is left out and not counted | 11 | row_locking |
| E16 | A hold changed by another session before the job reaches it is left out and not counted. Corrected: first written as "all holds are locked at cursor open", which Oracle showed to be wrong | 11, 21 | row_locking |
| E17 | A locked stock row is waited for, however long, and its latest value is used | 26-29 | row_locking |
| E18 | A second run releases only what is still `HELD`; no double refunds | 8, 24 | |

## Required cases

| ID | Case | How it applies |
|---|---|---|
| R1 | No matching rows | E11 with zero counts |
| R2 | Several rows | E2, E3 |
| R3 | NULL parameters | E12, E8 |
| R4 | NULL nullable columns | `holds.deposit` is the only nullable column read (E8) |
| R5 | Boundaries | `expires_at` (E1), `reserved` vs `quantity` (E4), refund vs 0 (E7) |
| R6 | Branches | E4, E5, E7. No `DECODE` or `CASE` |
| R7 | Dates | E10 |
| R8 | Rounding, negatives, largest | E7, E13 |
| R9 | Handlers and uncaught error | E4, E5, E13 |
| R10 | Commit, rollback, savepoint | E6, E13 |
| R11 | Sequences | E14 |
| R12 | Concurrent sessions | E15, E16, E17 |
| R13 | Run twice | E18 |
