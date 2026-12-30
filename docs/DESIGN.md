# Design

## Problem

Moving a batch job from Oracle to MongoDB is not a syntax translation. Most
statements convert directly. The risk is in a few structural differences
(implicit transaction scope, sequences, triggers, rounding) that cause no
compile error and may not show up until an edge case reaches production.

## Priorities

In order:

1. **Do not miss a known risk.** A fixed set of rules checks for them without a
   model ([ADR-0001](adr/0001-hybrid-deterministic-and-llm-flagging.md),
   [ADR-0002](adr/0002-known-risk-categories.md)).
2. **Do not present a guess as a translation.** Every open decision is marked in
   the code and in a report ([ADR-0003](adr/0003-flag-dont-guess.md)).
3. **Measure the two halves separately.** A regression check for the rules, an
   evaluation for the model
   ([ADR-0004](adr/0004-eval-separates-regression-from-probabilistic.md)).
4. **Keep a person in the loop** for all generated code
   ([ADR-0005](adr/0005-human-signoff-required-no-auto-merge.md)).

## Components

| Part | Job |
|---|---|
| `patterns.py` | The risk rules, plus the check for writes to several tables |
| `translator.py` | Runs the scan, calls Claude, rejects incomplete replies |
| `check.py` | Fails a translation on file name, transaction use or setting, missing `TODO` or compile error |
| `guard.py` | Lists tests removed or changed since they were recorded |
| `cli.py` | `scan`, `check`, `guard` and `migrate` |
| `.claude/skills/plsql-migrate/` | The same flow inside Claude Code, without an API key |
| `.claude/skills/plsql-verify/` | Tests a translation on MongoDB, fixes failures in a copy and compares it with Oracle |
| `eval/` | Labeled jobs and the scoring harness |

## Two ways to translate

| | `migrate` command | `/plsql-migrate` skill |
|---|---|---|
| Needs | Anthropic API key | Signed-in Claude Code |
| Findings | Structured, validated | Written report |
| Incomplete reply | Raises an error | Depends on the person noticing |
| Evaluated by the harness | Yes, in `--mode live` | No |
| Runs `check` on its output | No, run it yourself | Yes, as an instruction |
| Rules enforced by | Code and prompt | Written instructions |

Both run the same scan first. The skill makes the tool usable without a key, at
the cost of weaker guarantees.

## Checking the output

A translation that compiles can still be wrong, so checking is layered:

1. `check` rejects what can be seen without running: file name, no transaction
   for a multi-table job or an unsafe setting, missing `TODO` and compile errors.
2. `/plsql-verify` writes tests from the SQL, including a fixed list of cases,
   and runs them on MongoDB.
3. It runs the original PL/SQL on Oracle and the Java on MongoDB with the same
   rows and compares the results.
4. `guard` lists tests removed or changed after they were recorded.

The first and last are code. The two in between are written by the model.

## Tradeoffs

- **Text matching, not parsing.** The rules are short and easy to test, but they
  can match inside comments and miss unusual forms. A parser would be the next
  step once that matters.
- **One translation call per job.** Simple, but very large procedures may exceed
  the output limit. The run then fails rather than returning part of the code.
- **The model may still be wrong.** A `TODO` marks what it knows is open. It says
  nothing about mistakes it did not notice. One translation
  [ran with no transaction](../examples/holds-run/README.md) yet compiled and
  passed `check`. Only behavior tests caught it. Another
  [wrote its error log after the commit](../examples/transfers-run/README.md).
- **One transaction by default.** It matches Oracle for a job that commits once,
  but MongoDB limits how long it can run (60 seconds by default). Committing in
  batches avoids the limit and gives up all-or-nothing, so it is left to a
  person.

## At larger scale

- **Project-specific rules.** A real migration has its own risky packages and
  naming conventions. The rules should be loadable configuration.
- **Live evaluation history.** No API run is recorded yet, so translation quality
  and the model's own findings are unmeasured.
- **Tests for the output.** The eval harness does not compile or run generated
  Java. [`verify-settlement`](../examples/verify-settlement) tests behavior and
  [`compare-settlement`](../examples/compare-settlement) compares a job with
  Oracle, but each new job needs its own scenarios.
- **Data model design.** Embedding or referencing matters as much as the risks
  flagged here, and no rule covers it.

## Rolling it out to a team

1. Start on jobs that were already migrated by hand, and compare the findings
   with what people had to handle.
2. Give someone ownership of the rules, so missed risks get added.
3. Treat open decisions as blocking: a job is not done until they are resolved.
4. Review rule and prompt changes like any production change, with tests or an
   evaluation run attached.
