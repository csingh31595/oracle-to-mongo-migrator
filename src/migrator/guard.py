"""
Records a translation's tests before they are first run, and later lists what
was removed or changed, so a test cannot be weakened without it showing.

It reports changes; it cannot tell whether a change is justified. The baseline
is an ordinary file, so it guards against quiet edits, not deliberate tampering:
compare the printed fingerprint with the one shown when it was recorded.
"""

from __future__ import annotations

import difflib
import hashlib
import json
import re
from pathlib import Path

BASELINE = "tests.baseline.json"
# Strings and char literals are matched so that "//" inside them is not a comment.
LITERAL_OR_COMMENT = re.compile(
    r'("""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])+\')|//[^\n]*|/\*[\s\S]*?\*/'
)
TEST_ANNOTATION = re.compile(r"@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b")


def _without_comments(java: str) -> str:
    return LITERAL_OR_COMMENT.sub(lambda m: m.group(1) or " ", java)


def _test_methods(java: str) -> tuple[dict[str, str], str]:
    """Splits comment-free source into its test methods and everything else."""
    # Same length as the source, with literals blanked so their braces do not count.
    masked = LITERAL_OR_COMMENT.sub(lambda m: "_" * len(m.group()), java)
    tests: dict[str, str] = {}
    shared, done = [], 0
    for annotation in TEST_ANNOTATION.finditer(masked):
        if annotation.start() < done:
            continue
        # Back up over earlier annotations, such as @Disabled, to the previous member.
        start = max(done, max(masked.rfind(c, 0, annotation.start()) for c in "{};") + 1)
        parens, braces, body = 0, 0, None
        for i in range(annotation.end(), len(masked)):
            char = masked[i]
            parens += (char == "(") - (char == ")")
            if parens:
                continue
            if char == "{":
                body = i if body is None else body
                braces += 1
            elif char == "}":
                braces -= 1
                if body is not None and braces == 0:
                    break
        if body is None or braces:
            break  # unbalanced source: leave the rest in the shared part
        name = re.search(r"\bvoid\s+(\w+)\s*\(", masked[start:body])
        key = name.group(1) if name else f"test at line {java.count(chr(10), 0, start) + 1}"
        while key in tests:
            key += "'"
        tests[key] = java[start : i + 1]
        shared.append(java[done:start])
        done = i + 1
    shared.append(java[done:])
    return tests, "".join(shared)


def _lines(text: str) -> list[str]:
    return [" ".join(line.split()) for line in text.splitlines() if line.strip()]


def watched_files(project: Path) -> dict[str, str]:
    """Test sources, plus the build files that decide which tests run."""
    found = {}
    for path in sorted(project.rglob("*")):
        relative = path.relative_to(project)
        if "target" in relative.parts or not path.is_file():
            continue
        is_test = path.suffix == ".java" and "src/test/" in relative.as_posix()
        if is_test or path.name in ("pom.xml", "run.sh"):
            found[relative.as_posix()] = path.read_text(encoding="utf-8")
    return found


def fingerprint(baseline: dict[str, str]) -> str:
    return hashlib.sha256(json.dumps(baseline, sort_keys=True).encode()).hexdigest()[:12]


def load(project: Path) -> dict[str, str] | None:
    path = project / BASELINE
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else None


def record(project: Path) -> tuple[list[str], dict[str, str]]:
    """Adds files not yet recorded. A recorded file is never replaced."""
    baseline = load(project) or {}
    added = {name: text for name, text in watched_files(project).items() if name not in baseline}
    baseline.update(added)
    (project / BASELINE).write_text(json.dumps(baseline, indent=1, sort_keys=True), encoding="utf-8")
    return list(added), baseline


def changes(baseline: dict[str, str], project: Path) -> list[str]:
    """One entry per removed or altered item, with a diff where it was altered."""
    now = watched_files(project)
    found = []

    def compare(label: str, before: str, after: str) -> None:
        diff = list(difflib.unified_diff(_lines(before), _lines(after), lineterm="", n=1))[2:]
        if diff:
            found.append("\n".join([f"CHANGED {label}"] + [f"    {line}" for line in diff]))

    for name, old in sorted(baseline.items()):
        if name not in now:
            found.append(f"REMOVED file {name}")
        elif not name.endswith(".java"):
            compare(name, old, now[name])
        else:
            old_tests, old_shared = _test_methods(_without_comments(old))
            new_tests, new_shared = _test_methods(_without_comments(now[name]))
            for test, body in old_tests.items():
                if test not in new_tests:
                    found.append(f"REMOVED test {test} ({name})")
                else:
                    compare(f"test {test} ({name})", body, new_tests[test])
            compare(f"shared code ({name})", old_shared, new_shared)
    return found
