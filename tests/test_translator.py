"""Translator reply handling, using a fake client. No API key needed."""

from types import SimpleNamespace

import pytest

from migrator.translator import ClaudeTranslator, TranslationError, migrate


def _translator(stop_reason: str, tool_input: dict) -> ClaudeTranslator:
    response = SimpleNamespace(
        content=[SimpleNamespace(type="tool_use", name="report_migration", input=tool_input)],
        stop_reason=stop_reason,
        usage=SimpleNamespace(input_tokens=1, output_tokens=1),
    )
    client = SimpleNamespace(messages=SimpleNamespace(create=lambda **_: response))
    return ClaudeTranslator(client=client)


@pytest.mark.parametrize(
    "stop_reason,tool_input",
    [
        ("max_tokens", {"translated_code": "class Partial {", "findings": []}),
        ("tool_use", {}),
    ],
)
def test_incomplete_reply_raises_instead_of_looking_clean(stop_reason, tool_input):
    with pytest.raises(TranslationError):
        migrate("job", "SELECT 1 FROM dual;", _translator(stop_reason, tool_input))


def test_over_length_finding_is_trimmed_not_fatal():
    finding = {"category": "other", "severity": "review", "explanation": "a" * 500, "source_snippet": "b" * 300}
    result = migrate(
        "job", "SELECT 1 FROM dual;", _translator("tool_use", {"translated_code": "c", "findings": [finding]})
    )
    assert len(result.flags[0].explanation) == 400
    assert len(result.flags[0].source_snippet) == 200
