"""The mechanical translation checks. No Maven or API key needed."""

from types import SimpleNamespace

import pytest
from click.testing import CliRunner

from migrator import check
from migrator.cli import main

SQL = "INSERT INTO orders (id) VALUES (order_seq.NEXTVAL);"


@pytest.mark.parametrize(
    "java",
    [
        "// TODO(migration): [sequence_identity] choose an id",
        "/**\n * TODO(migration): [sequence_identity] choose an id\n */",
    ],
)
def test_todo_in_a_comment_counts(java):
    assert check.missing_todos(SQL, java) == []


@pytest.mark.parametrize(
    "java",
    [
        "class Job {}",
        "// TODO(migration): [rowid_usage] wrong category",
        'String s = "TODO(migration): [sequence_identity]";',
    ],
)
def test_missing_todo_is_reported(java):
    assert check.missing_todos(SQL, java) == ["sequence_identity"]


def test_review_only_findings_need_no_todo():
    assert check.missing_todos("l_amount NUMBER(10,2);", "class Job {}") == []


def _run_compile(monkeypatch, tmp_path, returncode, stdout):
    monkeypatch.setattr(check.shutil, "which", lambda _: "/usr/bin/mvn")
    monkeypatch.setattr(
        check.subprocess, "run", lambda *a, **k: SimpleNamespace(returncode=returncode, stdout=stdout, stderr="")
    )
    java = tmp_path / "Job.java"
    java.write_text("class Job {}")
    return check.compile_errors(java)


def test_compile_error_is_returned(monkeypatch, tmp_path):
    errors = _run_compile(monkeypatch, tmp_path, 1, "[ERROR] /x/Job.java:[1,2] ';' expected\n")
    assert errors == ["/x/Job.java:[1,2] ';' expected"]


def test_maven_failure_is_not_reported_as_a_result(monkeypatch, tmp_path):
    with pytest.raises(check.CheckUnavailable):
        _run_compile(monkeypatch, tmp_path, 1, "[ERROR] Could not resolve dependencies\n")


@pytest.mark.parametrize("java,status", [("// TODO(migration): [sequence_identity] x", 0), ("class Job {}", 1)])
def test_command_exit_status(tmp_path, java, status):
    (tmp_path / "job.sql").write_text(SQL)
    (tmp_path / "Job.java").write_text(java)
    # SQL here has no CREATE statement, so the name check is skipped.
    args = ["check", "--sql", str(tmp_path / "job.sql"), "--java", str(tmp_path / "Job.java"), "--no-compile"]
    assert CliRunner().invoke(main, args).exit_code == status


@pytest.mark.parametrize(
    "sql,name",
    [
        ("CREATE OR REPLACE PROCEDURE renew_subscriptions(p IN DATE) AS", "RenewSubscriptions"),
        ("create function app.GET_TOTAL return number is", "GetTotal"),
        ("-- header\nCREATE TRIGGER orders_audit_trg\nAFTER UPDATE ON orders", "OrdersAuditTrg"),
        ("SELECT 1 FROM dual;", None),
    ],
)
def test_expected_class_name(sql, name):
    assert check.expected_class_name(sql) == name


@pytest.mark.parametrize("file_name,status", [("RenewSubscriptions.java", 0), ("RenewSubscriptionsJob.java", 1)])
def test_command_enforces_class_name(tmp_path, file_name, status):
    (tmp_path / "job.sql").write_text("CREATE OR REPLACE PROCEDURE renew_subscriptions AS BEGIN NULL; END;")
    (tmp_path / file_name).write_text("class X {}")
    args = ["check", "--sql", str(tmp_path / "job.sql"), "--java", str(tmp_path / file_name), "--no-compile"]
    assert CliRunner().invoke(main, args).exit_code == status


@pytest.mark.parametrize(
    "java,found",
    [
        ("tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NEVER);", ["NEVER"]),
        ("@Transactional(propagation = Propagation.SUPPORTS)", ["SUPPORTS"]),
        ("tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);", []),
        ("tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);", []),
        ("// never use PROPAGATION_NEVER here", []),
    ],
)
def test_non_transactional_settings(java, found):
    assert check.non_transactional_settings(java) == found


def test_command_fails_on_non_transactional_setting(tmp_path):
    (tmp_path / "job.sql").write_text("SELECT 1 FROM dual;")
    (tmp_path / "Job.java").write_text("x = PROPAGATION_NEVER;")
    args = ["check", "--sql", str(tmp_path / "job.sql"), "--java", str(tmp_path / "Job.java"), "--no-compile"]
    assert CliRunner().invoke(main, args).exit_code == 1


TWO_TABLES = "UPDATE orders SET a = 1; UPDATE stock SET b = 2;"


@pytest.mark.parametrize(
    "java",
    [
        "transaction.execute(status -> run());",
        "new TransactionTemplate(manager).executeWithoutResult(status -> run());",
        "txTemplate.execute(status -> run());",
        "@Transactional\npublic void run() {}",
        "session.withTransaction(() -> run());",
        "session.startTransaction(); run(); session.commitTransaction();",
    ],
)
def test_transaction_use_counts(java):
    assert not check.missing_transaction(TWO_TABLES, java)


@pytest.mark.parametrize(
    "java",
    [
        "mongo.updateFirst(a, b, \"orders\"); mongo.updateFirst(c, d, \"stock\");",
        "import org.springframework.transaction.annotation.Transactional;",
        "private final TransactionTemplate transaction;",
        "// @Transactional",
        "log.info(\"@Transactional\");",
    ],
)
def test_multi_table_job_without_transaction_is_reported(java):
    assert check.missing_transaction(TWO_TABLES, java)


def test_single_table_job_needs_no_transaction():
    assert not check.missing_transaction("UPDATE orders SET a = 1;", "class Job {}")


def test_command_fails_without_transaction(tmp_path):
    (tmp_path / "job.sql").write_text(TWO_TABLES)
    (tmp_path / "Job.java").write_text("// TODO(migration): [multi_table_transaction] decide")
    args = ["check", "--sql", str(tmp_path / "job.sql"), "--java", str(tmp_path / "Job.java"), "--no-compile"]
    result = CliRunner().invoke(main, args)
    assert result.exit_code == 1
    assert "runs no transaction" in result.output
