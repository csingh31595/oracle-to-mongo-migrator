# Oracle to MongoDB Migration Assistant

Two Claude Code skills, one to translate a PL/SQL batch job and one to test the
result.

**Contents:** [Purpose](#purpose) · [How it works](#how-it-works) ·
[What you need](#what-you-need) · [Run it](#run-it) ·
[What the scan finds](#what-the-scan-finds) · [Commands](#commands) ·
[Results so far](#results-so-far) · [Limitations](#limitations) ·
[Design decisions](#design-decisions) · [Test the tool](#test-the-tool) ·
[Scope and next steps](#scope-and-next-steps) · [Project layout](#project-layout)

## Purpose

This project helps move Oracle PL/SQL batch jobs to Java, Spring and MongoDB. It
translates a job, flags the decisions a person has to make, and tests the result
against the original running on Oracle.

Translating most SQL is straightforward. The hard part is that code can compile
and look right while behaving differently:

| What goes wrong | Risk | How this tool handles it |
|---|---|---|
| A known risk is overlooked | Behavior changes with no error | Fixed rules scan the source every time, without a model |
| The model picks an answer to an open question | A guess reaches production | `TODO(migration)` in the code and a finding in the report |
| The code compiles but behaves differently | Wrong data, found late | Tests on real databases, compared with Oracle |
| The model checks its own work | A mistake passes | `check` tests the output mechanically |
| A failing test is quietly weakened | "All tests pass" means nothing | `guard` lists removed and changed tests |

The tool does not decide business questions, and it never commits or merges code.

## How it works

```mermaid
flowchart TD
    SQL[PL/SQL file] --> M["/plsql-migrate"]
    M --> J[Java + report<br/>migrated/]
    J --> V["/plsql-verify"]
    SQL --> V
    V --> R[Fixed copy + report<br/>migrated/verify-JobName/]
    R --> H[You resolve the open decisions]
```

### 1. `/plsql-migrate`: translate

1. **Scans** the SQL with fixed rules. No model is involved.
2. **Translates** it to a Spring `@Component` using `MongoTemplate`, with a
   `TODO(migration)` at each open decision. Writes to several tables go in one
   transaction by default, and there are rules for autonomous transactions and
   savepoints.
3. **Looks for risks** the rules do not cover.
4. **Runs `check`:** file name, transaction use and setting, `TODO`s and compile.
5. **Saves** `migrated/<JobName>.java` and `<JobName>.report.md`. The name is
   the procedure name in PascalCase: `renew_subscriptions` becomes
   `RenewSubscriptions`.

The Java has **not been run** at this point. Do not use it without step 2.

### 2. `/plsql-verify`: test

1. **Copies** the Java. The original is never edited.
2. **Lists the expected behavior** from the SQL, including 13 required cases:
   no rows, several rows, NULL parameters, NULL columns, filter boundaries,
   branches, month-end dates, rounding, exceptions, rollback, sequences,
   concurrent sessions and running twice.
3. **Records the tests** with `guard`, then runs them against a temporary
   MongoDB.
4. **Fixes** clear errors in the copy, for up to three rounds. It is told not to
   weaken tests or settle open decisions.
5. **Compares with Oracle:** the original PL/SQL and the Java run on the same
   rows, and the results are compared.
6. **Writes `report.md`:** passes, failures, every change, what was not tested
   and the open decisions.

The scan, the compiler and the two databases are independent of the model. The
steps in each skill are written instructions, so Claude is asked to follow them
and nothing forces it to.

## What you need

| Requirement | Used for |
|---|---|
| Claude Code, signed in | Both skills. No API key is needed |
| Python 3.11+ | `scan`, `check`, `guard` |
| JDK 17+ and Maven | Compiling and testing the Java |
| Docker, running | Temporary MongoDB (about 1 GB image) and Oracle (about 6 GB) |

On macOS:

```bash
brew install python@3.12 maven
brew install --cask docker-desktop
```

The Oracle image is
[`gvenzl/oracle-free`](https://hub.docker.com/r/gvenzl/oracle-free), under
Oracle's free-use terms.

## Run it

**Install** (from the project folder):

```bash
"$(brew --prefix python@3.12)/bin/python3.12" -m venv .venv
source .venv/bin/activate
pip install -e ".[dev]"
```

**Add your job.** Put the procedure in a `.sql` file. Put its table definitions,
sequences and packages beside it as `<name>_schema.sql`. Without them, the
verify step writes stand-ins, and the comparison says less.

**Translate and test** in Claude Code, opened in this folder:

```
/plsql-migrate examples/release_expired_holds.sql
/plsql-verify examples/release_expired_holds.sql migrated/ReleaseExpiredHolds.java
```

**Read `migrated/verify-ReleaseExpiredHolds/report.md`.** Then:

1. Check every change it made to the Java and to its own tests.
2. Resolve each `TODO(migration)`.
3. Treat every difference from Oracle as a decision: fix it or accept it.

`migrated/` is ignored by Git. Copy what you want to keep elsewhere.

The skills depend on this repo (its commands and example build files), so run
them here rather than copying them to another project.

## What the scan finds

| Category | Severity | Looks for |
|---|---|---|
| `sequence_identity` | decision | `.NEXTVAL` |
| `autonomous_transaction` | decision | `PRAGMA AUTONOMOUS_TRANSACTION` |
| `trigger_body` | decision | `:NEW` and `:OLD` |
| `rowid_usage` | decision | `ROWID` |
| `multi_table_transaction` | decision | Writes to more than one table |
| `savepoint` | decision | `SAVEPOINT` |
| `row_locking` | decision | `FOR UPDATE` |
| `external_call` | decision | A qualified call such as `fee_pkg.calculate_fee(` |
| `number_precision` | review | `NUMBER(p,s)` with a non-zero scale |
| `null_empty_string` | review | Comparison with `''` |
| `bulk_operation` | review | `BULK COLLECT`, `FORALL` |
| `date_truncation` | review | `TRUNC(SYSDATE` |
| `merge_upsert` | review | `MERGE INTO` |
| `not_in_subquery` | review | `NOT IN (SELECT` |
| `decode_null` | review | `DECODE(` |
| `month_arithmetic` | review | `ADD_MONTHS`, `MONTHS_BETWEEN`, `LAST_DAY` |

`multi_table_transaction` recognizes table aliases, schema names and `DELETE`
without `FROM`.

`check` also fails a job that writes to several tables if its Java runs no
transaction. It cannot tell whether the transaction covers the right writes.

*Decision* means a person must choose before the code ships. *Review* means the
choice made should be checked.

## Commands

The skills run these; you can run them yourself.

| Command | Does | Exit status |
|---|---|---|
| `oracle-to-mongo scan --input job.sql` | Lists known risks | 1 if a decision is needed |
| `oracle-to-mongo check --sql job.sql --java Job.java` | Checks name, transaction use and setting, `TODO`s, compile | 0 pass, 1 fail, 2 could not run |
| `oracle-to-mongo guard <verify-folder>` | Lists tests removed or changed since recording (`--record` records them) | 0 none, 1 changes, 2 nothing recorded |
| `oracle-to-mongo migrate --input job.sql --job-name Job --output Job.java` | Translates through the Anthropic API | 1 if a decision is needed |

`migrate` is the alternative to `/plsql-migrate` for use outside Claude Code. It
needs `ANTHROPIC_API_KEY`, and **it has never been run against the real API**.

## Results so far

Four sample jobs, all written for this project. Every one needed a fix after
translation. The settlement job was translated by the skill and tested and fixed
before `/plsql-verify` existed. The other three went through both skills'
instructions; for stock transfers, separate agents followed them.

| Job | Problem found | Behavior tests | Oracle comparison | Still differs |
|---|---|---|---|---|
| [Settlement](examples/skill-run/REVIEW.md) | IDs rolled back; one write conflict failed the run | 5 of 5 | 11 of 11 | NULL amount; a writer busy too long; sequence gaps |
| [Renewal](examples/renew-run/README.md) | NULL run date did not use up a sequence number as Oracle does; write conflict failed the run | 22 of 22 | 11 of 11 | A writer busy too long; sequence gaps |
| [Expired holds](examples/holds-run/README.md) | **Ran with no transaction** | 23 of 23 | 19 of 21 | `detail` length in bytes; refund ID gap |
| [Stock transfers](examples/transfers-run/README.md) | Error log written after the commit | 22 of 22 | 25 of 31 | A destination row or request changed by another session; error text; sequence gaps |

Results are for the fixed Java. A comparison case that expects a known
difference counts as a pass.

The last two jobs are the reason to run both skills. Each first translation
compiled and passed `check` as it was then, yet could leave data changed where
Oracle would roll it back. Behavior tests caught both.

To rerun an example (Docker, JDK and Maven):

```bash
./examples/holds-run/run.sh           # behavior tests
./examples/holds-run/compare/run.sh   # Oracle comparison; fails the two known cases
```

`examples/renew-run/` and `examples/transfers-run/` work the same way; the
transfers comparison fails its six known cases.

For settlement, the folders are `examples/verify-settlement/` and
`examples/compare-settlement/`.

## Limitations

- **Passing tests do not prove a translation correct.** One model writes the
  code and the tests. The Oracle comparison is stronger evidence, but covers only
  the rows it is given.
- **Output varies between runs.** The same job can translate differently and can
  have different bugs.
- **Not tested:** large volumes, MongoDB's 60-second transaction limit, time
  zones other than UTC and real table definitions.
- **Waiting is not the same.** Oracle waits for a locked row without limit; the
  Java retries and eventually fails.
- **The scan matches text.** It does not parse PL/SQL, so it can miss a
  construct written another way, or match one inside a comment.
- **`check` is narrow.** It matches `TODO`s by category and does not test
  behavior.
- **`guard` reports changes** but cannot say whether they are justified. Only
  the stock transfers run used it; the others were made before it existed.
- **Field names are not fixed.** Two translations of one job named fields
  differently, so tests written for one do not run on the other unchanged.
- **No data model design.** Tables become collections one for one.
- **Older settlement files** predate some rules, so `check` fails them.
- **Generated code runs on your machine** during tests. Read it first.

## Design decisions

Each has a longer record in [`docs/adr/`](docs/adr); the tradeoffs are in
[`docs/DESIGN.md`](docs/DESIGN.md).

- **Fixed rules first, model second** ([ADR-0001](docs/adr/0001-hybrid-deterministic-and-llm-flagging.md)).
  Risks that can be listed in advance should not depend on the model noticing them.
- **A reason for every category** ([ADR-0002](docs/adr/0002-known-risk-categories.md)).
- **Flag, don't guess** ([ADR-0003](docs/adr/0003-flag-dont-guess.md)).
- **Score the scan and the model separately** ([ADR-0004](docs/adr/0004-eval-separates-regression-from-probabilistic.md)).
  One blended number would hide a bug in the rules.
- **A human signs off** ([ADR-0005](docs/adr/0005-human-signoff-required-no-auto-merge.md)).

## Test the tool

```bash
pytest tests/ -v                        # unit tests
python eval/run_eval.py --mode scripted # scan against 10 labeled jobs
```

Neither needs a key or Docker. The live evaluation calls Claude and needs
`ANTHROPIC_API_KEY`:

```bash
python eval/run_eval.py --mode live --save-dir eval/results/live_output
```

It measures the `migrate` command, not the skills. See
[`eval/README.md`](eval/README.md) and the
[run log](eval/results/EVAL_RESULTS.md).

To add a scan rule, add it to [`patterns.py`](src/migrator/patterns.py) and
`schema.py`, record what breaks without it in ADR-0002, add tests, and run both
commands above.

## Scope and next steps

| Current scope | Next step |
|---|---|
| Sample jobs written for this project | Real jobs with real table definitions |
| Small test data | Load tests against the transaction limit |
| Comparison code written per job | A harness driven by a data file |
| Skill steps are instructions | Move more of them into commands |
| Text matching | Parse PL/SQL |
| No live API run | Run it and log the results |

## Project layout

```
.claude/skills/                plsql-migrate and plsql-verify
src/migrator/                  Scan rules, check, guard, API translator, CLI
tests/                         Unit tests
eval/                          10 labeled jobs, scoring harness, run log
examples/*.sql                 Sample jobs and table definitions
examples/skill-run/            Settlement: first translation and review
examples/verify-settlement/    Settlement: fixed Java and behavior tests
examples/compare-settlement/   Settlement: Oracle comparison
examples/renew-run/            Renewal: Java, tests, comparison
examples/holds-run/            Expired holds: Java, tests, comparison
examples/transfers-run/        Stock transfers: Java, tests, comparison
docs/                          Design notes and decision records
```
