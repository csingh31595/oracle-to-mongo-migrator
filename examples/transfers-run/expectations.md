# Expected behavior: process_stock_transfers

Taken from `examples/process_stock_transfers.sql` (line numbers below) and its `_schema.sql`.
Note: the Java and its migration report had already been read when this was written (the verifier read them
while setting up), so this list is not blind to the translation.

## Behavior

| ID | Expectation | SQL line |
|---|---|---|
| E1 | Selects `PENDING` requests with `requested_on < TRUNC(run_date)+1`, ordered by date then id, locked | 5-11 |
| E2 | `value = qty * unit_cost` (NUMBER(12,2)); NULL if either is NULL; overflow fails the whole run | 15, 31 |
| E3 | MERGE credits the destination (creating the row) before any check; a result below 0 or above NUMBER(10) fails the whole run, even for a request that would be rejected | 34-41, schema |
| E4 | Rejected if `qty` is NULL, `<= 0` or `> p_max_qty`; NULL `p_max_qty` means no upper limit; omitted means 100 | 3, 43 |
| E5 | Rejected if the source row is missing (NO_DATA_FOUND) or `on_hand < qty`; the same warehouse is read after the credit | 47-54 |
| E6 | Accepted: source debited, two ledger rows (source negative), reservations of the request deleted, request `DONE` | 56-74 |
| E7 | Rejected: the request's data writes are undone, request `REJECTED`, counted | 79-84 |
| E8 | Each rejection adds an error row `rejected: qty <qty>`, committed at once (visible during the run, kept after a later failure) | 20-26, 85 |
| E9 | One `transfer_runs` row with moved, rejected and total value of accepted requests | 89-90 |
| E10 | Any other error: everything except committed error rows is rolled back; one row with NULL `request_id` and SQLERRM is committed; the error is raised | 93-97 |
| E11 | A failure inside `log_error` while logging a rejection is such an error: the whole batch rolls back | 85, 93-97 |
| E12 | Sequence numbers are used at each NEXTVAL and never returned | 24, 63, 68, 90 |
| E13 | A row another session holds is waited for, then the new value is used | 11, 34, 50 |

Open decisions: SQLERRM text, sequence gaps and numbering, waiting versus retrying, batch size.

## Required cases

| ID | Case here |
|---|---|
| R1 | No pending rows: only a run row with zeros |
| R2 | Several accepted and rejected requests in one run |
| R3 | NULL `p_run_date`: nothing written, raises (run row and error row both need the date; lines 89, 24); run_seq and error_seq each used once. NULL `p_max_qty`: E4 |
| R4 | NULL `qty` (rejected), NULL `unit_cost` (valid request fails the run at the ledger insert; rejected request is simply rejected). `processed_on`, `updated_on` are not read |
| R5 | `requested_on` at 23:59:59 on the run date and 00:00 next day; status other than PENDING; qty 0, 1, max, max+1; on_hand qty-1, qty, qty+1 |
| R6 | Matched and not-matched MERGE; each rejection reason. No DECODE or CASE |
| R7 | Month end, 29 February, run date with a time of day (kept in `updated_on`, `created_on`, `logged_on`) |
| R8 | Rounding at half: N/A, integer qty times a 2-place cost never needs rounding. Negative amounts (negative unit_cost) and largest values |
| R9 | `e_rejected`, NO_DATA_FOUND, WHEN OTHERS; the unhandled error is the failure of `log_error` inside WHEN OTHERS (NULL run date) |
| R10 | Commit, ROLLBACK TO, ROLLBACK: failures early, mid-request, at the last insert and at commit leave no data change |
| R11 | Sequence use after success, rejection and failure |
| R12 | Another session changes, then locks, a request, a source row, or inserts a new destination row; holds a lock too long (Java only) |
| R13 | Second run on the same data moves nothing |
