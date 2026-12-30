"""
Core translation logic: runs the deterministic pattern registry first
(always runs, never skipped), then calls Claude to both generate the
Java/Spring/MongoDB translation and identify any additional risk the
fixed registry doesn't cover. See docs/adr/0001 for why it's both, not
either.
"""

from __future__ import annotations

import os
from typing import Protocol

import anthropic

from . import patterns
from .schema import AmbiguityFlag, Category, MigrationResult, Severity, Source

MODEL = "claude-sonnet-4-6"
MAX_TOKENS = 16000

SYSTEM_PROMPT = """\
You translate Oracle PL/SQL batch-job procedures into Java (Spring Boot, \
MongoTemplate) equivalents.

Rules, in priority order:
1. Never silently guess at a translation choice that changes behavior. \
If something is ambiguous, write a clear `// TODO(migration):` comment \
in the generated code at that exact point AND report it as a finding — \
both, not just one. A human reading only the code must be able to see \
every place you didn't make a confident decision, without also reading \
a separate report.
2. Where the deterministic pattern scan (provided to you below) has \
already found a known risk in this source, do not re-report it — focus \
your own findings on risks outside that fixed list. You MUST still add a \
`// TODO(migration): [category]` comment, using the category name shown, at \
the point in the generated code affected by every pre-found risk marked \
requires_decision. Rule 1 applies to those too; only the duplicate finding \
is omitted.
3. Translate everything you ARE confident about completely — don't leave \
placeholder/pseudocode for the parts that are genuinely unambiguous \
(a simple SELECT -> find(), a simple INSERT -> insertOne(), etc.).
4. Oracle waits on a row another session has locked; MongoDB raises a write \
conflict. Retry the transaction with backoff, for up to 30 seconds, when \
the error carries the TransientTransactionError label. On a retry, reuse the \
first attempt's result of the driving query, as an open cursor would, and \
guard updates with the values read. Where the source uses SKIP LOCKED, leave \
the conflicting row out instead of retrying it.
5. Where the source writes to more than one table, run those writes in a \
MongoDB transaction by default, ending where the source commits or rolls \
back. Where part of the work must be outside it (an autonomous transaction, \
separate commits, a batch too large for one transaction), say why in the \
TODO at that point.
6. For an autonomous transaction, write outside the main transaction at the \
point where the source calls it, not after the commit. Give the write a key \
that stays the same on a retry, so it is not written twice.
7. MongoDB has no savepoints. Where the source rolls back to one, run every \
check that can reject the item before that item's first write, taking into \
account what the source had already written. If a failure can only be found \
after writing, do not guess: raise it as a decision in a TODO.
8. Never use PROPAGATION_NEVER or PROPAGATION_SUPPORTS: neither starts a \
transaction. To reject a caller's transaction, test for an active one and \
then start your own.
9. Call `report_migration` exactly once with the full translated code and \
your own findings (which may be an empty list).
"""

REPORT_MIGRATION_TOOL = {
    "name": "report_migration",
    "description": "Report the translated Java code and any additional migration risks found.",
    "input_schema": {
        "type": "object",
        "properties": {
            "translated_code": {"type": "string"},
            "findings": {
                "type": "array",
                "items": {
                    "type": "object",
                    "properties": {
                        "category": {
                            "type": "string",
                            "enum": [c.value for c in Category],
                        },
                        "severity": {
                            "type": "string",
                            "enum": [s.value for s in Severity],
                        },
                        "explanation": {"type": "string", "maxLength": 400},
                        "source_snippet": {"type": "string", "maxLength": 200},
                    },
                    "required": ["category", "severity", "explanation", "source_snippet"],
                },
            },
        },
        "required": ["translated_code", "findings"],
    },
}


class TranslationError(RuntimeError):
    """The model's reply can't be trusted as a complete translation."""


class Translator(Protocol):
    def translate(self, job_name: str, source: str, known_flags: list[AmbiguityFlag]) -> MigrationResult:
        ...


class ClaudeTranslator:
    def __init__(self, client: anthropic.Anthropic | None = None, model: str = MODEL):
        self.client = client or anthropic.Anthropic(api_key=os.environ.get("ANTHROPIC_API_KEY"))
        self.model = model

    def translate(self, job_name: str, source: str, known_flags: list[AmbiguityFlag]) -> MigrationResult:
        known_summary = "\n".join(
            f"- [{f.category.value}] ({f.severity.value}) {f.source_snippet}: {f.explanation}" for f in known_flags
        ) or "(none)"

        response = self.client.messages.create(
            model=self.model,
            max_tokens=MAX_TOKENS,
            system=SYSTEM_PROMPT,
            tools=[REPORT_MIGRATION_TOOL],
            tool_choice={"type": "tool", "name": "report_migration"},
            messages=[
                {
                    "role": "user",
                    "content": (
                        f"Job name: {job_name}\n\n"
                        f"Known risks already flagged by the deterministic scan "
                        f"(do not re-report these):\n{known_summary}\n\n"
                        f"PL/SQL source:\n```sql\n{source}\n```"
                    ),
                }
            ],
        )

        # A cut-off or missing report must never look like a clean migration
        # with nothing to review.
        if response.stop_reason == "max_tokens":
            raise TranslationError(f"{job_name}: model output was truncated at {MAX_TOKENS} tokens")

        model_flags: list[AmbiguityFlag] = []
        translated_code = ""
        for block in response.content:
            if block.type == "tool_use" and block.name == "report_migration":
                translated_code = block.input.get("translated_code", "")
                for raw in block.input.get("findings", []):
                    model_flags.append(
                        AmbiguityFlag(
                            category=raw["category"],
                            severity=raw["severity"],
                            source=Source.MODEL,
                            explanation=raw["explanation"][:400],
                            source_snippet=raw["source_snippet"][:200],
                        )
                    )

        if not translated_code.strip():
            raise TranslationError(f"{job_name}: model returned no translated code")

        return MigrationResult(
            job_name=job_name,
            translated_code=translated_code,
            flags=known_flags + model_flags,
            model=self.model,
            input_tokens=response.usage.input_tokens,
            output_tokens=response.usage.output_tokens,
        )


def migrate(job_name: str, source: str, translator: Translator) -> MigrationResult:
    """
    Top-level entry point. The deterministic scan ALWAYS runs here,
    before the translator is even called — see ADR-0001. A translator
    implementation cannot accidentally skip it, because it isn't the
    translator's job to run it; this function guarantees it regardless
    of which Translator implementation is passed in (real or scripted).
    """
    known_flags = patterns.scan(source) + patterns.detect_multi_table_write(source)
    return translator.translate(job_name, source, known_flags)
