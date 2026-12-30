# Stock transfers: a transaction that passed `check` and still differed

Input: [`../process_stock_transfers.sql`](../process_stock_transfers.sql) and its
[table definitions](../process_stock_transfers_schema.sql). The job moves stock
between warehouses and uses a savepoint per request, an autonomous error log,
`FOR UPDATE` and table aliases. The Java was produced by following the
`/plsql-migrate` instructions and tested by following `/plsql-verify`, each by a
separate Claude agent.

## The bug

The first translation wrote rejection rows **after** the main transaction ended.
Oracle's `log_error` commits each row immediately. If writing one failed, the
Java had already committed the stock moves, where Oracle rolls the run back.

It passed `check`. Behavior tests against a real database caught it
([first run](original-translation-test-results.txt): 3 of 22 failed, one of them
a mistake in the test).

## Results now

| Check | Result |
|---|---|
| `check`: name, transaction use and setting, TODO markers, compile | pass |
| Behavior tests on MongoDB | 22 of 22 pass |
| Comparison with Oracle | 25 of 31 pass |

The whole run is one transaction, as the job commits once.

## Where it still differs from Oracle

The six comparison cases are left failing on purpose.

| Situation | Java differs by |
|---|---|
| Another session creates the same destination stock row | retrying and succeeding, where Oracle fails the run |
| Another session changes a request while the run is retrying | skipping it; it stays `PENDING` |
| Retries after waiting on a lock | leaving gaps in ledger IDs |
| Run fails on an unexpected error | logging different error text |
| Missing unit cost, or missing run date (2 cases) | using up different sequence numbers |

These were accepted for this sample project. A real job needs its owner to
decide. It also needs the ID counters seeded above Oracle's sequences, and its
largest run has to fit MongoDB's 60-second transaction limit, which was not
tested.

```bash
./run.sh           # behavior tests (needs a JDK, Maven and Docker)
./compare/run.sh   # comparison with Oracle; exits with a failure (the six above)
```

## A second translation

After this bug, guidance on autonomous transactions and savepoints was added to
the skill, and a fresh agent translated the job again. That Java used different
field names, so the names and the type of one argument were adapted by hand in a
temporary copy. The same tests then gave 22 of 22 on MongoDB and 28 of 31
against Oracle; the three differences were the first, second and fourth above.
This is one run, not a measurement of the guidance. That Java is not kept here.

[`report.md`](report.md) and [`expectations.md`](expectations.md) are from the
verification. The expectations were written after reading the Java, not before,
as the skill asks. One model wrote the job, the code and the tests.
