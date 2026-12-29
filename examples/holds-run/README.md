# Releasing expired holds: testing caught what static checks passed

Input: [`../release_expired_holds.sql`](../release_expired_holds.sql) and its
[table definitions](../release_expired_holds_schema.sql). The Java was produced by
`/plsql-migrate` and checked by `/plsql-verify`.

## The bug

The first translation **ran with no transaction**. It set
`PROPAGATION_NEVER` to reject a caller's transaction, which also stopped the job
from starting its own. A failed run would have left holds released and stock
moved.

It compiled, had a `TODO` for every decision and passed `check`. Behavior tests
against a real database caught it: 7 of 22 failed
([results](original-translation-test-results.txt)). `check` now rejects that
setting. The original Java was overwritten by the fix and is not kept.

## Results now

| Check | Result |
|---|---|
| `check`: name, transaction setting, TODO markers, compile | pass |
| Behavior tests on MongoDB | 23 of 23 pass |
| Comparison with Oracle | 19 of 21 pass |

## Changes after the skill's translation

1. The job now starts its own transaction.
2. A busy stock row is locked by writing to it before reading, and conflicts are
   retried for up to 30 seconds. This adds a `lock_version` field to stock.

## Where it still differs from Oracle

Both comparison cases are left failing on purpose.

- **`detail` length:** multibyte SKUs can exceed 200 bytes. Oracle fails the run;
  the Java succeeds. It depends on the real column definition.
- **Refund IDs:** a retry uses up a sequence number, leaving a gap.

A row that stays busy for more than 30 seconds also fails the run, where Oracle
would keep waiting.

```bash
./run.sh           # behavior tests (needs a JDK, Maven and Docker)
./compare/run.sh   # comparison with Oracle; exits with a failure (the two above)
```

[`report.md`](report.md) and [`expectations.md`](expectations.md) are from the
skill run. This is one procedure, the same model wrote the code and the tests,
and the table definitions were written for this example.
