# ADR-0005: This tool never auto-commits, auto-PRs, or auto-merges — output always lands for a human to review first

**Status:** Accepted
**Date:** 2026-12-22

## Context

This tool *generates* production code from a legacy source. A wrong generator is
more dangerous than a wrong reviewer: a reviewer that misses something still has
the code's author as a first line of defense, while nobody has reasoned through
generated code until someone reads it.

## Decision

`cli.py` only ever writes a local output file (`--output Job.java`) and
exits non-zero on any pending `REQUIRES_DECISION` finding — it has no
option to open a PR, push a branch, or write directly into a tracked
source file. Wiring this into an actual migration pipeline (as described
in `docs/DESIGN.md`'s team-rollout section) still requires an explicit
human step between this tool's output and anything landing in version
control.

The `/plsql-migrate` and `/plsql-verify` skills write only local files, under
`migrated/`, and are told not to commit or push. For the skills this is a written
instruction, not something the code enforces.

## Alternatives considered

- **Open a pull request with findings as comments (rejected for now):**
  worth reconsidering once translation quality has a track record. No live
  evaluation run is recorded yet (see `EVAL_RESULTS.md`), and adding the
  convenience before measuring quality would be the wrong order.
- **Gate only on REQUIRES_DECISION findings, auto-merge everything else
  (rejected):** the Oracle→MongoDB migration domain is exactly the kind
  of high-consequence, hard-to-reverse change (production data model,
  live traffic) where "the tool didn't flag anything" and "the tool is
  right" aren't yet the same claim this early in the tool's life.

## Consequences

- This is slower than a fully automated pipeline, by design: a person stays in
  the loop for every converted job before it ships.
- Revisit this ADR once `EVAL_RESULTS.md` has real `--mode live` history
  across enough cases to make a data-backed case for loosening it —
  not before.
