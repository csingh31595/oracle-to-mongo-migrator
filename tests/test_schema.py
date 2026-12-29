from migrator.schema import AmbiguityFlag, Category, MigrationResult, Severity, Source


def flag(**overrides) -> AmbiguityFlag:
    defaults = dict(
        category=Category.SEQUENCE_IDENTITY,
        severity=Severity.REQUIRES_DECISION,
        source=Source.PATTERN_REGISTRY,
        explanation="test",
        source_snippet="order_seq.NEXTVAL",
    )
    defaults.update(overrides)
    return AmbiguityFlag(**defaults)


def test_needs_human_review_true_with_requires_decision_flag():
    result = MigrationResult(job_name="x", translated_code="", flags=[flag()], model="test")
    assert result.needs_human_review_before_shipping is True
    assert len(result.requires_decision_flags) == 1


def test_needs_human_review_false_with_only_review_severity():
    result = MigrationResult(
        job_name="x", translated_code="", flags=[flag(severity=Severity.REVIEW)], model="test"
    )
    assert result.needs_human_review_before_shipping is False


def test_flags_from_registry_filters_by_source():
    result = MigrationResult(
        job_name="x",
        translated_code="",
        flags=[flag(source=Source.PATTERN_REGISTRY), flag(source=Source.MODEL)],
        model="test",
    )
    assert len(result.flags_from_registry) == 1
    assert result.flags_from_registry[0].source == Source.PATTERN_REGISTRY


def test_no_flags_means_no_review_needed():
    result = MigrationResult(job_name="x", translated_code="", flags=[], model="test")
    assert result.needs_human_review_before_shipping is False
    assert result.flags_from_registry == []
