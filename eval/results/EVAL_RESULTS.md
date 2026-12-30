# Eval Run Log

A harness that has never been run, or whose last result nobody remembers, is
not evidence that the tool works.

## What's real here, and what's not yet run

- **Registry accuracy is a true regression test, not a probabilistic
  eval** (see `run_eval.py`'s docstring) — it must be 100% every run,
  because the pattern registry is deterministic code, not a model call.
- **The run below is real, not scripted/illustrative** — `--mode scripted`
  here uses an *empty* fake translator (no model findings at all), so
  what's actually being measured is the registry's behavior on 6
  labeled PL/SQL files (9 since the latest run below), which is exactly the part that must be
  deterministic and regression-tested.
- **`--mode live` (a real Claude call) has not been run yet.** That run
  would be the one that actually validates: (a) the generated Java code
  quality, (b) whether the model respects the "don't re-report what the
  registry already found" instruction in practice (tracked here as
  `model_flag_duplicate_rate`), and (c) whether it catches risks no
  rule covers (`job_07` and `job_09`, `bonus_category_caught`). None of that is validated yet — see "Next
  steps."

## Run: 2026-12-29 — registry accuracy, first attempt — FAIL

```
$ python eval/run_eval.py --mode scripted
=== Eval run (scripted mode, 6 cases) ===
Registry accuracy        : 67%  (must be 100% — see docstring)
Decision-flag accuracy   : 83%
Model flag duplicate rate: 0%
Bonus (off-registry) hit : 0/1
REGISTRY MISMATCHES (real bugs, not model variance): ['orders_audit_trg', 'sync_inventory_from_staging']
Decision mismatches: ['sync_inventory_from_staging']
```

**Root cause**, found by debugging the two mismatches directly against
`patterns.py`: `detect_multi_table_write`'s table-extraction regex used a
naive `UPDATE\s+(\w+)` pattern to find the table name in an UPDATE
statement. Two non-DML occurrences of the bare word "UPDATE" fooled it:

- A trigger's timing clause, `AFTER UPDATE OF status ON orders` — not a
  DML statement at all — captured **"OF"** as a bogus table name.
- MERGE's `WHEN MATCHED THEN UPDATE SET col = val` clause (which has no
  table name between UPDATE and SET — it's implicit on the merge target)
  captured **"SET"** as a bogus table name.

Both inflated the distinct-table count past 1, triggering a false
`multi_table_transaction` flag on jobs that don't actually have that
problem — exactly the kind of false positive that erodes trust in a
tool meant to flag *genuine* risk.

**Fix**: anchored the UPDATE branch of the regex to require the actual
`UPDATE <table> SET` shape (`\bUPDATE\s+(\w+)\s+SET\b`), which naturally
excludes both false-positive contexts without needing a special case for
either — see the comment in `patterns.py` and the two regression tests
added directly from this bug (`test_trigger_timing_clause_not_mistaken_for_update_statement`,
`test_merge_update_set_clause_not_mistaken_for_second_table`).

## Run: 2026-12-29 — registry accuracy, after fix — PASS

```
$ python eval/run_eval.py --mode scripted
=== Eval run (scripted mode, 6 cases) ===
Registry accuracy        : 100%  (must be 100% — see docstring)
Decision-flag accuracy   : 100%
Model flag duplicate rate: 0%
Bonus (off-registry) hit : 0/1
```

`model_flag_duplicate_rate` and `bonus_cases_caught` are both
uninformative in this run — the scripted translator used here returns
zero model findings by design, so there's nothing to measure yet on
those two. They'll mean something once a `--mode live` run exists.

## Run: 2026-12-29 — new `number_precision` rule, two new jobs — PASS

```
$ python eval/run_eval.py --mode scripted
=== Eval run (scripted mode, 8 cases) ===
Registry accuracy        : 100%  (must be 100% — see docstring)
Decision-flag accuracy   : 100%
Model flag duplicate rate: 0%
Bonus (off-registry) hit : 0/2
```

Added a registry rule for fixed-scale `NUMBER(p,s)` (ADR-0002), plus
`job_07_daily_settlement` and `job_08_interest_accrual`, labeled before
their first scan. `job_07` also gives `rowid_usage` and
`null_empty_string` their first full-job coverage. As above, the bonus and
duplicate numbers mean nothing without a live model.

Translator changes the same day, checked with a fake client or not at all:
a truncated or empty reply now raises, over-length findings are trimmed,
and the prompt now requires inline TODOs for registry findings that need a
decision. No live run has tested the prompt change.

## Run: 2026-12-29 — six new rules — PASS

```
$ python eval/run_eval.py --mode scripted
=== Eval run (scripted mode, 9 cases) ===
Registry accuracy        : 100%  (must be 100% — see docstring)
Decision-flag accuracy   : 100%
Model flag duplicate rate: 0%
Bonus (off-registry) hit : 0/2
```

Added `savepoint`, `row_locking`, `external_call`, `not_in_subquery`,
`decode_null` and `month_arithmetic` (ADR-0002). Two labels changed on purpose,
decided by reading each job before running: `job_06` now expects
`external_call` and a decision, and `job_07` also expects `savepoint`,
`row_locking` and `external_call`. Because `job_06` is no longer off-registry,
`job_09_swallowed_errors` was added as an off-registry probe.

## Run: 2026-12-30 — table aliases and schema names — PASS

```
$ python eval/run_eval.py --mode scripted
=== Eval run (scripted mode, 10 cases) ===
Registry accuracy        : 100%  (must be 100% — see docstring)
Decision-flag accuracy   : 100%
Model flag duplicate rate: 0%
Bonus (off-registry) hit : 0/2
```

The multi-table check missed writes spelled with a table alias, a schema name or
`DELETE` without `FROM`, and raised an error when the table list was long.
`external_call` matched `schema.table (` after a line break. No earlier labeled
job used these spellings; `job_10` does.

## Next steps

- [ ] Run `python eval/run_eval.py --mode live` with `ANTHROPIC_API_KEY`
      set and record the real numbers here — this is the one that
      actually validates the LLM half of the system (translation
      quality, duplicate-avoidance, off-registry risk detection), not
      just the deterministic registry.
- [ ] Consider whether the off-registry "bonus category"
      check should become a hard pass/fail once there's enough live-run
      history to know what reasonable variance looks like — right now
      it's tracked but not gated on, since a single live run isn't
      enough to distinguish "the model missed something real" from
      "the model made a different reasonable call."
