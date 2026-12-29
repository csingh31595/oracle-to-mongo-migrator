"""The test guard: removed or changed tests must show."""

import pytest
from click.testing import CliRunner

from migrator import guard
from migrator.cli import main

ORIGINAL = '''class JobTest {
    static final String BRACE = "}";

    @Test
    void settles() {
        assertEquals("90", balance()); // fee taken
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void rolls_back(int n) {
        assertEquals(0, count(n));
    }

    static String balance() {
        return "90";
    }
}
'''


@pytest.fixture
def project(tmp_path):
    source = tmp_path / "src" / "test" / "java" / "JobTest.java"
    source.parent.mkdir(parents=True)
    source.write_text(ORIGINAL)
    (tmp_path / "pom.xml").write_text("<project/>")
    guard.record(tmp_path)
    return tmp_path, source


def _report(project_and_source, old, new):
    root, source = project_and_source
    assert ORIGINAL.count(old) == 1
    source.write_text(ORIGINAL.replace(old, new))
    return "\n".join(guard.changes(guard.load(root), root))


def test_unchanged_tests_report_nothing(project):
    assert guard.changes(guard.load(project[0]), project[0]) == []


def test_comments_layout_and_new_tests_are_ignored(project):
    assert _report(project, "// fee taken", "// reworded") == ""
    assert _report(project, "    static String", "    @Test\n    void extra() {}\n\n    static String") == ""


@pytest.mark.parametrize(
    "old,new,expected",
    [
        ('assertEquals("90", balance());', 'assertNotNull(balance());', "CHANGED test settles"),
        ('assertEquals("90", balance());', '// assertEquals("90", balance());', "CHANGED test settles"),
        ("    @Test\n", "    @Disabled\n    @Test\n", "CHANGED test settles"),
        ("assertEquals(0, count(n));", "", "CHANGED test rolls_back"),
        ("ints = {1, 2}", "ints = {1}", "CHANGED test rolls_back"),
        ('return "90";', 'return "0";', "CHANGED shared code"),
        ("    @Test\n    void settles() {", "    void settles() {", "REMOVED test settles"),
    ],
)
def test_weakening_is_reported(project, old, new, expected):
    assert expected in _report(project, old, new)


def test_build_file_change_and_removed_file_are_reported(project):
    root, source = project
    (root / "pom.xml").write_text("<project><skipTests/></project>")
    source.unlink()
    report = "\n".join(guard.changes(guard.load(root), root))
    assert "CHANGED pom.xml" in report and "REMOVED file src/test/java/JobTest.java" in report


def test_recording_again_does_not_replace_the_baseline(project):
    root, source = project
    source.write_text("class JobTest {}")
    added, _ = guard.record(root)
    assert added == []
    assert guard.changes(guard.load(root), root)


def test_command_exit_status(tmp_path):
    runner = CliRunner()
    assert runner.invoke(main, ["guard", str(tmp_path)]).exit_code == 2
    (tmp_path / "pom.xml").write_text("a")
    assert runner.invoke(main, ["guard", str(tmp_path), "--record"]).exit_code == 0
    assert runner.invoke(main, ["guard", str(tmp_path)]).exit_code == 0
    (tmp_path / "pom.xml").write_text("b")
    assert runner.invoke(main, ["guard", str(tmp_path)]).exit_code == 1
