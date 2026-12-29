# ADR-0004: The eval harness scores the registry and the LLM separately, with different bars

**Status:** Accepted
**Date:** 2026-12-22
**Related:** `eval/results/EVAL_RESULTS.md`

## Context

`run_eval.py` reports two categories of metric that look similar
(both percentages, both about "did the tool flag the right things") but
mean fundamentally different things, and conflating them would hide real
problems:

- **Registry accuracy** is deterministic: `patterns.py` is plain regex
  code with no model call in the loop. If it doesn't score 100% against
  a labeled job, that is unambiguously a bug in the code, reproducible
  every time, with zero variance run to run.
- **Model flag quality** (duplicate rate, bonus-category recall) is
  inherently probabilistic: the same prompt and input can reasonably
  produce different wording, and even different reasonable judgment
  calls, across calls.

Reporting a single blended "accuracy" number across both would let a
registry regression hide inside normal-looking model variance —
exactly the failure mode that actually happened during development (see
below) and was only caught because the two were scored separately.

## Decision

`summarize()` in `run_eval.py` keeps these as entirely separate fields,
with separate stated bars in the printed output
("Registry accuracy ... must be 100%" vs. no such claim for the model
metrics). A CI check built on this tool would gate hard on registry
accuracy dropping below 100% and treat model-flag-quality drift as a
signal to review, not an automatic failure.

## What this caught in practice

During development, `job_02_audit_trigger` and `job_05_bulk_merge`
failed the registry-accuracy check at 67% (not 100%) — not because of
any model behavior, but because of a real regex bug in
`detect_multi_table_write` (two non-DML occurrences of the word "UPDATE"
were mistaken for table-writing statements). Because registry accuracy
is scored and reported as its own number with its own stated bar, this
was immediately legible as "a code bug, go look at `patterns.py`," not
"huh, weird eval run, maybe try again" — the ambiguity a blended metric
would have introduced. Full root-cause and fix are in
`EVAL_RESULTS.md`'s run log.

## Alternatives considered

- **One combined "overall accuracy" metric (rejected):** simpler to
  report, but exactly the ambiguity described above — it can't
  distinguish a reproducible code bug from ordinary model variance, which
  means it can't tell you which one to go investigate.
- **No registry-level eval at all, only unit tests (rejected):**
  `tests/test_patterns.py` already unit-tests the registry against
  isolated snippets — but the actual bug found here only showed up
  against a full, realistic job file (the trigger-definition syntax
  surrounding the real DML statement), which isolated unit-test snippets
  hadn't happened to include. The integration-level check against real
  labeled jobs is what caught it.

## Consequences

- Every new labeled job added to `eval/labeled_jobs/` is implicitly
  another regression test for the registry, on top of whatever it's
  there to measure about the LLM — worth remembering when deciding
  whether a new labeled case is "worth it," since it's doing double duty.
