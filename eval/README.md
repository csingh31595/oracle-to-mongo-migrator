# Eval harness

## Running it

```bash
# Registry-only check (no API key) — a real regression test, must be 100%
python eval/run_eval.py --mode scripted

# Real eval against the live Claude API — costs tokens, needs ANTHROPIC_API_KEY
python eval/run_eval.py --mode live
```

## Why "scripted mode" still matters without an LLM in the loop

Scripted mode is not only a test of the harness. It is also a meaningful
check on its own: it validates the deterministic pattern registry
(`patterns.py`) against real, full labeled job files — not just isolated
snippets like `tests/test_patterns.py`. This is exactly the mode that
caught a real bug during development (see `results/EVAL_RESULTS.md`):
the registry false-positived on two jobs because of trigger-definition
and MERGE syntax that isolated unit-test snippets hadn't happened to
include.

## Adding a new labeled job

1. Write a realistic `.sql` file under `eval/labeled_jobs/` — a real
   procedure or trigger body, not a contrived one-liner (the actual bug
   found here only showed up against realistic surrounding syntax).
2. Add the matching `.json` label:
   ```json
   {
     "job_name": "procedure_or_trigger_name",
     "description": "What this job does and why it's a useful test case.",
     "expected_registry_categories": ["category_one", "category_two"],
     "should_require_decision": true
   }
   ```
3. Run `python eval/run_eval.py --mode scripted` — if registry accuracy
   drops below 100%, that's either a real bug in `patterns.py` or a
   labeling mistake in your new `.json` file. Debug by running
   `patterns.scan()` directly against the new `.sql` file and comparing
   output to what you expected, the same way the original bug here was
   diagnosed — don't just adjust the label to match whatever the code
   currently outputs.
