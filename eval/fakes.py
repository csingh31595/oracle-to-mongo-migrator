"""
A deterministic stand-in for ClaudeTranslator: lets the harness mechanics
(scoring, aggregation) be exercised and tested without an API key.
"""

from __future__ import annotations

from migrator.schema import AmbiguityFlag, MigrationResult


class ScriptedTranslator:
    def __init__(self, scripted: dict[str, list[AmbiguityFlag]]):
        self.scripted = scripted
        self.model = "scripted-fake"

    def translate(self, job_name: str, source: str, known_flags: list[AmbiguityFlag]) -> MigrationResult:
        model_flags = self.scripted.get(job_name, [])
        return MigrationResult(
            job_name=job_name,
            translated_code="// scripted fixture — no real translation",
            flags=known_flags + model_flags,
            model=self.model,
        )
