#!/usr/bin/env bash
# Резервное копирование ячейки.
#
#   ops/backup.sh [файл-окружения]
#   ops/backup.sh --selftest        # проверка самих проверок, без docker
#
# Схема-на-арендатора выбиралась ради одного: восстановить одного клиента,
# не трогая остальных. Поэтому каждый арендатор выгружается отдельным дампом,
# а не куском общего. Из кластерного дампа поднять одного клиента можно только
# подняв всех — то есть остановив ячейку.
#
# Общие схемы (public с реестром и catalog со справочниками) идут отдельным
# файлом: без них дамп арендатора не развернуть, а дублировать 800 КБ
# справочника в каждый из двухсот дампов незачем.
#
# Фотографии копируются зеркалом рядом с наборами, а не внутрь каждого:
# у одного клиента их под сотню тысяч, и датированный слепок каждой ночью
# кончился бы забитым диском. Зеркало общее на все наборы и под уборку
# по сроку не попадает — из него ничего не удаляется вовсе.
#
# Локальная копия защищает от удаления и от порчи данных, но не от гибели
# диска: и дампы, и зеркало снимков лежат на той же машине, что и ячейка.
# Поэтому в конце — офсайт: копия наружу, на другой хост или в другой бакет
# (шаг «Офсайт», включается переменной OFFSITE_REMOTE). Без него потеря диска
# уносит клиента вместе с его бэкапом — ровно тот случай, ради которого
# схему-на-арендатора и выбирали.
#
# Дампы содержат хеши паролей сотрудников и зашифрованные ключи кабинетов.
# Хранить их надо с той же осторожностью, что и саму базу; ключ шифрования
# держите ОТДЕЛЬНО от бэкапа — вместе они дают то же, что открытый текст.
#
# Файл окружения выбирается переменной ENV_FILE — одинаково у всех трёх
# скриптов. Позиция аргумента у них разная (набор, схема), и запоминать,
# какой по счёту здесь env, — ровно тот способ однажды снять бэкап одной
# ячейки, а проверить другой:
#
#   ENV_FILE=.env.cell02 ops/backup.sh
#   ENV_FILE=.env.cell02 ops/verify-backup.sh
#
set -euo pipefail
cd "$(dirname "$0")/.."
. ops/photo-mirror.sh

# Разбор флагов (задача 0237). Прежде позиционный аргумент становился ИМЕНЕМ
# файла окружения без разбора, и `--selftest` или `--apply` молча превращались
# в имя файла: файла нет, окружение берётся из среды — и шёл настоящий прогон
# снятия копии. Любой аргумент с дефисом, кроме --selftest, отбивается словами
# и кодом 2; образец — ops/restore-pitr.sh.
SELFTEST=0
case "${1:-}" in
    --selftest) SELFTEST=1; shift ;;
    -*) printf 'Неизвестный флаг: %s\nИспользование: %s [файл-окружения] | --selftest\n' "$1" "$0" >&2
        exit 2 ;;
esac
if [ "$#" -gt 1 ]; then
    printf 'Лишние аргументы: %s\nИспользование: %s [файл-окружения] | --selftest\n' "$*" "$0" >&2
    exit 2
fi

# Проверки по следу: дамп открывается, снимков не меньше, чем в хранилище.
. ops/backup-checks.sh

# --- проверка самих проверок (задача 0237) -----------------------------------
# Без docker, ячейки и дампов: оглавление дампа подменяется заглушкой, файлы
# кладутся во временный каталог. Каждый случай утверждает КРАСНОЕ на подделке,
# а не только зелёное на здоровом: проверка, не краснеющая на дефекте, хуже
# отсутствующей.
SELF="$0"
selftest() {
    local bad=0 out rc d
    tmp="$(mktemp -d)"
    # FAKE не local: ловушка EXIT срабатывает, когда функции уже нет (урок 0151).
    FAKE=""
    trap 'rm -rf "${tmp:-}"; rm -f "${FAKE:-}"' EXIT
    echo "Самопроверка ops/backup.sh"

    pass() { printf '  ✓ %s\n' "$1"; }
    flunk() { printf '\033[1;31m  ✗ %s\033[0m\n' "$1"; bad=1; }
    # Подстрока ищется `case`, а не `printf | grep -q`: grep -q выходит на
    # первом совпадении, printf пишет дальше в закрытую трубу — «Broken pipe»,
    # и под pipefail совпадение читается как отсутствие (замер в ubuntu:24.04:
    # 26 отказов из 500 на теле скрипта; поймано задачей CI «Часы вперёд»).
    says() { case "$1" in *"$2"*) return 0 ;; esac; return 1; }

    # Заглушка `pg_restore -l`: настоящая читает файл со stdin и отказывает на
    # не-дампе. Сверено с настоящей 15 октября 2026 (postgres:16-alpine):
    # пустой файл — «input file is too short», текст — «does not appear to be
    # a valid archive», оба код 1; у дампа схемы — строки «TABLE s1 t».
    fake_toc() {
        local data
        data=$(cat)
        case "$data" in
            PGDMP*NOTABLES*) printf '; Selected TOC Entries:\n6; 2615 16384 SCHEMA - s1 owner\n' ;;
            PGDMP*) printf '; Selected TOC Entries:\n6; 2615 16384 SCHEMA - s1 owner\n216; 1259 16385 TABLE s1 t owner\n3444; 0 16385 TABLE DATA s1 t owner\n' ;;
            '') echo 'pg_restore: error: input file is too short (read 0, expected 5)' >&2; return 1 ;;
            *)  echo 'pg_restore: error: input file does not appear to be a valid archive' >&2; return 1 ;;
        esac
    }
    DUMP_TOC_CMD=fake_toc

    # 1. Дамп: здоровый проходит; пустой файл, текст вместо custom, дамп без
    #    таблиц и отсутствующий файл — каждый красный СВОИМ словом.
    printf 'PGDMP real' > "$tmp/ok.dump"
    : > "$tmp/empty.dump"
    printf 'это не дамп\n' > "$tmp/text.dump"
    printf 'PGDMP NOTABLES' > "$tmp/notables.dump"
    if dump_check "$tmp/ok.dump" && [ "$DUMP_TABLES" = 1 ]; then
        pass "здоровый дамп проходит, таблицы посчитаны"
    else flunk "здоровый дамп отбит: $DUMP_WHY"; fi
    if ! dump_check "$tmp/empty.dump" && says "$DUMP_WHY" 'пуст'; then
        pass "пустой файл нужного имени — красный: $DUMP_WHY"
    else flunk "пустой файл обязан краснеть словом «пуст» (получено: $DUMP_WHY)"; fi
    if ! dump_check "$tmp/text.dump" && says "$DUMP_WHY" 'не открывается как дамп' \
       && says "$DUMP_WHY" 'valid archive'; then
        pass "текст вместо custom — красный, причина pg_restore показана"
    else flunk "текст вместо дампа обязан краснеть «не открывается» с причиной (получено: $DUMP_WHY)"; fi
    if ! dump_check "$tmp/notables.dump" && says "$DUMP_WHY" 'нет таблиц'; then
        pass "оглавление без таблиц — красный: $DUMP_WHY"
    else flunk "дамп без таблиц обязан краснеть «нет таблиц» (получено: $DUMP_WHY)"; fi
    if ! dump_check "$tmp/net.dump" && says "$DUMP_WHY" 'файла нет'; then
        pass "отсутствующий файл — красный"
    else flunk "отсутствующий файл обязан краснеть (получено: $DUMP_WHY)"; fi

    # 2. Снимки: ноль при непустом хранилище — красный (каталог отнят или путь
    #    опечатан); ноль при нуле — законная пустая ячейка; недокопировано —
    #    красный; хранилище не ответило — красный иным словом.
    if photo_check 120 120 && photo_check 0 0 && photo_check 100 130; then
        pass "полная копия, пустая ячейка и копия с запасом проходят"
    else flunk "здоровые исходы сбора снимков отбиты: $PHOTO_WHY"; fi
    if ! photo_check 120 0 && says "$PHOTO_WHY" '0 файлов' && says "$PHOTO_WHY" 'опечатан'; then
        pass "0 файлов при 120 в хранилище — красный, а не «снимков: 0»"
    else flunk "ноль при непустом хранилище обязан краснеть (получено: $PHOTO_WHY)"; fi
    if ! photo_check 120 90 && says "$PHOTO_WHY" 'недокопировало'; then
        pass "90 из 120 — красный: $PHOTO_WHY"
    else flunk "недокопированное зеркало обязано краснеть (получено: $PHOTO_WHY)"; fi
    if ! photo_check "" 5 && says "$PHOTO_WHY" 'не ответило'; then
        pass "хранилище не ответило — красный иными словами, не «0»"
    else flunk "молчание хранилища обязано краснеть «не ответило» (получено: $PHOTO_WHY)"; fi

    # 3. Чужой флаг отбивается словами и кодом 2, а не становится именем файла.
    for d in --apply --dry-run -x; do
        set +e; out=$(ENV_FILE=/dev/null bash "$SELF" "$d" 2>&1); rc=$?; set -e
        if [ "$rc" = 2 ] && says "$out" 'Неизвестный флаг'; then
            pass "$d отбит: код 2, слова"
        else flunk "$d обязан давать код 2 и «Неизвестный флаг» (код $rc): $(printf '%s' "$out" | head -1)"; fi
    done
    set +e; out=$(ENV_FILE=/dev/null bash "$SELF" a b 2>&1); rc=$?; set -e
    if [ "$rc" = 2 ] && says "$out" 'Лишние аргументы'; then
        pass "лишние аргументы отбиты: код 2"
    else flunk "два аргумента обязаны давать код 2 (код $rc)"; fi

    # 4. Проводка: проверки не просто существуют, а ЗВАНЫ. Рядом возврат
    #    дефекта — копия скрипта без вызова обязана валить свою самопроверку.
    #    Копия живёт в .scratch/ (единственное место подделок, docs/agent-workflow.md)
    #    на той же глубине, что ops/: `cd "$(dirname "$0")/.."` уводит её в корень.
    if [ "${BACKUP_SELFTEST_CHILD:-}" != 1 ]; then
        plant() {   # $1 — что заменить, $2 — на что
            mkdir -p .scratch
            FAKE=".scratch/backup-fake.sh"
            python3 - "$SELF" "$FAKE" "$1" "$2" <<'PY'
import sys
src, dst, old, new = sys.argv[1:5]
t = open(src, encoding="utf-8").read()
# Подделка ложится только в ТЕЛО скрипта после самопроверки: тексты, которые
# она ищет, стоят и внутри самой самопроверки, и первая замена попала бы туда.
m1 = "\n" + "# --- проверка самих проверок"
m2 = "\n" + "if [ \"$SELFTEST\" = 1 ]; then selftest"
a, b = t.index(m1), t.index(m2)
pre, mid, post = t[:a], t[a:b], t[b:]
if old in pre:
    pre = pre.replace(old, new, 1)
else:
    assert old in post, "подделка не легла — изменилось место: " + old[:60]
    post = post.replace(old, new, 1)
open(dst, "w", encoding="utf-8").write(pre + mid + post)
PY
            bash -n "$FAKE"
        }
        child() {
            set +e
            BACKUP_SELFTEST_CHILD=1 ENV_FILE=/dev/null bash "$FAKE" --selftest >"$tmp/fake.log" 2>&1
            rc=$?
            set -e
        }
        forge() {   # $1 — название, $2 — что заменить, $3 — на что, $4 — слово в отказе
            plant "$2" "$3"
            child
            if [ "$rc" != 0 ] && grep -qF -- "$4" "$tmp/fake.log"; then
                pass "подделка «$1» валит самопроверку"
            else
                flunk "подделка «$1» не уронила самопроверку (код $rc, ждали «$4»)"
                sed 's/^/      /' "$tmp/fake.log" | tail -5
            fi
        }
        forge "общий дамп не проверяется" \
            'dump_check "$OUT/shared.dump" || fail "shared.dump негоден: $DUMP_WHY"' 'true' \
            'не зовёт dump_check для shared.dump'
        forge "дамп арендатора не проверяется" \
            'dump_check "$OUT/$schema.dump" || fail "$schema.dump негоден: $DUMP_WHY"' 'true' \
            'не зовёт dump_check для дампа арендатора'
        forge "снимки не сверяются" \
            'if photo_check "$PHOTO_SRC" "$PHOTO_LOCAL"; then' 'if true; then' \
            'не зовёт photo_check'
        forge "итоговый код не учитывает снимки" \
            '[ "$PHOTO_FAILED" = 0 ] || exit 1' 'true' \
            'итогового exit 1'
        forge "красные снимки всё же ставят отметку" \
            '    PHOTO_FAILED=1
' '    PHOTO_FAILED=1
    mark_success partsflow_photo_backup_success_timestamp_seconds
' \
            'отметку снимков'
        forge "флаг снова становится именем файла" \
            '-*) printf '"'"'Неизвестный флаг' '--zzz) printf '"'"'Неизвестный флаг' \
            'обязан давать код 2'
    fi

    # 5. Проводка в самом скрипте: нужные вызовы стоят. Смотрим на тело после
    #    самопроверки — внутри неё те же строки стоят образцами и нашлись бы всегда.
    BODY=$(sed -n '/^if \[ "\$SELFTEST" = 1 \]/,$p' "$SELF")
    if says "$BODY" 'dump_check "$OUT/shared.dump"'; then
        pass "общий дамп проверяется оглавлением"
    else flunk "ops/backup.sh не зовёт dump_check для shared.dump"; fi
    if says "$BODY" 'dump_check "$OUT/$schema.dump"'; then
        pass "дамп арендатора проверяется оглавлением"
    else flunk "ops/backup.sh не зовёт dump_check для дампа арендатора"; fi
    if says "$BODY" 'photo_check "$PHOTO_SRC" "$PHOTO_LOCAL"'; then
        pass "снимки сверяются с хранилищем"
    else flunk "ops/backup.sh не зовёт photo_check"; fi
    # Хвост: красные снимки не ставят отметку и дают итоговый код 1. Обе половины
    # решения — отдельные случаи: без них подделка «exit 1 заменён на true» и
    # «отметка поставлена и в красной ветке» оставляли самопроверку зелёной.
    # awk дочитывает вход до конца (без exit): ранний выход — та же закрытая
    # труба, что у grep -q выше.
    RED_BRANCH=$(printf '%s\n' "$BODY" | awk '/^    PHOTO_FAILED=1$/ {on=1} on && !done {print} on && /^fi$/ {done=1}')
    if [ -n "$RED_BRANCH" ] && ! says "$RED_BRANCH" 'mark_success'; then
        pass "ветка красных снимков не ставит отметку снимков"
    else flunk "красные снимки не должны ставить отметку снимков (ветка PHOTO_FAILED=1 пуста или зовёт mark_success): отметку снимков ставит только зелёная ветка"; fi
    if says "$BODY" '[ "$PHOTO_FAILED" = 0 ] || exit 1'; then
        pass "итоговый код 1 при красных снимках"
    else flunk "после красных снимков нет итогового exit 1"; fi

    if [ "$bad" != 0 ]; then
        printf '\033[1;31mСамопроверка ops/backup.sh: ЕСТЬ ОШИБКИ\033[0m\n'
        return 1
    fi
    printf '\033[1;32mСамопроверка ops/backup.sh: всё сошлось\033[0m\n'
}
if [ "$SELFTEST" = 1 ]; then selftest; exit $?; fi

ENV_FILE="${1:-${ENV_FILE:-.env}}"
[ -f "$ENV_FILE" ] && set -a && . "$ENV_FILE" && set +a

COMPOSE="docker compose -f docker-compose.prod.yml --env-file $ENV_FILE"
DB_USER="${DB_USER:?укажите DB_USER}"
# Оглавление дампа читается ВНУТРИ контейнера: клиентских утилит на хосте нет,
# а версия pg_restore обязана совпадать с версией pg_dump, снявшего файл.
DUMP_TOC_CMD="$COMPOSE exec -T postgres pg_restore -l"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
# Каталог свой на каждую ячейку: два комплекта дампов в одной папке
# различались бы только временем снятия, и восстановление пошло бы не туда.
BACKUPS="${BACKUP_DIR:-./backups/${APP_CELL:-cell01}}"
OUT="$BACKUPS/$STAMP"
KEEP_DAYS="${BACKUP_KEEP_DAYS:-14}"

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$1"; }
ok()   { printf '\033[1;32m    %s\033[0m\n' "$1"; }
fail() { printf '\033[1;31m    ОШИБКА: %s\033[0m\n' "$1"; exit 1; }

# База, в которой работают люди, — база сборки под трафиком. С первой выкладки
# копией (задача 0112) это уже не «parts»: у каждой сборки своя база, а прежняя
# остаётся рядом замороженной. Дамп литерала «parts» тихо снимал бы эту
# замороженную — отметка «бэкап снят» ставилась бы каждую ночь, а клиента
# вернуть было бы не из чего. Имя спрашивается у ops/switch-build.sh —
# единственного места, которое читает его так же, как compose.
DB_NAME=$(ENV_FILE="$ENV_FILE" ops/switch-build.sh --current-db) \
    || fail "не узнать базу сборки под трафиком (ops/switch-build.sh --current-db)"

psql_() { $COMPOSE exec -T postgres psql -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 "$@"; }

# Числа для сверки: список агрегатов, слово-метка описи и SQL — один на два
# файла (задача 0244). Их пишет этот скрипт, а читает ops/verify-backup.sh;
# довод, почему оракул рождается здесь, а не берётся у живой базы на проверке,
# и почему замеров два, — в самом ops/backup-aggregates.sh.
. ops/backup-aggregates.sh

# Подтверждение офсайта — одно место на этот скрипт и на ops/wal-archive.sh
# (задача 0148): сам запрос живёт там, поэтому «спросить не вышло» нельзя
# потерять по дороге.
. ops/offsite-confirm.sh

# Снимок пяти агрегатов схемы: строки «метрика значение».
# Отказ запроса — не отказ бэкапа: дампы дороже чисел, поэтому возвращаем
# ненулевой код, а решает вызывающий (ниже он говорит об этом словами).
agg_snap() {   # $1 — схема
    local schema="$1" metric sql value out=""
    for metric in $(agg_names); do
        sql=$(agg_sql "$metric" "$schema") || return 1
        value=$(psql_ -tAc "$sql") || return 1
        out="$out$metric $value
"
    done
    printf '%s' "$out"
}

# Строки описи с числами и схемы, для которых их снять не удалось.
AGG_LINES=""
AGG_MISSING=""

# Отметка об успехе для наблюдения.
#
# Бэкап, который тихо перестал сниматься, обнаруживается в день, когда
# он понадобился. Опрашивать задачу по расписанию нельзя — между запусками
# процесса нет, — поэтому она сама кладёт время последнего успеха, а тревога
# смотрит на его возраст.
#
# Отметка ставится ПОСЛЕ всех шагов: поставленная в начале, она означала бы
# «запускался», а знать надо «получилось».
#
# Второй аргумент — метки отметки. Ими отметка отвечает не только на «бэкап
# снялся», но и на «по КАКОЙ базе»: имя боевой базы меняется с каждой выкладкой
# копией (задача 0112), а выкладка удаляет прежнюю базу только после бэкапа
# сменившей её (задача 0117). Отметка без имени базы означала бы «бэкап был» —
# в том числе бэкап позавчерашней базы, снятый до выкладки.
mark_success() {
    local metric="$1" labels="${2:-}"
    local url="${PUSHGATEWAY_URL:-http://localhost:9091}"
    if ! printf '# TYPE %s gauge\n%s%s %s\n' "$metric" "$metric" "$labels" "$(date -u +%s)" \
        | curl -sf --max-time 10 --data-binary @- "$url/metrics/job/backup" > /dev/null
    then
        # Не «выход с ошибкой»: бэкап-то снялся, и валить его из-за
        # недоступного наблюдения значит терять данные ради метрики.
        printf '\033[1;33m    Отметка в наблюдение не ушла — проверьте pushgateway\033[0m\n'
    fi
}


mkdir -p "$OUT"

step "Общие схемы: реестр арендаторов и справочники (база $DB_NAME)"
# --schema, а не весь кластер: роли и настройки сервера восстанавливает
# провижининг ячейки, а не бэкап данных.
$COMPOSE exec -T postgres pg_dump -U "$DB_USER" -d "$DB_NAME" \
    --format=custom --schema=public --schema=catalog \
    > "$OUT/shared.dump"
# Код возврата pg_dump говорит «вышел без ошибки», а не «получился дамп»:
# пустой файл нужного имени проходил зелёным. Спрашиваем оглавление (задача 0237).
dump_check "$OUT/shared.dump" || fail "shared.dump негоден: $DUMP_WHY"
ok "shared.dump — $(du -h "$OUT/shared.dump" | cut -f1), таблиц в оглавлении: $DUMP_TABLES"

step "Арендаторы"
# Берём из реестра, а не перечисляем схемы: схема без записи в реестре —
# это мусор от сорвавшегося провижининга, и восстанавливать его незачем.
TENANTS=$(psql_ -tAc "SELECT schema_name FROM public.tenant_registry
                      WHERE status IN ('ACTIVE','SUSPENDED') ORDER BY tenant_id")

if [ -z "$TENANTS" ]; then
    ok "арендаторов нет"
else
    for schema in $TENANTS; do
        # Числа для сверки снимаются ВОКРУГ дампа — до и после (задача 0244).
        # Проверка бэкапа сверяет развёрнутую копию с ними, а не с живой базой:
        # живая база к утру понедельника уже другая, и её движение красило
        # проверку на годной копии. Два замера, а не один, потому что pg_dump
        # держит свой снимок: запись между замером и снимком дала бы то же
        # ложное красное, только окном в секунды. Годным считается любое число
        # между замерами; на спокойной ячейке они равны.
        AGG_BEFORE=""
        AGG_AFTER=""
        AGG_BEFORE=$(agg_snap "$schema") || AGG_BEFORE=""

        # Каждый дамп согласован сам по себе: pg_dump держит снимок на время
        # одного вызова. Между арендаторами согласованности нет и не нужно —
        # их данные не пересекаются.
        $COMPOSE exec -T postgres pg_dump -U "$DB_USER" -d "$DB_NAME" \
            --format=custom --schema="$schema" > "$OUT/$schema.dump"
        dump_check "$OUT/$schema.dump" || fail "$schema.dump негоден: $DUMP_WHY"

        [ -z "$AGG_BEFORE" ] || AGG_AFTER=$(agg_snap "$schema") || AGG_AFTER=""
        if [ -n "$AGG_BEFORE" ] && [ -n "$AGG_AFTER" ]; then
            for metric in $(agg_names); do
                value_before=$(printf '%s\n' "$AGG_BEFORE" \
                    | awk -v m="$metric" '$1 == m { print $2; exit }')
                value_after=$(printf '%s\n' "$AGG_AFTER" \
                    | awk -v m="$metric" '$1 == m { print $2; exit }')
                [ -n "$value_before" ] && [ -n "$value_after" ] || continue
                AGG_LINES="$AGG_LINES$(agg_line "$schema" "$metric" "$value_before" "$value_after")
"
            done
        else
            # Громко: без чисел проверка бэкапа сверить копию не сможет
            # и честно скажет «не сверено». Бэкап при этом снят и лежит —
            # валить его из-за ненайденной таблицы значило бы терять данные
            # ради оракула.
            AGG_MISSING="$AGG_MISSING $schema"
            printf '\033[1;33m    числа для сверки по %s НЕ записаны — проверка бэкапа сверить копию не сможет\033[0m\n' \
                "$schema"
        fi
        ok "$schema — $(du -h "$OUT/$schema.dump" | cut -f1)"
    done
fi

step "Опись"
# Числа на момент снятия стоят ПОСЛЕ строк реестра, и это не вкусовщина:
# первые три строки описи ops/restore-cell.sh печатает человеку, а
# «арендаторов: N» читает оттуда же sed'ом — формат начала файла трогать нельзя.
{
    echo "снято: $STAMP"
    echo "база: $DB_NAME"
    echo "арендаторов: $(echo "$TENANTS" | grep -c . || true)"
    psql_ -tAc "SELECT tenant_id||' '||schema_name||' '||code||' '||status
                  FROM public.tenant_registry ORDER BY tenant_id"
    printf '%s' "$AGG_LINES"
    printf '\nбакет копии снимков: %s\n' "${S3_BACKUP_BUCKET:-не задан}"
} > "$OUT/manifest.txt"
if [ -n "$AGG_MISSING" ]; then
    printf '\033[1;33m    manifest.txt — БЕЗ чисел для сверки по схемам:%s\033[0m\n' "$AGG_MISSING"
else
    ok "manifest.txt — с числами на момент снятия ($(printf '%s' "$AGG_LINES" | grep -c . || true) строк)"
fi

step "Уборка старше $KEEP_DAYS дней"
# Отказ уборки глушился ЦЕЛИКОМ — и сообщение (`2>/dev/null`), и код возврата
# (`|| true`). Уборка, переставшая работать (сменились права на каталоге, том
# только на чтение), не оставляла ни строки: рядом печаталось только число
# оставшихся наборов, а порога у этого числа нет — то есть «14 наборов»
# и «140 наборов» читаются одинаково.
#
# Цена та же, что у непрокрученного журнала (0154): заполненный диск ячейки
# останавливает Postgres, а с ним архив WAL и точку возврата ВСЕХ её
# арендаторов. Поэтому отказ называется словами и меняет код возврата —
# но не валит бэкап здесь же: дампы уже сняты, а ниже остались снимки
# и офсайт, терять которые из-за неубранного старья нельзя.
CLEANUP_FAILED=0
UBORKA_ERR=$(find "$BACKUPS" -maxdepth 1 -type d -name '20*' -mtime "+$KEEP_DAYS" \
    -exec rm -rf {} + 2>&1) || CLEANUP_FAILED=1
# Непустой вывод считается отказом наравне с кодом: `find` печатает
# «Permission denied» по отдельному каталогу и выходит нулём.
if [ "$CLEANUP_FAILED" = 1 ] || [ -n "$UBORKA_ERR" ]; then
    CLEANUP_FAILED=1
    printf '\033[1;31m    Уборка старых наборов НЕ прошла — старое остаётся на диске\033[0m\n'
    [ -z "$UBORKA_ERR" ] || printf '%s\n' "$UBORKA_ERR" | head -5 | sed 's/^/      /'
    printf '\033[1;31m    заполненный диск ячейки останавливает Postgres, а с ним архив WAL\033[0m\n'
fi
ok "осталось наборов: $(find "$BACKUPS" -maxdepth 1 -type d -name '20*' | wc -l | tr -d ' ')"

mark_success partsflow_backup_success_timestamp_seconds "{db=\"$DB_NAME\"}"

# Фотографии — ПОСЛЕ отметки о дампах, и это не небрежность. Отметка означает
# ровно то, что за ней стоит: дампы сняты и лежат. Сорвавшееся зеркало
# не должно делать это утверждение ложным, а своя отметка у него отдельная —
# «дамп снялся» и «снимки скопировались» проверяются разными тревогами,
# по той же причине, по которой у бэкапа и у его проверки отметки разные.
step "Фотографии"
# Зеркалом, а не полной копией на каждую ночь. У одного переехавшего клиента
# снимков под сотню тысяч и десятки гигабайт; датированный слепок каждые сутки
# забьёт диск за неделю. Объекты неизменяемы — ключ содержит uuid, — поэтому
# инкремент здесь честен: что появилось, то и доедет.
#
# Без --remove намеренно. Удаление в живом хранилище доезжать до копии
# не должно: иначе стёртая по ошибке папка клиента исчезает и из бэкапа
# в ту же ночь — то есть ровно тогда, когда бэкап и понадобился. Плата —
# мусор в копии, и она несопоставимо меньше.
#
# Префикс арендатора сохраняется (t_000042/parts/…), как схема в базе:
# вернуть одного клиента — это скопировать обратно одну папку.
PHOTOS="archive/${S3_BACKUP_BUCKET:-}"
PHOTO_SRC=""
PHOTO_LOCAL=""
if photo_buckets && $COMPOSE run --rm -T mc stat "$LIVE_PHOTOS" >/dev/null &&
        $COMPOSE run --rm -T mc stat "$COPY_PHOTOS" >/dev/null; then
    PHOTO_SRC=$(photo_keys "$LIVE_PHOTOS" | wc -l | tr -d ' ') || PHOTO_SRC=""
    if $COMPOSE run --rm -T mc mirror --overwrite --quiet "$LIVE_PHOTOS/" "$COPY_PHOTOS/" >/dev/null; then
        PHOTO_LOCAL=$(photo_keys "$COPY_PHOTOS" | wc -l | tr -d ' ') || PHOTO_LOCAL=""
    fi
fi
# Красное здесь не валит скрипт на месте: ниже офсайт, терять который из-за
# зеркала нельзя (та же логика, что у уборки). Но отметка снимков НЕ ставится,
# а код возврата в конце ненулевой.
PHOTO_FAILED=0
if photo_check "$PHOTO_SRC" "$PHOTO_LOCAL"; then
    ok "снимков: $PHOTO_LOCAL (в хранилище до зеркала $PHOTO_SRC), бакет $COPY_PHOTOS"
    mark_success partsflow_photo_backup_success_timestamp_seconds
else
    PHOTO_FAILED=1
    printf '\033[1;31m    Зеркало снимков НЕ подтверждено: %s\033[0m\n' "$PHOTO_WHY"
    printf '\033[1;31m    отметка снимков не ставится — тревога по её возрасту сработает\033[0m\n'
fi

# Офсайт — ПОСЛЕ обеих локальных отметок, и своя отметка у него отдельная.
# У дампов свой офсайт. Зеркало фотографий находится в бакете копий.
# rclone copy сохраняет и вытесненные локальной ротацией наборы.
step "Офсайт"
if [ -z "${OFFSITE_REMOTE:-}" ]; then
    printf '\033[1;33m    OFFSITE_REMOTE не задан — дампы остаются только на этой машине.\033[0m\n'
    printf '\033[1;33m    Потеря диска уносит базу и её дампы. Задайте OFFSITE_REMOTE.\033[0m\n'
else
    command -v rclone > /dev/null || fail "OFFSITE_REMOTE задан, а rclone не установлен"
    # Каталог дампов, базовых копий и WAL.
    # Инкрементально — rclone пропускает то, что уже уехало (снимки неизменяемы
    # по ключу, дампы датированы), так что за ночь наружу едет только новое.
    rclone copy "$BACKUPS" "$OFFSITE_REMOTE" --transfers 8 --quiet
    # «Уехало» проверяется присутствием файла на той стороне, а не кодом
    # возврата: rclone отдаёт ноль и когда копировать было нечего. Ищем
    # сегодняшний общий дамп — без него ни один набор не развернуть.
    #
    # Спрашивает ops/offsite-confirm.sh, и исходов у него три (задача 0148):
    # «файл есть», «файла нет» и «спросить не вышло». Прежняя редакция
    # глушила отказ самого `lsf` и печатала «на той стороне нет» на оба
    # последних — то есть посылала искать пропавший файл там, где вопрос
    # не был задан.
    OFFSITE_RC=0
    offsite_confirm "$OFFSITE_REMOTE/$STAMP/" 'shared.dump' || OFFSITE_RC=$?
    case "$OFFSITE_RC" in
        0)
            ok "уехало наружу: $OFFSITE_REMOTE"
            mark_success partsflow_offsite_backup_success_timestamp_seconds ;;
        2)
            # Скрипт не валим: локальная копия снята и лежит, терять её из-за
            # недоступного офсайта нельзя — та же логика, что у отметки
            # в наблюдение. Но отметку офсайта НЕ ставим ни здесь, ни ниже:
            # тревога по её возрасту обязана сработать в обоих случаях.
            printf '\033[1;31m    Офсайт НЕ ПРОВЕРЕН: спросить ту сторону не удалось (%s)\033[0m\n' \
                "$OFFSITE_WHY"
            printf '\033[1;31m    Это НЕ «файла там нет»: %s мог уехать. Проверьте удалёнку rclone и сеть.\033[0m\n' \
                "$STAMP/shared.dump" ;;
        *)
            printf '\033[1;31m    Офсайт не подтверждён: %s на той стороне нет\033[0m\n' \
                "$STAMP/shared.dump" ;;
    esac
fi

if [ "$PHOTO_FAILED" != 0 ]; then
    printf '\n\033[1;33m    Дампы сняты, но зеркало снимков НЕ подтверждено — прогон завершится с кодом 1\033[0m\n'
fi
printf '\n\033[1;32mБэкап снят: %s\033[0m\n' "$OUT"
printf 'Фотографии: %s (зеркало, общее на все наборы)\n' "$PHOTOS"
[ -n "${OFFSITE_REMOTE:-}" ] && printf 'Офсайт: %s\n' "$OFFSITE_REMOTE"
printf 'Проверить восстановлением: ops/verify-backup.sh %s\n' "$OUT"
# Зеркало снимков не подтверждено — прогон не «зелёный», хотя дампы лежат.
[ "$PHOTO_FAILED" = 0 ] || exit 1
