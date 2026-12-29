# Expected behavior of renew_subscriptions

Derived from `examples/renew_subscriptions.sql` (line numbers) and its schema file.
Note: the author of this list also wrote the translation, so it is not an independent reading.
`[open]` marks a point that depends on an open decision.

## Run record and parameters
- E1 (34-36) One job_runs row per run: run_id from job_run_seq, run_date = date without time, renewed 0, failed 0.
- E2 (3, 89-93) Dry run only when p_dry_run is exactly 'Y'. Omitted, 'N', 'y' or NULL commit.
- E3 (89-90) A dry run leaves no data change at all.
- E4 (35, 68) Sequence values are consumed by dry and failed runs.
- E5 (35, schema) A NULL p_run_date raises; nothing is written; the job_run_seq value is consumed.

## Selection (6-15)
- E6 Only status 'ACTIVE'.
- E7 auto_renew 'N' is excluded; NULL counts as 'Y'; other values are included.
- E8 end_date <= LAST_DAY(p_run_date), which keeps p_run_date's time of day. [open: time zone]
- E9 A subscription whose plan does not exist is not selected (inner join).
- E10 Accounts that referred an account with negative credit are excluded. The negative account itself is not.
- E11 If any negative-credit account has NULL referred_by, nothing is selected. [open: probably a bug]
- E12 Order is account_id, end_date, sub_id; it decides who gets the credit and the invoice numbers.

## Price (7, 28-32, 41)
- E13 LOYAL 0.9, STAFF 0.5, NULL or any other value 1.
- E14 amount = ROUND(monthly * months * rate - TRUNC(months/12) * monthly / 3, 2), half away from zero.

## New end date (42)
- E15 ADD_MONTHS: a month-end date goes to month end; a day past the target month's end is clamped; time is kept.

## Credit and invoice (44-70)
- E16 No account row: nothing changes for that subscription, failed + 1, "sub_id;" added to note.
- E17 NULL credit counts as 0 and is stored as 0.
- E18 used = max(min(credit, amount), 0); credit is reduced by used. Negative credit stays unchanged.
- E19 An invoice for amount - used only when positive: due_date = p_run_date + 14 (time kept), created_at now.
- E20 A later subscription of the same account sees the reduced credit.
- E21 (58-64) If the guarded end_date update matches no row, that subscription's credit change is undone and it is not counted. Only reachable through a concurrent change. [open: locking]
- E22 (45-48) The account row is locked; a concurrent writer makes the job wait, then the job uses the new value. [open: row_locking]

## Note and counters (26, 72, 76-77, 86-87)
- E23 note is NULL when nothing failed. [open: null_empty_string]
- E24 note is truncated to 400 characters; failed keeps the full count.
- E25 renewed and failed are stored on the run row.

## Expiry (81-84)
- E26 After the loop, ACTIVE rows with auto_renew = 'N' and end_date < p_run_date (not truncated) become EXPIRED. NULL auto_renew is not expired.

## Transaction
- E27 (73-78) Only the missing account is handled. Any other error rolls back the whole run and reaches the caller.
- E28 (89-93) The run is all or nothing for any volume. [open: multi_table_transaction]
