# ADR-0002: Why these specific categories are in the fixed registry

**Status:** Accepted
**Date:** 2026-12-20

## Context

The registry in `patterns.py` isn't an arbitrary list — each category
corresponds to a specific semantic gap between Oracle/PL-SQL and a
document database where a naive line-by-line translation would compile,
look reasonable, and be silently wrong. This ADR records *why* each one
made the cut, so a future addition to the list gets held to the same bar
rather than the registry slowly accumulating generic "this looks risky"
entries that dilute the signal of the ones that are genuinely structural.

## The categories, and what breaks without the flag

- **`sequence_identity`** — Oracle's `SEQUENCE.NEXTVAL` has no document-
  database equivalent; MongoDB's ObjectId and a counter-collection
  pattern are both valid replacements with *different* operational
  tradeoffs (write contention vs. format compatibility with external
  consumers). Auto-picking one silently breaks any external system
  expecting the old numeric ID format.
- **`autonomous_transaction`** — exists specifically so a write survives
  a caller's rollback (e.g. audit logging). There's no MongoDB
  equivalent; silently dropping this guarantee during translation means
  audit records can now be rolled back along with the operation they were
  meant to survive — the opposite of the original intent.
- **`trigger_body`** — a translated batch job has no trigger-firing
  semantics. Code that's actually trigger logic (detectable via `:NEW`/
  `:OLD` pseudorecords) needs an explicit decision about where this logic
  now lives (application write path, change-stream listener), not a
  literal translation that will never actually fire.
- **`rowid_usage`** — a physical row address with no document-database
  analogue; any logic depending on it for identity or ordering needs a
  real replacement key.
- **`multi_table_transaction`** — Oracle's implicit single-transaction
  scope across multiple DML statements in one procedure is easy to miss
  when translating statement-by-statement; MongoDB requires an *explicit*
  multi-document session to preserve all-or-nothing behavior. Missing
  this doesn't fail loudly — it fails as a partial write during the first
  production incident that hits the failure path. Updated 2026-12-30: table
  aliases, schema names and `DELETE` without `FROM` had been missed, and `check`
  now also requires the Java to run a transaction.
- **`bulk_operation`** (`BULK COLLECT`/`FORALL`) — a naive per-row loop
  translation is both slower and loses the batch's all-or-nothing error
  framing; needs an explicit decision about ordered vs. unordered bulk
  writes and partial-failure handling.
- **`merge_upsert`** — `MERGE`'s `WHEN MATCHED`/`WHEN NOT MATCHED`
  branches must map exactly to the target's upsert match/update/insert
  semantics; a partially or incorrectly translated branch silently
  changes which records get updated vs. inserted, which won't show up
  until the wrong records are affected in production.
- **`null_empty_string`** — Oracle treats `''` as `NULL`; a literal
  translation of `= ''` can silently change which records match in a
  system that doesn't share that quirk.
- **`date_truncation`** — `TRUNC(SYSDATE)` depends on Oracle `DATE`'s
  implicit time component and the session's timezone; a translated
  truncation point can shift without an explicit timezone check.
- **`number_precision`** (added 2026-12-29) — Oracle rounds to the declared
  scale of `NUMBER(p,s)` on every assignment. Java `BigDecimal` and MongoDB
  `Decimal128` don't do that unprompted, and `double` is inexact, so money
  totals can drift with no error. Only declarations with a non-zero scale
  are matched; bare `NUMBER` and `%TYPE`-anchored variables are not detected.
- **`savepoint`**, **`row_locking`** (added 2026-12-29) — MongoDB has no partial
  rollback and no `SELECT ... FOR UPDATE`. A literal translation either loses
  the failed-row isolation or lets two runs process the same rows.
- **`external_call`** (added 2026-12-29) — code in another package may write
  data, commit or raise; a translator that cannot see it can only invent it.
  Matched as a qualified call, so a schema-qualified built-in is also reported,
  and a call without parentheses or a package method named like a collection
  method (`DELETE`, `EXISTS`) is missed.
- **`not_in_subquery`**, **`decode_null`** (added 2026-12-29) — Oracle's NULL
  rules here differ from `$nin` and Java equality, changing which rows match.
- **`month_arithmetic`** (added 2026-12-29) — Oracle's month-end rule differs
  from `java.time`, so dates drift by days with no error.

## What's deliberately NOT in this list

Generic code-smell patterns (long procedures, deeply nested conditionals,
unclear naming) are deliberately excluded — they're real code-quality
concerns, but they're not *semantic* gaps between the two systems, and
including them would dilute this registry's actual purpose (guaranteed
detection of translation-breaking constructs) into a general linter,
which the LLM layer (or a separate, actual linter) is better suited for
anyway.

## Consequences

- Adding a category here is a decision with the same weight as adding a
  new blocking check to a CI pipeline — it should come with the same
  "what specifically breaks without this" justification as the list
  above, not just "this seems worth flagging."
