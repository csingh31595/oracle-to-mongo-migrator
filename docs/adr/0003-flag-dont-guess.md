# ADR-0003: Flag, don't guess — every ambiguity gets a TODO in the code AND a structured finding, never just one

**Status:** Accepted
**Date:** 2026-12-21

## Context

A code-translation tool under pressure to look useful has an obvious
failure mode: pick a plausible default for every ambiguous construct and
present clean, confident-looking output. This is actively dangerous for
this specific domain — a silently wrong choice about, say, how a
sequence-generated ID gets replaced doesn't fail at translation time, it
fails the first time an external system tries to look up an order by an
ID format that quietly changed.

A second, subtler failure mode: reporting an ambiguity only in a
separate findings list that a reviewer has to cross-reference against
the generated code, rather than marking the exact spot in the code
itself — this works fine for the person doing the initial review, and
fails the next person who edits that code six months later without ever
having seen the original findings report.

## Decision

The system prompt in `translator.py` requires both, explicitly: every
ambiguous translation decision gets a `// TODO(migration):` comment
inline in the generated code at the exact point, AND a corresponding
structured `AmbiguityFlag`. Neither one alone satisfies the requirement.
The registry-sourced flags (ADR-0001) follow the same principle, even
though they don't touch the LLM: `cli.py`'s `migrate` command prints
every `REQUIRES_DECISION` flag to the terminal and exits non-zero,
so a plain "migration succeeded" message is never possible when a real
decision is still pending.

The `/plsql-migrate` skill follows the same rule, and `oracle-to-mongo check`
fails a translation when a decision the scan found has no `TODO`.

## Alternatives considered

- **A findings report only, clean generated code (rejected):** the
  "ambiguity discovered 6 months later by someone who never saw the
  report" failure mode described above.
- **Inline TODO comments only, no structured findings (rejected):** works
  for a human reading the code directly, but can't be counted, tracked,
  or gated on programmatically (no way to say "this migration isn't done
  until N requires_decision items are resolved" without a structured
  list) — and is exactly the kind of signal the eval harness in
  `run_eval.py` depends on being parseable.
- **Auto-pick the "most common" choice from training data and footnote it
  (rejected):** doesn't actually solve the problem — a footnoted guess is
  still a guess an engineer can miss, and claiming a specific choice is
  "most common" is itself an unverifiable claim about what this tool
  can't actually know is true for this specific codebase's conventions.

## Consequences

- Generated code from this tool will look less "finished" than a tool
  that silently picks defaults — this is the intended tradeoff.
  Usefulness here is measured by how reliably real risk surfaces, not by
  how clean the first-pass output looks.
- `cli.py` exiting non-zero on any `REQUIRES_DECISION` flag means this
  tool cannot be wired into a fully automated migration pipeline without
  a human approval step — which is also intentional; see ADR-0005.
