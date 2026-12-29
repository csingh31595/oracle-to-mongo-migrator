"""
Structured output contract. See docs/adr/0001-hybrid-deterministic-and-llm-flagging.md
for why there are two sources of AmbiguityFlag (a fixed pattern registry and
the LLM) rather than relying on the LLM alone.
"""

from __future__ import annotations

from enum import Enum

from pydantic import BaseModel, Field


class Category(str, Enum):
    """
    Each of these corresponds to a real semantic gap between Oracle/PL-SQL
    and a document database — not style preferences. See
    docs/adr/0002-known-risk-categories.md for why each one is on this
    list and what breaks if it's silently auto-translated.
    """

    SEQUENCE_IDENTITY = "sequence_identity"  # Oracle SEQUENCE.NEXTVAL vs Mongo _id/counter collection
    AUTONOMOUS_TRANSACTION = "autonomous_transaction"  # PRAGMA AUTONOMOUS_TRANSACTION — no Mongo equivalent
    TRIGGER_BODY = "trigger_body"  # This is itself a trigger, or writes to a table with side effects this code can't see
    ROWID_USAGE = "rowid_usage"  # Oracle ROWID has no document-database equivalent
    NUMBER_PRECISION = "number_precision"  # NUMBER(p,s) -> BigDecimal/double/int choice changes behavior
    NULL_EMPTY_STRING = "null_empty_string"  # Oracle treats '' as NULL; most other systems don't
    MULTI_TABLE_TRANSACTION = "multi_table_transaction"  # Needs an explicit Mongo multi-document session/transaction
    BULK_OPERATION = "bulk_operation"  # BULK COLLECT/FORALL — needs batched bulkWrite, not a naive per-row loop
    DATE_TRUNCATION = "date_truncation"  # TRUNC(date)/SYSDATE assumptions about time components
    MERGE_UPSERT = "merge_upsert"  # MERGE's MATCHED/NOT MATCHED branches must map exactly to upsert semantics
    SAVEPOINT = "savepoint"  # Partial rollback inside a transaction; MongoDB has none
    ROW_LOCKING = "row_locking"  # FOR UPDATE [SKIP LOCKED] has no equivalent
    EXTERNAL_CALL = "external_call"  # Logic in another package that this source does not show
    NOT_IN_SUBQUERY = "not_in_subquery"  # One NULL in the subquery and NOT IN matches nothing
    DECODE_NULL = "decode_null"  # DECODE treats NULL as equal to NULL
    MONTH_ARITHMETIC = "month_arithmetic"  # ADD_MONTHS/MONTHS_BETWEEN/LAST_DAY month-end rules
    OTHER = "other"  # LLM-identified risk not covered by the fixed registry


class Severity(str, Enum):
    REQUIRES_DECISION = "requires_decision"  # a human must choose before this ships; code has an explicit TODO, not a guess
    REVIEW = "review"  # translated, but the choice made should be checked
    NOTE = "note"  # informational, unlikely to need action


class Source(str, Enum):
    """
    Which layer found this flag — see ADR-0001. Kept distinct from the
    LLM's own output so the eval harness can separately verify the
    registry (deterministic, must never regress) and the LLM (can vary
    run to run, measured for precision/recall like any other LLM output).
    """

    PATTERN_REGISTRY = "pattern_registry"
    MODEL = "model"


class AmbiguityFlag(BaseModel):
    category: Category
    severity: Severity
    source: Source
    explanation: str = Field(min_length=1, max_length=400)
    source_snippet: str = Field(max_length=200, description="The PL/SQL fragment this flag is about")


class MigrationResult(BaseModel):
    job_name: str
    translated_code: str = Field(description="Generated Java/Spring/MongoDB code, with inline TODO markers at every REQUIRES_DECISION flag")
    flags: list[AmbiguityFlag]
    model: str
    input_tokens: int = 0
    output_tokens: int = 0

    @property
    def requires_decision_flags(self) -> list[AmbiguityFlag]:
        return [f for f in self.flags if f.severity == Severity.REQUIRES_DECISION]

    @property
    def needs_human_review_before_shipping(self) -> bool:
        return len(self.requires_decision_flags) > 0

    @property
    def flags_from_registry(self) -> list[AmbiguityFlag]:
        return [f for f in self.flags if f.source == Source.PATTERN_REGISTRY]
