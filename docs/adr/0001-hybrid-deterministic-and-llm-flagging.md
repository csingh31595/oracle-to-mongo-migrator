# ADR-0001: A fixed deterministic pattern registry runs first, always — the LLM adds to it, never replaces it

**Status:** Accepted
**Date:** 2026-12-20

## Context

Some Oracle/PL-SQL constructs are *known*, well-understood risks when
migrating to a document database (a SEQUENCE used for identity, an
autonomous transaction, a trigger pseudorecord reference). These aren't
subtle judgment calls — they're a fixed, enumerable list any experienced
engineer doing this kind of migration would check for every time. An
LLM asked to "flag migration risks" will usually catch most of these
most of the time, but "usually" is the wrong bar for a category of risk
that's completely enumerable in advance: there's no reason to accept
model variance on a question that has a deterministic answer.

## Decision

`migrate()` in `translator.py` always runs `patterns.scan()` and
`detect_multi_table_write()` — plain regex over the source text — before
the LLM is even called, and passes those findings to the model as
"already known, don't re-report." The LLM's own findings
(`Source.MODEL`) are additive: they exist to catch risks *outside* this
fixed list (swallowed errors, a commit inside a loop, an unusual
business-logic pattern), where judgment genuinely is required and a
fixed pattern can't express the risk.

This split is also why the eval harness (`run_eval.py`) scores these two
things completely differently: registry accuracy is treated as a true
regression test (must be 100%, a failure is a code bug), while the
model's own flag quality is treated as a probabilistic eval (duplicate
rate, bonus-category recall) — see ADR-0004.

## Alternatives considered

- **LLM-only flagging (rejected):** simpler, one system to maintain, but
  makes every known, enumerable risk category subject to model variance
  for no reason — the kind of risk that should be a guarantee (never
  silently missing a SEQUENCE.NEXTVAL) becomes a probability instead.
- **Pure static-analysis tool, no LLM at all (rejected):** a fixed
  registry alone can enumerate known risk categories, but can't generate
  the actual Java/MongoDB translation, and can't recognize a risk outside
  its own fixed list (the `job_09_swallowed_errors` case in the eval set
  exists specifically to need judgment a regex can't express).

## Consequences

- The fixed registry (`patterns.py`) is now a piece of infrastructure
  that needs the same rigor as any other safety-critical code: tested
  directly (`tests/test_patterns.py`), and validated against real labeled
  job files, not just isolated snippets (`eval/run_eval.py`'s "registry
  accuracy" metric) — which is exactly what caught a real false-positive
  bug in `detect_multi_table_write` before this was ever used against a
  real job (see EVAL_RESULTS.md).
- Expanding the registry (adding a new known-risk category) is a code
  change requiring its own regression test, not a prompt tweak — this is
  intentional friction, consistent with treating it as a guarantee rather
  than a suggestion.
