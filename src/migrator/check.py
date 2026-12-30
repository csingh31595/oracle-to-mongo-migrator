"""
Mechanical checks on a translation, so that they do not depend on the model
checking its own work: every decision the scan found has a TODO in the Java,
and the Java compiles. Neither says the Java behaves correctly.
"""

from __future__ import annotations

import re
import shutil
import subprocess
import tempfile
from pathlib import Path

from . import patterns
from .guard import LITERAL_OR_COMMENT
from .schema import Category, Severity

TODO = re.compile(r"(?://|^\s*\*).*?TODO\(migration\):\s*\[(\w+)\]", re.MULTILINE)

# Kept in step with the pom.xml files under examples/.
POM = """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>check</groupId>
  <artifactId>check</artifactId>
  <version>1</version>
  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencies>
    <dependency>
      <groupId>org.springframework.data</groupId>
      <artifactId>spring-data-mongodb</artifactId>
      <version>4.4.0</version>
    </dependency>
    <dependency>
      <groupId>org.mongodb</groupId>
      <artifactId>mongodb-driver-sync</artifactId>
      <version>5.2.1</version>
    </dependency>
  </dependencies>
</project>
"""


UNIT_NAME = re.compile(
    r"^\s*CREATE\s+(?:OR\s+REPLACE\s+)?(?:PROCEDURE|FUNCTION|TRIGGER)\s+(?:\w+\.)?(\w+)",
    re.IGNORECASE | re.MULTILINE,
)


def expected_class_name(sql: str) -> str | None:
    """settle_daily_orders -> SettleDailyOrders. None if the source names no unit."""
    match = UNIT_NAME.search(sql)
    if not match:
        return None
    return "".join(part.capitalize() for part in match.group(1).split("_"))


# Neither setting ever starts a transaction, so the "transaction" silently does not exist.
NO_TRANSACTION = re.compile(r"\b(?:PROPAGATION_|Propagation\.)(NEVER|SUPPORTS)\b")
COMMENT = re.compile(r"//[^\n]*|/\*.*?\*/", re.DOTALL)


def non_transactional_settings(java: str) -> list[str]:
    """Propagation settings in the code that leave work outside any transaction."""
    return sorted(set(NO_TRANSACTION.findall(COMMENT.sub("", java))))


# Code that runs a transaction. An import or an unused field does not count.
TRANSACTION_USE = re.compile(
    r"@Transactional\b|\.(?:withTransaction|startTransaction|commitTransaction)\s*\("
    r"|\.executeWithoutResult\s*\(|\b\w*(?:[Tt]ransaction|[Tt]x)\w*\s*\.\s*execute\s*\("
    r"|\.commit\s*\("
)


def missing_transaction(sql: str, java: str) -> bool:
    """True if the source writes to several tables and the Java runs no transaction.

    Finding one does not show that it covers the right writes.
    """
    flags = patterns.detect_multi_table_write(sql)
    if not any(f.category == Category.MULTI_TABLE_TRANSACTION for f in flags):
        return False
    code = LITERAL_OR_COMMENT.sub(lambda m: '""' if m.group(1) else " ", java)
    return not TRANSACTION_USE.search(code)


class CheckUnavailable(RuntimeError):
    """The check could not run, which is neither a pass nor a fail."""


def missing_todos(sql: str, java: str) -> list[str]:
    """Categories that need a decision but have no TODO(migration) comment in the Java."""
    flags = patterns.scan(sql) + patterns.detect_multi_table_write(sql)
    needed = {f.category.value for f in flags if f.severity == Severity.REQUIRES_DECISION}
    return sorted(needed - set(TODO.findall(java)))


def compile_errors(java_path: Path) -> list[str]:
    """Compiles the file in a throwaway Maven project. An empty list means it compiled."""
    if not shutil.which("mvn"):
        raise CheckUnavailable("Maven (mvn) is not installed")
    with tempfile.TemporaryDirectory() as directory:
        # Maven reports resolved paths; on macOS the temp directory is a symlink.
        project = str(Path(directory).resolve())
        sources = Path(project, "src", "main", "java")
        sources.mkdir(parents=True)
        shutil.copy(java_path, sources / java_path.name)
        Path(project, "pom.xml").write_text(POM, encoding="utf-8")
        run = subprocess.run(["mvn", "-B", "-q", "compile"], cwd=project, capture_output=True, text=True)
    if run.returncode == 0:
        return []
    output = run.stdout + run.stderr
    errors = [line for line in output.splitlines() if ".java:" in line]
    if not errors:
        raise CheckUnavailable("Maven failed without a compile error:\n" + output[-1500:])
    return list(dict.fromkeys(line.replace(project + "/", "").removeprefix("[ERROR] ") for line in errors))
