#!/usr/bin/env bash
# Настройки ячейки на месте — и это файлы, а не каталоги.
#
#   ops/config-guard.sh             # проверить перед подъёмом ячейки
#   ops/config-guard.sh --selftest  # проверить самого сторожа на подделках
#
# Зачем он есть. Docker на месте ОТСУТСТВУЮЩЕГО файла bind-mount'а создаёт
# пустой КАТАЛОГ и подключает его в контейнер — молча, с кодом возврата ноль.
# До задачи 0074 рядом с ячейкой всегда лежал `git pull`, то есть настройки
# приезжали вместе с кодом; теперь код приезжает образом, а каталог `ops/`
# на машине может быть неполным законно — после частичного rsync, после
# выкладки из чужого каталога, после ручного переноса. Дыра появилась
# следствием правильного изменения.
#
# Хуже всего то, что пропажа не видна. Наблюдалось в чистом прогоне:
# `ops/archive-wal.sh` стал каталогом, Postgres поднялся, клиенты работают,
# а `archive_command` отвечает 126 на каждый сегмент — WAL копится в pg_wal
# и никуда не уезжает. Снаружи всё в порядке: приложение отвечает, очередь
# событий пуста, дампы снимаются. Выясняется это при первой попытке
# вернуться к моменту времени, то есть в аварию.
#
# ПОЧЕМУ ЭТО СТОРОЖ ПЕРЕД ПОДЪЁМОМ, А НЕ ТРЕВОГА (решение исполнителя,
# задача 0101). Четыре из семи монтируемых файлов — это САМ механизм тревог:
# `prometheus.yml`, `alerts.yml`, `alertmanager.yml` и файл с токеном бота.
# Пропади любой — ячейка останется без единой тревоги, и сообщить об этом
# будет некому: тревогой нельзя защитить то, чем тревоги подаются. Поэтому
# состав настроек проверяется ДО подъёма, отдельно от наблюдения.
#
# И почему не падением при старте. Ячейка, не поднявшаяся из-за пропавшего
# `alertmanager.yml`, — это простой живого клиента: продавать он в этот
# момент может, а вот «настройка тревог на месте» его смены не стоит.
# Отказ здесь — это отказ КОМАНДЫ, которую человек только что набрал,
# ещё до того, как что-нибудь поднято и что-нибудь погашено. Работающую
# ячейку этот сторож не трогает вовсе.
#
# Цена решения названа вслух: `docker compose up -d`, набранный руками мимо
# инструкции, сторожа не зовёт. Вторая половина задачи закрывает ровно этот
# случай для архива — `ops/wal-archive.sh` спрашивает у базы, отбит ли
# архиватор ПРЯМО СЕЙЧАС, и это уже тревога (`АрхиваторWALОтбит`). Для
# остальных шести пропаж такой второй половины нет: ячейка, у которой
# отняли наблюдение, о себе не сообщит ничем.
#
# Спрашиваем сам compose, а не читаем YAML глазами — по тому же доводу, что
# и ops/builds-guard.sh: какие пути монтируются и во что они разворачиваются,
# считает он, по своим правилам интерполяции.
set -euo pipefail

SELF="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
# Корень переопределяется только самопроверкой: ей нужно прогнать сторожа
# по подделанному дереву, не трогая настоящее.
ROOT="${CONFIG_GUARD_ROOT:-$(cd "$(dirname "$0")/.." && pwd)}"
cd "$ROOT"

COMPOSE_FILE="${COMPOSE_FILE:-docker-compose.prod.yml}"
DC="${DC:-docker compose}"

# Второй вопрос этого шага: работающий контейнер взят из того образа, что
# записан в настройках (ops/image-state.sh, задача 0198). Стоит он здесь
# потому, что это место, куда человек и так заходит — шаг 0а ops/deploy.sh,
# второй шаг раздела «Как поднять» (после cp .env.example .env) и шаг CI;
# отдельный скрипт, который никто не зовёт, повторил бы нынешнее состояние (спросить ячейку было нечем).
#
# ОТЧЁТ, А НЕ ПРОВЕРКА: код возврата этого сторожа он не меняет. Довод тот же,
# что у признака управляющего контура в ops/deploy-checks.sh (задача 0197):
# сторож стоит ПЕРЕД подъёмом и шагом 0а выкладки, а расхождение образа
# ни подъёму, ни выкладке не мешает — и красное здесь остановило бы выкладку
# несвязанной версии, которая этот контейнер даже не пересоздаёт. Обязано ли
# расхождение красить подъём или выкладку — вопрос владельцу продукта,
# названный в задаче 0198. Свой код возврата у скрипта честный: дежурный
# и прогон спрашивают его напрямую.
#
# Подменяется самопроверкой — ровно как SMOKE_RUN и CONTROL_PLANE_SH
# у ops/deploy-checks.sh: сам он проверяет себя отдельно (--selftest, тот же
# шаг CI), здесь проверяется, что его ответ доезжает до человека и НЕ красит
# этот сторож.
IMAGE_STATE="${IMAGE_STATE_SH:-ops/image-state.sh}"

# Третий вопрос этого шага: лежат ли на машине те настройки, что у выложенного
# коммита (ops/config-drift.sh, задача 0215). Стоит здесь по тому же доводу,
# что и вопрос об образах: это место, куда человек и так заходит.
#
# В ОТЛИЧИЕ ОТ ОБРАЗОВ — КРАСИТ. Решение владельца от 28 сентября 2026,
# дословно «расхождение красит, выкладка применяет»: печать «рядом с зелёным»
# дала девять суток незамеченного расхождения (механизм работал, знание
# до человека не доезжало). Красным становится только исход 1 («РАЗОШЛОСЬ»,
# файл назван поимённо). Исход 2 («спросить не удалось» — манифеста нет у
# ячейки, которой ещё не выкладывали кнопкой, или нечем назвать выложенный
# SHA) выводится жёлтым и кода не меняет: это законное состояние, а красное
# на нём отключили бы в первый день. «Не спрошено» при этом не выдаётся
# за «сходится» — слова говорят прямо.
#
# Подменяется самопроверкой, как IMAGE_STATE: сам скрипт проверяет себя
# отдельно (--selftest, тот же шаг CI), здесь проверяется, что его ответ
# доезжает и что код 1 красит, а код 2 нет.
CONFIG_DRIFT="${CONFIG_DRIFT_SH:-ops/config-drift.sh}"

# 0138: ALTER SYSTEM может успешно записать значение, которое аргумент
# postmaster перекрывает. Отдельная читающая проверка даёт три исхода.
# Здесь она идёт отчётом, как IMAGE_STATE: до первого подъёма базы ещё нет,
# а несвязанную выкладку работающий архиватор останавливать не должен.
ARCHIVE_COMMAND_GUARD="${ARCHIVE_COMMAND_GUARD_SH:-ops/archive-command-guard.sh}"

red()   { printf '\033[1;31m%s\033[0m\n' "$1" >&2; }
green() { printf '\033[1;32m%s\033[0m\n' "$1"; }

# Чем ячейка платит за пропажу каждого файла. Ключ — сервис и путь ВНУТРИ
# контейнера: путь на хосте зависит от каталога и от .env, а этот не зависит
# ни от чего и читается человеком.
#
# Причина у каждого своя не для красоты: «файла нет» ничего не говорит тому,
# кто читает отказ в четыре утра, а «WAL не уезжает, точки возврата нет» —
# говорит, что делать дальше.
KIND=""
REASON=""
expect() {  # сервис:путь-в-контейнере → KIND (файл|каталог|неизвестно) и REASON
    # Ответ кладётся в переменные, а НЕ печатается наружу. `kind=$(expect …)`
    # — это подстановка команды, то есть подоболочка: имя вида доезжало бы,
    # а причина терялась, и отказ печатался бы с пустым «чем платим». Поймано
    # живым прогоном — ровно на том, ради чего причины и заведены.
    KIND=неизвестно
    REASON=""
    case "$1" in
        caddy:/etc/caddy/Caddyfile)
            KIND=файл
            REASON="терминатор не поднимется: снаружи 502 всем, камера в браузере не работает" ;;
        caddy:/etc/caddy/active-build.caddy)
            KIND=файл
            REASON="Caddy не импортирует каталог — тот же 502, и переключать трафик между сборками нечем" ;;
        mc:/photo-mc.sh)
            KIND=файл
            REASON="клиент S3 не запустится: фотографии не попадут в зеркало и не вернутся из копии" ;;
        postgres:/usr/local/bin/archive-wal.sh)
            KIND=файл
            REASON="archive_command отвечает 126 при РАБОТАЮЩЕЙ базе: WAL копится в pg_wal, точка возврата стоит на месте — и всё это молча" ;;
        prometheus:/etc/prometheus/prometheus.yml)
            KIND=файл
            REASON="сборщик метрик не поднимется — у ячейки не останется НИ ОДНОЙ тревоги" ;;
        prometheus:/etc/prometheus/alerts.yml)
            KIND=файл
            REASON="правила не загрузятся — у ячейки не останется НИ ОДНОЙ тревоги" ;;
        alertmanager:/etc/alertmanager/alertmanager.yml)
            KIND=файл
            REASON="тревоги некуда слать: они будут считаться, но не уедут" ;;
        alertmanager:/etc/alertmanager/telegram-token)
            KIND=файл
            REASON="тревоги не уйдут в Telegram — молча, механизм при этом выглядит работающим" ;;
        alert-watch:/usr/local/bin/alert-channel-check.sh)
            KIND=файл
            REASON="за каналом тревог никто не смотрит: отбитую доставку опять будет видно только в логе диспетчера (так ячейка молчала сутки 19 сентября 2026)" ;;
        alert-watch:/etc/alert-channel/telegram-token)
            KIND=файл
            REASON="второму пути нечем слать: сторож увидит немой канал и не сможет о нём сказать" ;;
        # Архив WAL — законный каталог: его готовит разовый контейнер
        # wal-archive-init, и docker создаёт его сам, что здесь правильно.
        *:/wal-archive)
            KIND=каталог
            REASON="каталог архива WAL, его готовит wal-archive-init" ;;
    esac
}

# Те, без которых ячейка не ячейка. Список проверяется в обе стороны:
# пропавший на хосте файл — отказ, и пропавшее из compose монтирование —
# тоже отказ. Иначе сторож молча перестал бы смотреть за тем, что у него
# из-под ног убрали.
NUZHNY="mc:/photo-mc.sh
caddy:/etc/caddy/Caddyfile
caddy:/etc/caddy/active-build.caddy
postgres:/usr/local/bin/archive-wal.sh
prometheus:/etc/prometheus/prometheus.yml
prometheus:/etc/prometheus/alerts.yml
alertmanager:/etc/alertmanager/alertmanager.yml
alertmanager:/etc/alertmanager/telegram-token
alert-watch:/usr/local/bin/alert-channel-check.sh
alert-watch:/etc/alert-channel/telegram-token"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

# Все bind-монтирования боевого compose, с уже подставленными переменными.
# Профили названы все до одного: `config` печатает только сервисы включённых
# профилей, а сборки и служебные контейнеры стоят под своими — без этого
# половина монтирований не проверялась бы вовсе.
mounts() {
    $DC -f "$COMPOSE_FILE" --project-directory . --env-file "$ENV_FILE" \
        --profile blue --profile green --profile kafka --profile backup \
        config --format json 2>"$TMP/err" | python3 -c '
import json, sys
d = json.load(sys.stdin)
for name, svc in sorted((d.get("services") or {}).items()):
    for v in svc.get("volumes") or []:
        if v.get("type") != "bind":
            continue
        print("\t".join([name, v.get("target", ""), v.get("source", "")]))
'
}

# Предел берём из развёрнутого compose: якорь и ENV должны дать тот же
# результат, который получит Docker, а не только знакомую строку в YAML.
memory_limits() {
    local config
    if ! config=$($DC -f "$COMPOSE_FILE" --project-directory . --env-file "$ENV_FILE" \
        --profile blue --profile green --profile kafka --profile backup \
        config --format json 2>"$TMP/err"); then
        red "Не удалось спросить compose про пределы памяти:"
        sed 's/^/    /' "$TMP/err" >&2
        return 1
    fi
    printf '%s\n' "$config" | python3 -c '
import json, sys
services = json.load(sys.stdin)["services"]
bad = False
for name, service in sorted(services.items()):
    limit = int(service.get("mem_limit", 0))
    if name == "postgres":
        if limit:
            print("  ✗ postgres: предел памяти запрещён — OOM остановит запись и архив WAL", file=sys.stderr)
            bad = True
    elif limit <= 0:
        print(f"  ✗ {name}: нет предела памяти — всплеск может отнять память у всей ячейки", file=sys.stderr)
        bad = True
if bad:
    sys.exit(1)
print("  ✓ у контейнеров конечные пределы памяти; postgres — намеренное исключение")
'
}

run_checks() {
    local bad=0 seen="" svc target source kind
    local list
    memory_limits || return 1
    if ! list=$(mounts); then
        red "Не удалось спросить compose про монтирования:"
        sed 's/^/    /' "$TMP/err" >&2
        return 1
    fi

    while IFS=$'\t' read -r svc target source; do
        [ -n "$svc" ] || continue
        expect "$svc:$target"
        case "$KIND" in
            файл)
                seen="$seen$svc:$target"$'\n'
                if [ -f "$source" ]; then
                    printf '  ✓ %s\n' "$source"
                elif [ -d "$source" ]; then
                    red "  ✗ $source — КАТАЛОГ вместо файла (его создал docker на месте пропавшего)"
                    red "      $REASON"
                    bad=1
                else
                    red "  ✗ $source — нет вовсе; docker создаст на его месте пустой каталог"
                    red "      $REASON"
                    bad=1
                fi ;;
            каталог)
                if [ -d "$source" ] || [ ! -e "$source" ]; then
                    printf '  · %s — %s\n' "$source" "$REASON"
                else
                    red "  ✗ $source — файл вместо каталога ($REASON)"
                    bad=1
                fi ;;
            *)
                red "  ✗ $svc монтирует $target, а сторож про этот путь не знает"
                red "      Впишите его в ops/config-guard.sh: файл это или каталог и чем ячейка платит за пропажу"
                bad=1 ;;
        esac
    done < <(printf '%s\n' "$list")

    local need
    while IFS= read -r need; do
        [ -n "$need" ] || continue
        case "$seen" in
            *"$need"$'\n'*) : ;;
            *) red "  ✗ $need больше не монтируется в $COMPOSE_FILE — сторож смотрел за тем, чего нет"
               bad=1 ;;
        esac
    done <<< "$NUZHNY"

    return $bad
}

# --- Отправка писем: секрет оператора и его настройки (задача 0192) ---------
#
# Это не монтируемый файл, а значения в .env, и ломается оно так же молча:
# ячейка без ключа оператора поднимается, регистрация работает — а письма
# не уходят, и первым узнаёт об этом человек, ждущий письмо. Поэтому сторож
# спрашивает значения ДО подъёма, словами, а не приложение молчанием в логе.
#
# Два состояния, и красным становится только одно. APP_MAIL_PROVIDER=unisender
# при пустом ключе, адресе API или отправителе — красное: оператор выбран,
# а послать нечем, и поднятая так ячейка обещает письма, которых не будет.
# Провайдер log (умолчание) — жёлтая строка «письма НЕ уходят», а не отказ:
# договор с оператором ещё не заключён, а ячейка с работающими клиентами
# обязана выкладываться и до него (отказ здесь остановил бы выкладку
# несвязанной версии). Станет ли это красным, когда появится возможность,
# которой письма нужны (регистрация компании, задача 0184), — решение
# владельца продукта; здесь это названо, а не принято.
yellow() { printf '\033[1;33m%s\033[0m\n' "$1"; }

# Значение переменной из .env: последняя строка, кавычки и пробелы по краям
# снимаются. Файл не исполняется — он может быть чужим и неполным.
env_value() {
    local line
    line=$(grep -E "^$1=" "$ENV_FILE" | tail -n 1) || true
    line=${line#*=}
    line=${line%\"}; line=${line#\"}
    line=${line%\'}; line=${line#\'}
    printf '%s' "$line" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'
}

mail_checks() {
    local provider bad=0 name
    provider=$(env_value APP_MAIL_PROVIDER)
    [ -n "$provider" ] || provider=log
    if [ "$provider" != unisender ]; then
        yellow "  ! письма НЕ уходят: APP_MAIL_PROVIDER=$provider (оператор не подключён) — тексты пишутся только в лог"
        return 0
    fi
    for name in APP_MAIL_API_KEY APP_MAIL_BASE_URL APP_MAIL_FROM; do
        if [ -z "$(env_value "$name")" ]; then
            red "  ✗ $name пуст при APP_MAIL_PROVIDER=unisender — письма не уйдут (регистрация будет копить их в очереди, человек письма не получит)"
            bad=1
        else
            printf '  ✓ %s задан\n' "$name"
        fi
    done
    if [ -z "$(env_value APP_MAIL_WEBHOOK_SECRET)" ]; then
        yellow "  ! APP_MAIL_WEBHOOK_SECRET пуст — отчёты о доставке не принимаются: письма будут «отправлены», но не «доставлены»"
    fi
    return $bad
}

# --- проверка самого сторожа ------------------------------------------------
#
# Сторож, не краснеющий на дефекте, хуже отсутствующего, и установить это
# можно только попыткой. Подделки — ровно те три способа, которыми эта защита
# перестаёт работать: пропал файл архива (тот самый случай из задачи 0101),
# пропали правила тревог (ячейка без наблюдения) и укоротили список самого
# сторожа. Настоящее дерево при этом обязано проходить: сторож, краснеющий
# на исправной ячейке, отключат в первый же день вместе с защитой.
selftest() {
    local bad=0 fake out rc
    echo "Самопроверка ops/config-guard.sh"
    bash "$ROOT/ops/archive-command-guard.sh" --selftest || return 1

    # Заглушки вместо секретов — как в задаче CI «Боевой compose». Файл
    # с токеном настоящий: он не из репозитория, и требовать его оттуда
    # сторож не должен, а вот проверить «файл на месте → зелено» обязан.
    printf 'stub\n' > "$TMP/telegram-token"
    sed -E 's/^([A-Z0-9_]+)=$/\1=ci-placeholder/' "$ROOT/.env.example" \
        | sed "s#^ALERT_TELEGRAM_TOKEN_FILE=.*#ALERT_TELEGRAM_TOKEN_FILE=$TMP/telegram-token#" \
        > "$TMP/env"

    # Образы работающих контейнеров сторож спрашивает отдельным скриптом, и в
    # самопроверке он подменяется: сам он проверяет себя своим --selftest (тот же
    # шаг CI), а здесь проверяется ровно одно — что его ответ доезжает до
    # человека и НЕ меняет код возврата этого сторожа. Молчащая заглушка нужна
    # и остальным случаям: без неё каждая проба звала бы настоящий скрипт,
    # то есть ходила бы в compose и в докер за состоянием чужой машины.
    printf '#!/bin/sh\nexit 0\n' > "$TMP/image-state-quiet.sh"
    chmod +x "$TMP/image-state-quiet.sh"
    # То же для сверки с выложенным коммитом (ops/config-drift.sh проверяет
    # себя сам): молчащая заглушка, чтобы остальные пробы не зависели от
    # того, лежит ли в репозитории манифест.
    cp "$TMP/image-state-quiet.sh" "$TMP/drift-quiet.sh"
    # Пробы состава файлов не должны спрашивать чужую работающую базу.
    export ARCHIVE_COMMAND_GUARD_SH="$TMP/image-state-quiet.sh"

    probe() {  # корень (пусто — настоящий), имя случая
        set +e
        out=$(CONFIG_GUARD_ROOT="${1:-$ROOT}" ENV_FILE="$TMP/env" \
              IMAGE_STATE_SH="${PROBE_IMAGE_STATE:-$TMP/image-state-quiet.sh}" \
              CONFIG_DRIFT_SH="${PROBE_DRIFT:-$TMP/drift-quiet.sh}" \
              bash "$SELF" 2>&1); rc=$?
        set -e
    }

    probe "" "настоящее дерево"
    if [ "$rc" = 0 ]; then
        printf '  ✓ настоящее дерево проходит\n'
    else
        red "  ✗ настоящее дерево не проходит — смотрите прогон без --selftest"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi

    for archive_rc in 0 1 2; do
        printf '#!/bin/sh\necho "ПРИОРИТЕТ-ДОЕХАЛ %s"\nexit %s\n' "$archive_rc" "$archive_rc" > "$TMP/archive-report.sh"
        chmod +x "$TMP/archive-report.sh"
        ARCHIVE_COMMAND_GUARD_SH="$TMP/archive-report.sh" probe ""
        if [ "$rc" = 0 ] && grep -q "ПРИОРИТЕТ-ДОЕХАЛ $archive_rc" <<< "$out"; then
            printf '  ✓ отчёт приоритета (код %s) доезжает, подъём не красит\n' "$archive_rc"
        else
            red "  ✗ отчёт приоритета должен доехать без изменения кода подъёма"
            bad=1
        fi
    done

    # Копия дерева: подделывать настоящее нельзя — рядом работает ячейка.
    fake="$TMP/fake"
    mkdir -p "$fake"
    cp "$ROOT/$COMPOSE_FILE" "$ROOT/.env.example" "$fake/"
    cp -R "$ROOT/ops" "$fake/ops"

    # Защита имеет цену с обеих сторон: снятый предел оставляет всю машину
    # под ударом, а добавленный базе превращает всплеск в остановку WAL.
    cp "$fake/$COMPOSE_FILE" "$TMP/compose-with-limits"
    python3 - "$fake/$COMPOSE_FILE" <<'PY'
from pathlib import Path
import re, sys
p = Path(sys.argv[1])
t = p.read_text()
start = t.index("  caddy:\n")
end = t.index("\n  app-blue:", start)
t = t[:start] + re.sub(r"^    mem_limit:.*\n", "", t[start:end], flags=re.M) + t[end:]
p.write_text(t)
PY
    probe "$fake"
    if [ "$rc" != 0 ] && grep -q 'caddy: нет предела памяти' <<< "$out"; then
        printf '  ✓ снятый предел caddy — красное с причиной\n'
    else
        red "  ✗ снятый предел caddy обязан валить сторожа своим отказом"
        bad=1
    fi
    cp "$TMP/compose-with-limits" "$fake/$COMPOSE_FILE"
    python3 - "$fake/$COMPOSE_FILE" <<'PY'
from pathlib import Path
import re, sys
p = Path(sys.argv[1])
p.write_text(re.sub(r"^  postgres:\n", "  postgres:\n    mem_limit: 1g\n", p.read_text(), count=1, flags=re.M))
PY
    probe "$fake"
    if [ "$rc" != 0 ] && grep -q 'postgres: предел памяти запрещён' <<< "$out"; then
        printf '  ✓ предел postgres — красное с ценой остановки WAL\n'
    else
        red "  ✗ предел postgres обязан валить сторожа своим отказом"
        bad=1
    fi
    cp "$TMP/compose-with-limits" "$fake/$COMPOSE_FILE"

    # Подделка 1: ровно то, что оставляет docker, — каталог на месте скрипта
    # архивации. Это и есть находка задачи 0101.
    rm -f "$fake/ops/archive-wal.sh"; mkdir -p "$fake/ops/archive-wal.sh"
    probe "$fake"
    # Причина проверяется наравне с именем: «файла нет» ничего не говорит
    # тому, кто читает отказ, и первая редакция печатала её пустой —
    # подстановка команды съедала вторую половину ответа.
    if [ "$rc" != 0 ] && grep -q 'archive-wal.sh' <<< "$out" \
       && grep -q 'КАТАЛОГ' <<< "$out" && grep -q 'точка возврата' <<< "$out"; then
        printf '  ✓ каталог на месте ops/archive-wal.sh — красное, назван и файл, и цена пропажи\n'
    else
        red "  ✗ подменённый каталогом archive-wal.sh обязан валить сторожа с именем файла и причиной"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    rmdir "$fake/ops/archive-wal.sh"; cp "$ROOT/ops/archive-wal.sh" "$fake/ops/archive-wal.sh"

    # Подделка 2: пропали правила тревог. Отдельным случаем, потому что это
    # та пропажа, о которой ячейка не может сообщить сама — тревогами.
    rm -f "$fake/ops/alerts.yml"
    probe "$fake"
    if [ "$rc" != 0 ] && grep -q 'alerts.yml' <<< "$out"; then
        printf '  ✓ пропавший ops/alerts.yml — красное (иначе ячейка осталась бы без тревог молча)\n'
    else
        red "  ✗ пропавший alerts.yml обязан валить сторожа"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    cp "$ROOT/ops/alerts.yml" "$fake/ops/alerts.yml"

    # Подделка 3: укоротили список самого сторожа. Без этого случая защиту
    # можно было бы снять одной строкой и не заметить: монтирование осталось,
    # смотреть за ним перестали.
    python3 - "$fake/ops/config-guard.sh" <<'PY'
import re, sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read()
t = t.replace("        postgres:/usr/local/bin/archive-wal.sh)\n", "        postgres:/nikogda-ne-sovpadyot)\n", 1)
t = t.replace("postgres:/usr/local/bin/archive-wal.sh\n", "", 1)
open(p, "w", encoding="utf-8").write(t)
PY
    set +e
    out=$(CONFIG_GUARD_ROOT="$fake" ENV_FILE="$TMP/env" bash "$fake/ops/config-guard.sh" 2>&1); rc=$?
    set -e
    if [ "$rc" != 0 ]; then
        printf '  ✓ укороченный список валит сторожа: монтирование стало неизвестным\n'
    else
        red "  ✗ из списка убрали archive-wal.sh, а сторож промолчал — защиту можно снять незаметно"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi

    # Подделка 4: отчёт об образах доезжает до человека и НЕ красит сторожа
    # (задача 0198). Два утверждения в одном случае, и оба нужны. Первое —
    # что вызов вообще есть: сняв его, эта проба краснеет отсутствием строки,
    # то есть она же и есть возврат дефекта для места вызова. Второе — что код
    # возврата чужой проверки сюда не попадает: настоящее дерево обязано
    # проходить, даже когда образы разошлись, иначе расхождение образа
    # останавливало бы выкладку несвязанной версии.
    printf '#!/bin/sh\necho "ОТЧЁТ-ОБ-ОБРАЗАХ-ДОЕХАЛ"\nexit 1\n' > "$TMP/image-state-loud.sh"
    chmod +x "$TMP/image-state-loud.sh"
    PROBE_IMAGE_STATE="$TMP/image-state-loud.sh" probe ""
    if [ "$rc" = 0 ] && grep -q 'ОТЧЁТ-ОБ-ОБРАЗАХ-ДОЕХАЛ' <<< "$out"; then
        printf '  ✓ отчёт об образах доезжает до человека и не красит сторожа\n'
    else
        red "  ✗ отчёт об образах обязан печататься и НЕ менять код возврата (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi

    # Подделка 4б: сверка с выложенным коммитом (задача 0215). Три утверждения,
    # и все нужны. Расхождение (код 1) КРАСИТ — в отличие от образов, и это
    # решение владельца; сняв вызов, проба краснеет отсутствием слов. «Не
    # спросить» (код 2) не красит, но и «сходится» не изображает; сходится
    # (код 0) молчит. Заглушка печатает метку, чтобы отличить доехавший ответ
    # от пустоты.
    printf '#!/bin/sh\necho "ДРЕЙФ-ДОЕХАЛ ops/alerts.yml РАЗОШЁЛСЯ"\nexit 1\n' > "$TMP/drift-diverged.sh"
    printf '#!/bin/sh\necho "ДРЕЙФ-ДОЕХАЛ нет манифеста"\nexit 2\n' > "$TMP/drift-unknown.sh"
    printf '#!/bin/sh\nexit 0\n' > "$TMP/drift-ok.sh"
    chmod +x "$TMP/drift-diverged.sh" "$TMP/drift-unknown.sh" "$TMP/drift-ok.sh"
    PROBE_DRIFT="$TMP/drift-diverged.sh" probe ""
    if [ "$rc" != 0 ] && grep -q 'ДРЕЙФ-ДОЕХАЛ ops/alerts.yml' <<< "$out" && grep -q 'НЕ те, что у выложенного коммита' <<< "$out"; then
        printf '  ✓ настройки разошлись с выложенным коммитом — красное, файл назван\n'
    else
        red "  ✗ код 1 сверки с коммитом обязан красить сторожа (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    PROBE_DRIFT="$TMP/drift-unknown.sh" probe ""
    if [ "$rc" = 0 ] && grep -q 'ДРЕЙФ-ДОЕХАЛ нет манифеста' <<< "$out" && grep -q 'НЕ ВЫПОЛНЕНА' <<< "$out"; then
        printf '  ✓ спросить не удалось — слова «НЕ ВЫПОЛНЕНА», сторож не красный (законное состояние)\n'
    else
        red "  ✗ код 2 сверки с коммитом: слова «НЕ ВЫПОЛНЕНА» и код 0 (вышло $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    PROBE_DRIFT="$TMP/drift-ok.sh" probe ""
    if [ "$rc" = 0 ] && ! grep -q 'НЕ ВЫПОЛНЕНА' <<< "$out"; then
        printf '  ✓ настройки сходятся — тишина и зелёное\n'
    else
        red "  ✗ код 0 сверки с коммитом не должен ни краснить, ни оговариваться (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi

    # Подделки 5-8: письма (задача 0192). Ключ оператора не файл, и сторож
    # смотрит значения в .env: выбранный оператор без ключа — красное со словами,
    # полный набор — зелёное, оператор не выбран — жёлтое без отказа.
    mailprobe() {  # строки, добавляемые в .env
        { cat "$TMP/env"; printf '%s\n' "$@"; } > "$TMP/env-mail"
        set +e
        out=$(CONFIG_GUARD_ROOT="$ROOT" ENV_FILE="$TMP/env-mail" \
              IMAGE_STATE_SH="$TMP/image-state-quiet.sh" \
              CONFIG_DRIFT_SH="$TMP/drift-quiet.sh" bash "$SELF" 2>&1); rc=$?
        set -e
    }
    mailprobe APP_MAIL_PROVIDER=unisender APP_MAIL_API_KEY= APP_MAIL_BASE_URL=https://go1.example/api APP_MAIL_FROM=a@b.ru
    if [ "$rc" != 0 ] && grep -q 'APP_MAIL_API_KEY пуст' <<< "$out"; then
        printf '  ✓ оператор выбран, ключа нет — красное, названа переменная и цена\n'
    else
        red "  ✗ unisender без APP_MAIL_API_KEY обязан валить сторожа словами (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    mailprobe APP_MAIL_PROVIDER=unisender APP_MAIL_API_KEY=k APP_MAIL_BASE_URL= APP_MAIL_FROM=a@b.ru
    if [ "$rc" != 0 ] && grep -q 'APP_MAIL_BASE_URL пуст' <<< "$out"; then
        printf '  ✓ убран адрес API оператора — красное до подъёма\n'
    else
        red "  ✗ пустой APP_MAIL_BASE_URL обязан валить сторожа (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    mailprobe APP_MAIL_PROVIDER=unisender APP_MAIL_API_KEY=k APP_MAIL_BASE_URL=https://go1.example/api APP_MAIL_FROM=a@b.ru APP_MAIL_WEBHOOK_SECRET=s
    if [ "$rc" = 0 ] && ! grep -q 'пуст' <<< "$out"; then
        printf '  ✓ оператор настроен полностью — зелёное\n'
    else
        red "  ✗ полностью настроенный оператор не должен краснеть (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi
    mailprobe APP_MAIL_PROVIDER=log
    if [ "$rc" = 0 ] && grep -q 'письма НЕ уходят' <<< "$out"; then
        printf '  ✓ оператор не подключён — жёлтая строка, выкладка не остановлена\n'
    else
        red "  ✗ провайдер log: ожидалась строка «письма НЕ уходят» и код 0 (код $rc)"
        printf '%s\n' "$out" | sed 's/^/      /' >&2
        bad=1
    fi

    [ $bad = 0 ] || { red "Самопроверка не прошла"; exit 1; }
    green "Самопроверка пройдена"
}

ENV_FILE="${ENV_FILE:-.env}"

case "${1:-}" in
    --selftest) selftest; exit 0 ;;
    "") ;;
    *) red "Непонятный аргумент: $1"; exit 2 ;;
esac

[ -f "$ENV_FILE" ] || { red "Нет $ENV_FILE — это не каталог ячейки"; exit 1; }

echo "Настройки ячейки ($COMPOSE_FILE)"
if run_checks; then
    green "Все монтируемые настройки на месте и это файлы, а не каталоги"
    RC=0
else
    red "Ячейку в таком виде поднимать нельзя: настройки не прошли проверку (причины выше)"
    RC=1
fi

echo
echo "Письма (APP_MAIL_*)"
if ! mail_checks; then
    red "Ячейку в таком виде поднимать нельзя: оператор писем выбран, а настроен не полностью"
    RC=1
fi

# Образы работающих контейнеров — отчётом, код возврата не меняя (довод там,
# где объявлен IMAGE_STATE). Печатается и при красных монтированиях: человеку,
# который сейчас будет чинить настройки, полезно знать заодно, что ячейка
# работает не на том образе.
if [ -n "$IMAGE_STATE" ] && [ -x "$IMAGE_STATE" ]; then
    echo
    "$IMAGE_STATE" || true
fi

# Настройки против выложенного коммита. Корень и файл окружения передаются:
# сторож сверяет ту же ячейку, что и всё остальное здесь.
if [ -n "$CONFIG_DRIFT" ] && [ -x "$CONFIG_DRIFT" ]; then
    echo
    echo "Настройки против выложенного коммита"
    DRIFT_RC=0
    CONFIG_DRIFT_ROOT="$ROOT" ENV_FILE="$ENV_FILE" "$CONFIG_DRIFT" || DRIFT_RC=$?
    case "$DRIFT_RC" in
        0) ;;
        1) red "Настройки на ячейке НЕ те, что у выложенного коммита (файлы названы выше). Привезти заново: выкладка кнопкой; точечно — файлом выложенного коммита (docs/deployment.md)"
           RC=1 ;;
        *) yellow "Сверка настроек с выложенным коммитом НЕ ВЫПОЛНЕНА — «сходится» это не значит (причина выше)" ;;
    esac
fi

# Отчёт печатается и при других отказах; неизвестный ответ не зелёный.
echo
echo "Приоритет archive_command"
ARCHIVE_RC=0
if [ -x "$ARCHIVE_COMMAND_GUARD" ]; then
    ENV_FILE="$ENV_FILE" COMPOSE_FILE="$COMPOSE_FILE" DC="$DC" "$ARCHIVE_COMMAND_GUARD" || ARCHIVE_RC=$?
else
    yellow "Не найден исполняемый сторож приоритета: $ARCHIVE_COMMAND_GUARD"
    ARCHIVE_RC=2
fi
case "$ARCHIVE_RC" in
    0|1) ;;
    *) yellow "Проверка приоритета archive_command НЕ ВЫПОЛНЕНА — причина указана выше" ;;
esac

exit $RC
