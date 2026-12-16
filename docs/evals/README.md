# Evals

`./gradlew evalStudy` writes four files under `build/eval-report/`:

| File | What it contains |
|---|---|
| `report.md`, `report.html` | Header, model × job table, per-case rows, routing advice. The detailed report may include short output snippets. It stays in `build/` and is not committed. |
| `summary.md`, `summary.json` | Numbers only: case id, language, kind, status, and the metrics. No note text, no transcription, no question, no answer. |

To keep a run in git, copy `summary.md` by hand to `docs/evals/YYYY-MM-DD-<label>.md`. Do not copy `report.md`. Do not commit `build/eval-report/`.

Sample folders live outside the repo (`EVAL_SAMPLES_DIR`). `eval-samples/` is gitignored in case a folder is created at the repo root. A folder whose name starts with `_` or `.` is skipped, so `_template` can sit next to real cases.

The command, the environment variables and the case format are in the README section **Evals**.

The routing table in the report is advisory. It does not change `LlmDefaults`.
