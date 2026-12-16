# Evals

`./gradlew evalStudy` writes four files under `build/eval-report/`:

| File | What it contains |
|---|---|
| `report.md`, `report.html` | Header, model × job table, per-case rows, per-answer grades, routing advice. The detailed report may include short output snippets. It stays in `build/` and is not committed. |
| `summary.md`, `summary.json` | Numbers only: case id, language, kind, status, metrics, and per-answer grade numbers (index, expected score, score, verdicts). No note text, no transcription, no question, no answer. |

**Ask grounded** is the share of questions answered from the notes, with at least one citation found in the extracted pages. It does not compare citations to `expectedText`. The judge's supported rate is a separate column.

The model × job metric columns, and the routing table, use paired cases: a case counts when every model has an OK row for that job. **N paired** is that count. **N all** and **Cost all** keep every finished row.

`EVAL_EMBEDDINGS` defaults to `openai`. `hash` records ask as NA (`ask needs EVAL_EMBEDDINGS=openai`) because those vectors do not pass the similarity gate.

To keep a run in git, copy `summary.md` by hand to `docs/evals/YYYY-MM-DD-<label>.md`. Do not copy `report.md`. Do not commit `build/eval-report/`.

Sample folders live outside the repo (`EVAL_SAMPLES_DIR`). `eval-samples/` is gitignored in case a folder is created at the repo root. A folder whose name starts with `_` or `.` is skipped, so `_template` can sit next to real cases.

The command, the environment variables and the case format are in the README section **Evals**.

The routing table in the report is advisory. It does not change `LlmDefaults`.
