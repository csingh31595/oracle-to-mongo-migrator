"""
A fixed registry of known Oracle/PL-SQL constructs that have no safe
automatic translation to a document-database equivalent. Scanned with
plain regex, deliberately not with the LLM — see
docs/adr/0001-hybrid-deterministic-and-llm-flagging.md for why these
specific categories must never depend on whether the model happened to
notice them in a given run.

This is a floor, not a ceiling: the LLM translator (translator.py) can
and does raise additional flags (Category.OTHER, Source.MODEL) for risks
outside this fixed list. What's guaranteed is that nothing in THIS list
is ever silently missed because of model variance.
"""

from __future__ import annotations

import re
from dataclasses import dataclass

from .schema import AmbiguityFlag, Category, Severity, Source


@dataclass(frozen=True)
class PatternRule:
    name: str
    category: Category
    severity: Severity
    pattern: re.Pattern
    explanation: str
    # A match directly after this text is not a finding.
    not_after: re.Pattern | None = None


def _snippet(text: str, match: re.Match, context: int = 40) -> str:
    start = max(0, match.start() - context)
    end = min(len(text), match.end() + context)
    return text[start:end].strip().replace("\n", " ")


RULES: tuple[PatternRule, ...] = (
    PatternRule(
        name="sequence_nextval",
        category=Category.SEQUENCE_IDENTITY,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(r"\b(\w+)\.NEXTVAL\b", re.IGNORECASE),
        explanation=(
            "Oracle sequence used for an identity value. MongoDB has no sequence "
            "object: the choice between a generated ObjectId (breaks any external "
            "contract expecting a numeric ID) and a counter collection (adds a "
            "write-contention point) changes behavior for every consumer of this ID, "
            "and must be made explicitly, not assumed."
        ),
    ),
    PatternRule(
        name="autonomous_transaction",
        category=Category.AUTONOMOUS_TRANSACTION,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(r"PRAGMA\s+AUTONOMOUS_TRANSACTION", re.IGNORECASE),
        explanation=(
            "This block commits independently of the caller's transaction (e.g. "
            "audit logging that must survive a rollback). MongoDB has no "
            "equivalent to an autonomous transaction; this needs an explicit "
            "architectural decision (separate write path, outbox pattern, etc.), "
            "not a direct translation."
        ),
    ),
    PatternRule(
        name="trigger_pseudorecord",
        category=Category.TRIGGER_BODY,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(r":(NEW|OLD)\.\w+", re.IGNORECASE),
        explanation=(
            "References a trigger pseudorecord (:NEW/:OLD) — this code is itself "
            "trigger logic, or depends on being invoked as one. A migrated batch "
            "job has no trigger-firing semantics; the table(s) this trigger fires "
            "on need a documented decision about where this logic now lives "
            "(application-layer write path, change stream listener, etc.)."
        ),
    ),
    PatternRule(
        name="rowid_reference",
        category=Category.ROWID_USAGE,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(r"\bROWID\b", re.IGNORECASE),
        explanation=(
            "Oracle ROWID (physical row address) has no document-database "
            "equivalent. Any logic using ROWID for identity or ordering needs an "
            "explicit replacement key, not a direct field mapping."
        ),
    ),
    PatternRule(
        name="empty_string_comparison",
        category=Category.NULL_EMPTY_STRING,
        severity=Severity.REVIEW,
        pattern=re.compile(r"=\s*''|\bIS\s+NULL\b.*''", re.IGNORECASE),
        explanation=(
            "Oracle treats an empty string as NULL; most other systems (including "
            "MongoDB/Java string comparisons) distinguish them. A direct "
            "translation of '= ''' can silently change which rows/documents match."
        ),
    ),
    PatternRule(
        name="bulk_collect",
        category=Category.BULK_OPERATION,
        severity=Severity.REVIEW,
        pattern=re.compile(r"BULK\s+COLLECT|FORALL\b", re.IGNORECASE),
        explanation=(
            "Bulk operation. A naive per-row translation (a Java loop issuing one "
            "Mongo write per iteration) would be both slower and semantically "
            "different (loses the all-or-nothing batch framing); should become a "
            "batched bulkWrite, which needs explicit error-handling semantics "
            "decided (ordered vs unordered, partial-failure handling)."
        ),
    ),
    PatternRule(
        name="date_trunc_sysdate",
        category=Category.DATE_TRUNCATION,
        severity=Severity.REVIEW,
        pattern=re.compile(r"\bTRUNC\s*\(\s*SYSDATE\b", re.IGNORECASE),
        explanation=(
            "TRUNC(SYSDATE) assumes Oracle DATE's implicit time-of-day component. "
            "Depending on the target field's type and timezone handling in the "
            "Java/Mongo stack, this truncation point can shift; verify against "
            "the actual timezone the batch job runs in, not assume UTC midnight."
        ),
    ),
    PatternRule(
        name="fixed_scale_number",
        category=Category.NUMBER_PRECISION,
        severity=Severity.REVIEW,
        # Non-zero scale only: NUMBER(10) and NUMBER(10,0) are plain integers.
        pattern=re.compile(r"\bNUMBER\s*\(\s*(?:\d+|\*)\s*,\s*-?0*[1-9]\d*\s*\)", re.IGNORECASE),
        explanation=(
            "Fixed-scale NUMBER(p,s). Oracle rounds to the declared scale on every "
            "assignment; Java BigDecimal and MongoDB Decimal128 do not do so on their "
            "own, and double is inexact. Set the scale and rounding mode explicitly "
            "wherever this value is assigned or stored."
        ),
    ),
    PatternRule(
        name="savepoint",
        category=Category.SAVEPOINT,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(r"\bSAVEPOINT\s+\w+", re.IGNORECASE),
        explanation="SAVEPOINT allows part of a transaction to be rolled back. MongoDB transactions cannot: decide whether to replay the transaction, commit in smaller units or compensate.",
    ),
    PatternRule(
        name="row_locking",
        category=Category.ROW_LOCKING,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(r"\bFOR\s+UPDATE\b", re.IGNORECASE),
        explanation="FOR UPDATE locks rows so other sessions wait, or are skipped with SKIP LOCKED. MongoDB raises write conflicts instead. Decide how concurrent runs and edits are handled.",
    ),
    PatternRule(
        name="external_call",
        category=Category.EXTERNAL_CALL,
        severity=Severity.REQUIRES_DECISION,
        pattern=re.compile(
            # qualified.name( that is not a collection method or outer join (+).
            r"\b(?!DBMS_OUTPUT\.)\w+\."
            r"(?!(?:COUNT|DELETE|EXISTS|EXTEND|FIRST|LAST|LIMIT|NEXT|PRIOR|TRIM)\b)\w+\s*\((?!\+\))",
            re.IGNORECASE,
        ),
        # schema.table( is a table name, however much space precedes it.
        not_after=re.compile(r"\b(?:INTO|UPDATE|TABLE|REFERENCES)\s+$", re.IGNORECASE),
        explanation="Calls code in another package or schema. Its logic, writes and errors are not in this source, so they cannot be translated from it. It must be ported or replaced.",
    ),
    PatternRule(
        name="not_in_subquery",
        category=Category.NOT_IN_SUBQUERY,
        severity=Severity.REVIEW,
        pattern=re.compile(r"\bNOT\s+IN\s*\(\s*SELECT\b", re.IGNORECASE),
        explanation="NOT IN with a subquery matches no rows if the subquery returns one NULL. A $nin translation does not behave that way. Decide whether to keep or fix this.",
    ),
    PatternRule(
        name="decode",
        category=Category.DECODE_NULL,
        severity=Severity.REVIEW,
        pattern=re.compile(r"\bDECODE\s*\(", re.IGNORECASE),
        explanation="DECODE treats NULL as matching NULL, unlike = and CASE. A translation must handle a null or missing field the same way.",
    ),
    PatternRule(
        name="month_arithmetic",
        category=Category.MONTH_ARITHMETIC,
        severity=Severity.REVIEW,
        pattern=re.compile(r"\b(?:ADD_MONTHS|MONTHS_BETWEEN|LAST_DAY)\s*\(", re.IGNORECASE),
        explanation="Oracle keeps month ends at month ends (28 Feb plus 1 month is 31 Mar). Java plusMonths gives 28 Mar. Reproduce Oracle's rule explicitly.",
    ),
    PatternRule(
        name="merge_statement",
        category=Category.MERGE_UPSERT,
        severity=Severity.REVIEW,
        pattern=re.compile(r"\bMERGE\s+INTO\b", re.IGNORECASE),
        explanation=(
            "MERGE's WHEN MATCHED / WHEN NOT MATCHED branches must map exactly to "
            "the target upsert's match + update + insert semantics — partial "
            "or reordered translation of the branches can silently change which "
            "rows get updated vs inserted."
        ),
    ),
)


def scan(source: str) -> list[AmbiguityFlag]:
    """Runs every rule in the registry against the full source text."""
    flags: list[AmbiguityFlag] = []
    for rule in RULES:
        for match in rule.pattern.finditer(source):
            if rule.not_after and rule.not_after.search(source, 0, match.start()):
                continue
            flags.append(
                AmbiguityFlag(
                    category=rule.category,
                    severity=rule.severity,
                    source=Source.PATTERN_REGISTRY,
                    explanation=rule.explanation,
                    source_snippet=_snippet(source, match),
                )
            )
    return flags


# An UPDATE must have its SET, which rules out "AFTER UPDATE OF status ON orders",
# "FOR UPDATE OF" and MERGE's "UPDATE SET". DELETE without FROM must be followed by
# WHERE or ";", which rules out "AFTER DELETE ON orders" and "ON DELETE CASCADE".
_TABLE = r'(?:"?(?P<schema>\w+)"?\.)?"?(?P<table>\w+)"?'
DML_WRITE = re.compile(
    r"\b(?:INSERT\s+INTO|MERGE\s+INTO|DELETE\s+FROM|UPDATE(?=(?:\s+[\w\".]+){1,2}?\s+SET\b)"
    r"|DELETE(?=\s+(?!CASCADE\b)[\w\".]+(?:\s+\w+)?\s*(?:;|\bWHERE\b)))\s+" + _TABLE,
    re.IGNORECASE,
)


def detect_multi_table_write(source: str) -> list[AmbiguityFlag]:
    """
    Separate from the regex registry above because it isn't a single
    pattern match — it requires counting distinct tables written to
    within what looks like one transactional scope. A naive regex can't
    express "more than one distinct table," so this stays a small
    standalone function rather than forcing it into the PatternRule
    shape. See docs/adr/0002 for why this one gets special-cased.
    """
    # Schemas seen for each table name. "orders" and "app.orders" are taken to be
    # one table; "hr.orders" and "archive.orders" are two.
    written: dict[str, set[str]] = {}
    for match in DML_WRITE.finditer(source):
        schema, table = (part.upper() if part else None for part in match.group("schema", "table"))
        written.setdefault(table, set()).update({schema} if schema else ())
    distinct_tables = sorted(
        f"{schema}.{table}" if len(schemas) > 1 else table
        for table, schemas in written.items()
        for schema in (schemas if len(schemas) > 1 else [None])
    )
    if len(distinct_tables) <= 1:
        return []

    listed = ", ".join(distinct_tables)
    named = listed if len(listed) <= 60 else listed[:57] + "..."

    return [
        AmbiguityFlag(
            category=Category.MULTI_TABLE_TRANSACTION,
            severity=Severity.REQUIRES_DECISION,
            source=Source.PATTERN_REGISTRY,
            explanation=(
                f"Writes to {len(distinct_tables)} distinct tables "
                f"({named}) within one procedure, "
                "relying on Oracle's implicit single-transaction scope for "
                "all-or-nothing behavior. MongoDB requires an explicit "
                "multi-document transaction (a session) to preserve this — "
                "without one, a failure partway through leaves partial writes "
                "that Oracle's transaction would have rolled back."
            ),
            source_snippet=listed[:200],
        )
    ]
