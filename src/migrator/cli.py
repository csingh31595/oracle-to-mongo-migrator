"""
Usage:
    oracle-to-mongo scan --input job.sql
    oracle-to-mongo check --sql job.sql --java Job.java
    oracle-to-mongo migrate --input job.sql --job-name NightlyOrderSync --output Job.java
"""

from __future__ import annotations

import sys
from pathlib import Path

import click

from . import check, guard, patterns
from .schema import Severity
from .translator import ClaudeTranslator, migrate


@click.group()
def main() -> None:
    pass


@main.command(name="migrate")
@click.option("--input", "input_path", required=True, type=click.Path(exists=True))
@click.option("--job-name", required=True)
@click.option("--output", "output_path", type=click.Path())
def migrate_cmd(input_path: str, job_name: str, output_path: str | None) -> None:
    with open(input_path, encoding="utf-8") as f:
        source = f.read()

    result = migrate(job_name, source, ClaudeTranslator())

    if output_path:
        with open(output_path, "w", encoding="utf-8") as f:
            f.write(result.translated_code)

    click.echo(
        f"Translated {job_name}: {len(result.flags)} finding(s) "
        f"({len(result.flags_from_registry)} from the deterministic scan), "
        f"{len(result.requires_decision_flags)} requiring a human decision before shipping."
    )
    for flag in result.requires_decision_flags:
        click.echo(f"  [{flag.category.value}] {flag.source_snippet}: {flag.explanation}")

    if result.needs_human_review_before_shipping:
        sys.exit(1)


@main.command()
@click.option("--input", "input_path", required=True, type=click.Path(exists=True))
def scan(input_path: str) -> None:
    """Run only the deterministic risk scan. No API key, no translation."""
    with open(input_path, encoding="utf-8") as f:
        source = f.read()

    flags = patterns.scan(source) + patterns.detect_multi_table_write(source)
    decisions = [f for f in flags if f.severity == Severity.REQUIRES_DECISION]

    click.echo(f"{len(flags)} known risk(s), {len(decisions)} requiring a human decision.")
    for flag in flags:
        click.echo(f"  {flag.severity.value}  [{flag.category.value}] {flag.source_snippet}")
    click.echo("Only the fixed registry was checked; other risks may be present.")

    if decisions:
        sys.exit(1)


@main.command(name="check")
@click.option("--sql", "sql_path", required=True, type=click.Path(exists=True, path_type=Path))
@click.option("--java", "java_path", required=True, type=click.Path(exists=True, path_type=Path))
@click.option("--compile/--no-compile", "compile_java", default=True)
def check_cmd(sql_path: Path, java_path: Path, compile_java: bool) -> None:
    """Check a translation: name, transaction setting, TODOs, and compile.

    Exit status: 0 passed, 1 failed, 2 a check could not run.
    """
    sql = sql_path.read_text(encoding="utf-8")
    name = check.expected_class_name(sql)
    misnamed = name is not None and java_path.stem != name
    if name is None:
        click.echo("Class name   : skipped, no procedure, function or trigger found")
    else:
        click.echo(f"Class name   : {'FAIL, expected ' + name + '.java' if misnamed else 'pass'}")

    java = java_path.read_text(encoding="utf-8")
    unsafe = check.non_transactional_settings(java)
    untransacted = check.missing_transaction(sql, java)
    if unsafe:
        detail = "FAIL, PROPAGATION_" + " and ".join(unsafe) + " starts no transaction"
    elif untransacted:
        detail = "FAIL, writes to several tables but the Java runs no transaction"
    else:
        detail = "pass"
    click.echo(f"Transaction  : {detail}")

    missing = check.missing_todos(sql, java)
    click.echo(f"TODO markers : {'FAIL, missing for ' + ', '.join(missing) if missing else 'pass'}")

    errors: list[str] = []
    if not compile_java:
        click.echo("Compile      : skipped")
    else:
        try:
            errors = check.compile_errors(java_path)
        except check.CheckUnavailable as e:
            click.echo(f"Compile      : could not run: {e}")
            sys.exit(1 if missing or misnamed or unsafe or untransacted else 2)
        click.echo(f"Compile      : {'FAIL' if errors else 'pass'}")
        for error in errors:
            click.echo(f"  {error}")

    click.echo("This does not check behavior.")
    if misnamed or missing or unsafe or untransacted or errors:
        sys.exit(1)


@main.command(name="guard")
@click.argument("project", type=click.Path(exists=True, file_okay=False, path_type=Path))
@click.option("--record", "record_tests", is_flag=True, help="Record tests not yet in the baseline.")
def guard_cmd(project: Path, record_tests: bool) -> None:
    """List tests removed or changed since they were recorded.

    Exit status: 0 no changes, 1 changes to explain, 2 nothing recorded.
    """
    if record_tests:
        added, baseline = guard.record(project)
        click.echo(f"Recorded {len(added)} new file(s). Fingerprint: {guard.fingerprint(baseline)}")
        for name in added:
            click.echo(f"  {name}")
        return

    baseline = guard.load(project)
    if not baseline:
        click.echo(f"No baseline in {project}. Run with --record before the tests are first run.")
        sys.exit(2)
    found = guard.changes(baseline, project)
    click.echo(f"Baseline fingerprint: {guard.fingerprint(baseline)}")
    click.echo(f"{len(found)} removal(s) or change(s) since recording.")
    for entry in found:
        click.echo(entry)
    if found:
        sys.exit(1)


if __name__ == "__main__":
    main()
