#!/usr/bin/env python3
"""
Two genuinely different things are scored here, and they're kept
separate deliberately (see docs/adr/0001):

1. REGISTRY ACCURACY — are the deterministic pattern-registry categories
   found on each labeled job exactly the expected set? This is a true
   regression test, not a probabilistic eval: it should always be 100%,
   because the registry is plain code, not a model call. If it's ever
   not 100%, that's a real bug in patterns.py, not "the model had an off
   run" — treat a failure here with the urgency of a broken unit test.
2. MODEL FLAG QUALITY — of the LLM's own findings (Source.MODEL), what
   fraction duplicate a category the registry already flagged for that
   job (should be ~0, per the system prompt's explicit instruction not
   to re-report), and does it find the "bonus" category on the one job
   designed to need LLM judgment beyond the fixed registry?

Usage:
    python eval/run_eval.py --mode live        # real Claude calls
    python eval/run_eval.py --mode scripted     # deterministic, no API key
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / "src"))

from migrator.schema import MigrationResult  # noqa: E402
from migrator.translator import migrate  # noqa: E402

LABELED_DIR = Path(__file__).parent / "labeled_jobs"


def load_cases() -> list[tuple[dict, str]]:
    cases = []
    for label_path in sorted(LABELED_DIR.glob("*.json")):
        sql_path = label_path.with_suffix(".sql")
        if not sql_path.exists():
            raise FileNotFoundError(f"Label {label_path} has no matching {sql_path}")
        cases.append((json.loads(label_path.read_text()), sql_path.read_text()))
    return cases


def score_case(label: dict, result: MigrationResult) -> dict:
    registry_categories = {f.category.value for f in result.flags_from_registry}
    expected_registry = set(label["expected_registry_categories"])
    registry_exact_match = registry_categories == expected_registry

    model_flags = [f for f in result.flags if f.source.value == "model"]
    model_categories = {f.category.value for f in model_flags}
    duplicate_model_flags = sum(1 for f in model_flags if f.category.value in registry_categories)

    bonus_categories = set(label.get("expected_model_categories_bonus", []))
    bonus_caught = bool(bonus_categories & model_categories) if bonus_categories else None

    return {
        "job_name": label["job_name"],
        "registry_exact_match": registry_exact_match,
        "registry_expected": sorted(expected_registry),
        "registry_actual": sorted(registry_categories),
        "decision_flag_correct": result.needs_human_review_before_shipping == label["should_require_decision"],
        "model_flag_count": len(model_flags),
        "duplicate_model_flags": duplicate_model_flags,
        "bonus_category_caught": bonus_caught,
    }


def run(mode: str, save_dir: Path | None = None) -> list[dict]:
    if mode == "live":
        from migrator.translator import ClaudeTranslator

        translator = ClaudeTranslator()
    else:
        from fakes import ScriptedTranslator

        translator = ScriptedTranslator(scripted={})

    results = []
    for label, source in load_cases():
        migration_result = migrate(label["job_name"], source, translator)
        if save_dir:
            save_dir.mkdir(parents=True, exist_ok=True)
            name = migration_result.job_name
            (save_dir / f"{name}.java").write_text(migration_result.translated_code)
            (save_dir / f"{name}.result.json").write_text(migration_result.model_dump_json(indent=2))
        results.append(score_case(label, migration_result))
    return results


def summarize(results: list[dict]) -> dict:
    n = len(results)
    registry_accuracy = sum(r["registry_exact_match"] for r in results) / n
    decision_accuracy = sum(r["decision_flag_correct"] for r in results) / n
    total_model_flags = sum(r["model_flag_count"] for r in results)
    total_duplicates = sum(r["duplicate_model_flags"] for r in results)
    duplicate_rate = (total_duplicates / total_model_flags) if total_model_flags else 0.0

    bonus_results = [r["bonus_category_caught"] for r in results if r["bonus_category_caught"] is not None]

    return {
        "n_cases": n,
        "registry_accuracy": round(registry_accuracy, 3),
        "decision_flag_accuracy": round(decision_accuracy, 3),
        "model_flag_duplicate_rate": round(duplicate_rate, 3),
        "bonus_cases_caught": f"{sum(bonus_results)}/{len(bonus_results)}" if bonus_results else "n/a",
        "registry_mismatches": [r["job_name"] for r in results if not r["registry_exact_match"]],
        "decision_mismatches": [r["job_name"] for r in results if not r["decision_flag_correct"]],
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=["live", "scripted"], default="scripted")
    parser.add_argument("--save-dir", type=Path, help="write each job's Java and full result here")
    args = parser.parse_args()

    results = run(args.mode, args.save_dir)
    summary = summarize(results)

    print(f"\n=== Eval run ({args.mode} mode, {summary['n_cases']} cases) ===")
    print(f"Registry accuracy        : {summary['registry_accuracy']:.0%}  (must be 100% — see docstring)")
    print(f"Decision-flag accuracy   : {summary['decision_flag_accuracy']:.0%}")
    print(f"Model flag duplicate rate: {summary['model_flag_duplicate_rate']:.0%}")
    print(f"Bonus (off-registry) hit : {summary['bonus_cases_caught']}")
    if summary["registry_mismatches"]:
        print(f"REGISTRY MISMATCHES (real bugs, not model variance): {summary['registry_mismatches']}")
    if summary["decision_mismatches"]:
        print(f"Decision mismatches: {summary['decision_mismatches']}")


if __name__ == "__main__":
    main()
