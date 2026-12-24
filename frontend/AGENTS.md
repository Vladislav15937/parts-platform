# Codex: frontend

Общие инструкции — корневой `AGENTS.md`; перевод механизмов — `docs/codex.md`.
Перед изменениями здесь прочитай `frontend/CLAUDE.md` целиком и темы, выбранные `tools/codex-context.py` по реальным путям. Это компактный контракт; исторический снимок не загружается автоматически.
Правила экранов: прочитай `docs/frontend-rules.md`. Проверки из `frontend/`: `npm test`, `npm run build`.

Из корня: `python3 tools/codex-context.py frontend/<файл>`.
Если запуск сделан из другого cwd, сначала найди корень через `git rev-parse --show-toplevel`; пути документов указаны от него.
