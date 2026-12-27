#!/usr/bin/env bash
# Приоритет archive_command на РАБОТАЮЩЕЙ ячейке (0138).
#   ENV_FILE=… ops/archive-command-guard.sh
#   ops/archive-command-guard.sh --selftest
# 0 — расхождения из-за аргумента нет; 1 — auto.conf игнорируется;
# 2 — проверка не выполнена. Ни команды, ни значения из конфигурации не
# печатаем: archive_command может содержать реквизиты внешнего хранилища.
# Проверка только читает; reload и ALTER SYSTEM здесь недопустимы.
set -euo pipefail
SELF="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
ROOT="$(cd "$(dirname "$SELF")/.." && pwd)"
cd "$ROOT"

selftest() {
    local stub out rc expected mode
    mkdir -p .scratch
    stub=$(mktemp "$ROOT/.scratch/archive-command-dc.XXXXXX")
    trap 'rm -f "$stub"' RETURN
    cat > "$stub" <<'STUB'
#!/bin/sh
case "$*" in
  *pg_file_settings*pg_settings*) ;;
  *) exit 91 ;;
esac
[ "$ARCHIVE_TEST_STATE" != refused ] || exit 1
printf '%s\n' "$ARCHIVE_TEST_STATE"
STUB
    chmod +x "$stub"
    for mode in ignored absent equal other-source invalid refused nonsense ''; do
        expected=0
        case "$mode" in ignored) expected=1;; invalid|refused|nonsense|'') expected=2;; esac
        rc=0
        out=$(ARCHIVE_TEST_STATE="$mode" DC="$stub" ENV_FILE=/dev/null DB_USER=test \
            bash "$SELF" 2>&1) || rc=$?
        if [ "$rc" != "$expected" ]; then
            printf 'Самопроверка: %s — ожидался код %s, получен %s\n' "$mode" "$expected" "$rc" >&2
            return 1
        fi
        case "$expected" in
            1) [[ "$out" == *'auto.conf игнорируется, потому что задано аргументом'* ]] || return 1 ;;
            2) [[ "$out" == *'НЕ ВЫПОЛНЕНА'* ]] || return 1 ;;
        esac
    done
    printf 'Самопроверка archive_command: 8 исходов проверены\n'
}
case "${1:-}" in
    --selftest) selftest; exit 0 ;;
    '') ;;
    *) echo "Неизвестный аргумент: $1" >&2; exit 2 ;;
esac
# Общая функция сохраняет одинаковое разрешение абсолютного и относительного
# пути с остальными скриптами ячейки, без очередной копии правила.
. ops/env-file.sh
ENV_FILE="${ENV_FILE:-.env}"
if ! env_file_source "$ENV_FILE"; then
    echo 'Проверка приоритета archive_command НЕ ВЫПОЛНЕНА: файл окружения не прочитан' >&2
    exit 2
fi
if [ -z "${DB_USER:-}" ]; then
    echo 'Проверка приоритета archive_command НЕ ВЫПОЛНЕНА: не задан DB_USER' >&2
    exit 2
fi
DC="${DC:-docker compose}"
COMPOSE_FILE="${COMPOSE_FILE:-docker-compose.prod.yml}"
# pg_file_settings разбирает файл средствами самой базы: кавычки, повторы
# и порядок seqno нельзя надёжно восстановить grep-ом по auto.conf.
# applied не используем: оно описывает разбор файла, а источник действующего
# значения показывает pg_settings.source. Последняя запись сравнивается даже
# ДО reload — именно так выявляется успешный ALTER SYSTEM без эффекта.
SQL="WITH auto AS (
    SELECT setting, error
    FROM pg_file_settings
    WHERE name = 'archive_command'
      AND sourcefile = current_setting('data_directory') || '/postgresql.auto.conf'
    ORDER BY seqno DESC LIMIT 1
)
SELECT CASE
    WHEN EXISTS (SELECT 1 FROM pg_file_settings
        WHERE sourcefile = current_setting('data_directory') || '/postgresql.auto.conf'
          AND error IS NOT NULL) THEN 'invalid'
    WHEN NOT EXISTS (SELECT 1 FROM auto) THEN 'absent'
    WHEN current_setting('archive_command') = (SELECT setting FROM auto) THEN 'equal'
    WHEN source = 'command line' THEN 'ignored'
    ELSE 'other-source'
END FROM pg_settings WHERE name = 'archive_command';"
state=""
if ! state=$($DC -f "$COMPOSE_FILE" --project-directory "$ROOT" --env-file "$ENV_FILE" \
    exec -T postgres psql -X -v ON_ERROR_STOP=1 -U "$DB_USER" -d postgres -tAqc "$SQL" 2>/dev/null); then
    echo 'Проверка приоритета archive_command НЕ ВЫПОЛНЕНА: база не ответила или нет прав на pg_file_settings' >&2
    exit 2
fi
case "$state" in
    ignored)
        echo 'archive_command: значение из auto.conf игнорируется, потому что задано аргументом командной строки.' >&2
        echo 'ALTER SYSTEM SET не меняет действующую команду. Исправление — в command postgres в compose; пересоздание контейнера останавливает базу, его выполняет человек в согласованное окно.' >&2
        exit 1 ;;
    absent|equal)
        echo 'archive_command: расхождения с auto.conf из-за аргумента запуска нет (это не проверка доставки WAL).'
        exit 0 ;;
    other-source)
        echo 'archive_command: значения различаются, но источник не аргумент запуска; проверьте reload и pg_settings (доставка WAL не проверялась).'
        exit 0 ;;
    *)
        echo 'Проверка приоритета archive_command НЕ ВЫПОЛНЕНА: настройка в файле ошибочна или ответ базы не распознан' >&2
        exit 2 ;;
esac
