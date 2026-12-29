# Subscription renewal: one skill run, translated and verified

Input: [`../renew_subscriptions.sql`](../renew_subscriptions.sql) and its
[table definitions](../renew_subscriptions_schema.sql). The Java was produced by
`/plsql-migrate` and checked by `/plsql-verify`.

| Check | Result |
|---|---|
| `check`: class name, TODO markers, compile | pass |
| Behavior tests on MongoDB | 22 of 22 pass |
| Comparison with Oracle | 11 of 11 pass |

**Changes made after the skill's translation:**

1. Verification found that with a NULL run date, Oracle uses up a sequence
   number before the insert fails, and the translation did not. Fixed.
2. A write conflict cancelled the whole run, where Oracle waits for the other
   writer. The run is now retried, up to 6 attempts over about 3 seconds. Retries
   reuse the first attempt's list of due subscriptions, like a cursor, so one
   whose `end_date` changed is skipped as in Oracle.

**Where it still differs from Oracle:**

- A writer that stays busy through every attempt fails the run, with nothing
  committed. Oracle would keep waiting.
- Each retried attempt uses new sequence numbers, leaving gaps.

Details are in [`report.md`](report.md) and
[`expectations.md`](expectations.md). The report's paths under `migrated/` refer
to where the run happened. This run predates the required cases now listed in the
`/plsql-verify` skill.

```bash
./run.sh           # behavior tests (needs a JDK, Maven and Docker)
./compare/run.sh   # comparison with Oracle (also needs the Oracle image, about 6 GB)
```

This is one procedure, and the same model wrote the code and the tests. The table
definitions were written for this example.
