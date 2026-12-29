#!/usr/bin/env bash
# Полная проверка миграций на чистой базе.
#   ./verify.sh
#
# Что проверяется:
#   1. Каталог накатывается на пустую базу
#   2. Два арендатора провижинятся независимо
#   3. DATABASECHANGELOG у каждого арендатора — внутри его схемы
#   4. Изоляция: данные арендаторов не пересекаются
#   5. Что осталось за базой: ограничения, каскады, сверки — и что в схеме
#      арендатора не осталось ни триггеров, ни функций, ни генерируемых колонок
#   6. Повторный update идемпотентен
#   7. rollback арендатора отрабатывает
#   8. rollback общей схемы ячейки отрабатывает (catalog и public)
#
# Запускается, не спрашивая соседа: своя база у каждой рабочей копии, портов
# хоста не занимает вовсе. Имя проекта compose печатается при подъёме — им же
# гасят и открывают базу руками.

set -euo pipefail
cd "$(dirname "$0")"

# Имя проекта compose по умолчанию — имя каталога, то есть «db» у всех рабочих
# копий разом. Два прогона из разных копий брали бы одни и те же контейнеры,
# и `down -v` второго сносил бы базу под первым — молча и посреди наката.
# Поэтому имя своё у каждой копии: читаемая часть от каталога, хвост от полного
# пути, чтобы две одноимённые копии не сошлись. Оно детерминировано — повторный
# прогон из той же копии подбирает свои же контейнеры, а не плодит новые.
SLUG=$(printf '%s' "$(basename "$(dirname "$PWD")")" \
        | tr '[:upper:]' '[:lower:]' | tr -c 'a-z0-9' '-' | cut -c1-20)
PROJECT="verify-${SLUG}-$(printf '%s' "$PWD" | cksum | awk '{print $1}')"

DC="docker compose -p $PROJECT"
LB="$DC exec -T liquibase liquibase"
PSQL="$DC exec -T postgres psql -U app -d parts -v ON_ERROR_STOP=1"
URL="jdbc:postgresql://postgres:5432/parts"
CRED="--username=app --password=app --url=$URL"

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$1"; }
ok()   { printf '\033[1;32m    OK: %s\033[0m\n' "$1"; }
fail() { printf '\033[1;31m    FAIL: %s\033[0m\n' "$1"; exit 1; }

step "0. Проверка не занимает портов хоста"
# Порт хоста — общий ресурс: 5432 держит среда разработки, а при нескольких
# рабочих копиях разом ещё и соседний прогон. Опубликовав его, проверка
# перестаёт запускаться, пока сосед не погасит свою базу, — и разбор выносит
# вердикт по чтению кода вместо живого наката (задача 0094). Обращения идут
# через `exec` и по сети compose, публиковать нечего; строку `ports:` при этом
# возвращают не задумываясь, поэтому здесь сторож, а не запись в памятке.
#
# И спрашивается это ПОПЫТКОЙ с прочитанным ответом, а не
# `$DC config 2>/dev/null | grep -c … || true` (задача 0241): так отказ compose
# превращался в «published: 0», проверка на следующей строке проходила, и шаг
# печатал зелёное «портов хоста не занимает» — утверждение о том, чего
# не спрашивали. Здесь «спросить не удалось» красит прогон намеренно и это
# решено вслух: без compose шаг 1 всё равно не пойдёт, и честный отказ ДО
# подъёма контейнеров дешевле отказа посередине наката.
set +e
CONFIG=$($DC config 2>&1); CONFIG_RC=$?
set -e
if [ "$CONFIG_RC" != 0 ]; then
    printf '%s\n' "$CONFIG" | head -5 | sed 's/^/      /'
    fail "compose проверки не разобрался (код $CONFIG_RC) — про порты хоста спросить НЕ УДАЛОСЬ, а «портов не занимает» без ответа не утверждаем"
fi
PUBLISHED=$(printf '%s\n' "$CONFIG" | grep -c 'published:' || true)
[ "$PUBLISHED" = "0" ] || fail "compose проверки публикует порты хоста (строк «published»: $PUBLISHED) — прогон станет общим ресурсом, см. db/CLAUDE.md"
ok "портов хоста не занимает (спрошено у compose: строк «published» — 0)"

step "Поднимаем чистую базу ($PROJECT)"
$DC down -v >/dev/null 2>&1 || true
$DC up -d
until $DC exec -T postgres pg_isready -U app -d parts >/dev/null 2>&1; do sleep 1; done
ok "postgres готов"

step "1. Каталог"
$LB --changelog-file=changelog/db.changelog-catalog.xml $CRED \
    --liquibase-schema-name=public update
ok "каталог накатан"

step "2. Арендаторы t_000042 и t_000043"
for T in t_000042 t_000043; do
    # Схему создаёт провижининг, а не миграции: DATABASECHANGELOG лежит внутри
    # неё, и Liquibase создаёт его до того, как выполнит первый changeset.
    $PSQL -c "CREATE SCHEMA IF NOT EXISTS $T;" >/dev/null
    # -D идёт после имени команды: Liquibase 4.x не принимает его среди
    # глобальных аргументов.
    $LB --changelog-file=changelog/db.changelog-tenant.xml $CRED \
        --default-schema-name=$T --liquibase-schema-name=$T update -Dtenant.schema=$T
    ok "$T провижинен"
done

step "3. DATABASECHANGELOG внутри схемы арендатора"
CNT=$($PSQL -tAc "SELECT count(*) FROM information_schema.tables
                  WHERE table_schema='t_000042' AND table_name='databasechangelog';")
[ "$CNT" = "1" ] || fail "changelog арендатора не в его схеме (найдено: $CNT)"
ok "версионирование независимое"

step "4. Изоляция данных"
$PSQL <<'SQL'
INSERT INTO t_000042.branch (name) VALUES ('Филиал 42');
INSERT INTO t_000043.branch (name) VALUES ('Филиал 43');
SQL
A=$($PSQL -tAc "SELECT count(*) FROM t_000042.branch WHERE name='Филиал 43';")
[ "$A" = "0" ] || fail "данные арендаторов пересекаются"
ok "схемы изолированы"

step "5. Что осталось за базой: ограничения, каскады, сверки"
# Раньше здесь проверялись триггеры: остаток, аудит, неизменяемость журнала.
# Их больше нет — вся логика переехала в приложение (docs/triggers-to-java.md),
# и проверять её надо тестами, а не миграциями. Здесь остаётся то, за что
# база по-прежнему отвечает: форма данных и связи между ними.
$PSQL <<'SQL'
INSERT INTO t_000042.warehouse (branch_id, name)
    SELECT id, 'Основной' FROM t_000042.branch LIMIT 1;
INSERT INTO t_000042.warehouse (branch_id, name)
    SELECT id, 'Второй'   FROM t_000042.branch LIMIT 1;
INSERT INTO t_000042.storage_cell (warehouse_id, code)
    SELECT id, 'А-01-1' FROM t_000042.warehouse WHERE name='Основной';
INSERT INTO t_000042.supply (kind, number, supplier_name, arrived_on, status)
    VALUES ('CONTAINER', '17', 'Onteco 6', current_date, 'ARRIVED');
INSERT INTO t_000042.part (category_id, title, price, status, supply_id)
    SELECT 1, 'Фара левая Camry V50', 8500, 'IN_STOCK', id FROM t_000042.supply LIMIT 1;
SQL

# Публичный код выдаётся умолчанием колонки: без него не напечатать этикетку
# и не узнать позицию в объявлении.
CODE=$($PSQL -tAc "SELECT public_code FROM t_000042.part LIMIT 1;")
[ -n "$CODE" ] || fail "публичный код не выдан умолчанием"
ok "публичный код выдан ($CODE)"

# Резерв больше остатка отбивает ограничение схемы, а не триггер.
$PSQL -c "INSERT INTO t_000042.part_stock (part_id, warehouse_id, qty, qty_reserved)
          SELECT p.id, w.id, 1, 1 FROM t_000042.part p, t_000042.warehouse w
           WHERE w.name='Основной' LIMIT 1;" >/dev/null
if $PSQL -c "UPDATE t_000042.part_stock SET qty_reserved = 5;" >/dev/null 2>&1; then
    fail "резерв больше остатка прошёл — part_stock_reserved_ck не стережёт"
fi
ok "резерв больше остатка отбит ограничением"

$PSQL < verify-return-lines.sql
ok "строки возврата сверены с продажами и отчётами"

$PSQL < verify-staged-moves.sql
ok "заявка одна, отправка и приёмка сходятся с журналом"

# Ссылочная целостность: удаление позиции уносит её раскладку каскадом.
$PSQL -c "DELETE FROM t_000042.part_stock;" >/dev/null
$PSQL -c "DELETE FROM t_000042.part;" >/dev/null
LEFTOVER=$($PSQL -tAc "SELECT count(*) FROM t_000042.part_stock;")
[ "$LEFTOVER" = "0" ] || fail "раскладка пережила удаление позиции: $LEFTOVER"
ok "каскады работают"

# Сверки — вопросы к данным, а не поведение: они обязаны существовать
# и на пустом складе отвечать «расхождений нет».
for VIEW in v_stock_discrepancy v_reservation_discrepancy v_account_discrepancy; do
    CNT=$($PSQL -tAc "SELECT count(*) FROM t_000042.$VIEW;")
    [ "$CNT" = "0" ] || fail "$VIEW на пустом складе не пуста: $CNT"
done
ok "сверки на месте и чисты"

# Ни одного триггера и ни одной функции в схеме арендатора — это и есть
# правило «логика только в приложении», проверяемое, а не декларируемое.
TRG=$($PSQL -tAc "SELECT count(*) FROM pg_trigger t
                    JOIN pg_class c ON c.oid = t.tgrelid
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                   WHERE n.nspname = 't_000042' AND NOT t.tgisinternal;")
[ "$TRG" = "0" ] || fail "в схеме арендатора остались триггеры: $TRG"
# pg_proc не различает функции и процедуры: prokind 'f' и 'p' лежат в одной
# таблице. Значит «у меня не функция, а процедура» этой проверкой отбивается
# так же — и это правильно, потому что говорит она то же самое другими словами.
FN=$($PSQL -tAc "SELECT count(*) FROM pg_proc p
                   JOIN pg_namespace n ON n.oid = p.pronamespace
                  WHERE n.nspname = 't_000042';")
[ "$FN" = "0" ] || fail "в схеме арендатора остались функции или процедуры: $FN"

# Правила (CREATE RULE) — третий способ спрятать логику в базе: они молча
# переписывают запрос, и увидеть подмену можно только в схеме.
RUL=$($PSQL -tAc "SELECT count(*) FROM pg_rules WHERE schemaname = 't_000042';")
[ "$RUL" = "0" ] || fail "в схеме арендатора остались правила: $RUL"
GEN=$($PSQL -tAc "SELECT count(*) FROM information_schema.columns
                   WHERE table_schema = 't_000042' AND is_generated = 'ALWAYS';")
[ "$GEN" = "0" ] || fail "в схеме арендатора остались генерируемые колонки: $GEN"
ok "триггеров, функций, процедур, правил и генерируемых колонок нет"

# Общая схема catalog проверяется отдельно и по-другому: там осталась ровно
# одна функция — normalize_oem. Не логика, а след истории: changeset
# tenant/004 неизменяем и при заведении нового арендатора проигрывается вместе
# с генерируемой колонкой, которую тут же снимает tenant/051. Без функции
# падает провижининг.
#
# Проверяется не «мало», а «ровно эта»: счётчик пропустил бы вторую, заведённую
# рядом, а именно так логика и возвращается — по одной функции за раз.
CAT=$($PSQL -tAc "SELECT coalesce(string_agg(p.proname, ',' ORDER BY p.proname), '')
                    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                   WHERE n.nspname = 'catalog';")
[ "$CAT" = "normalize_oem" ] || fail "в catalog не то, что ожидалось: «$CAT» вместо «normalize_oem»"
CTRG=$($PSQL -tAc "SELECT count(*) FROM pg_trigger t
                     JOIN pg_class c ON c.oid = t.tgrelid
                     JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'catalog' AND NOT t.tgisinternal;")
[ "$CTRG" = "0" ] || fail "в общей схеме catalog появились триггеры: $CTRG"
ok "в catalog только normalize_oem и ни одного триггера"

step "6. Идемпотентность повторного update"
$LB --changelog-file=changelog/db.changelog-tenant.xml $CRED \
    --default-schema-name=t_000042 --liquibase-schema-name=t_000042 \
    update -Dtenant.schema=t_000042
ok "повторный прогон без изменений"

step "7. Rollback арендатора"
# Откатываем всё, кроме самого первого changeset'а — создания схемы. Его
# rollback делает DROP SCHEMA CASCADE и сносит вместе со схемой сам
# DATABASECHANGELOG, после чего Liquibase не может вычеркнуть из него строку
# и падает. Удаление схемы — работа провижининга, а не миграций.
CNT=$($PSQL -tAc "SELECT count(*) - 1 FROM t_000043.databasechangelog;")
$LB --changelog-file=changelog/db.changelog-tenant.xml $CRED \
    --default-schema-name=t_000043 --liquibase-schema-name=t_000043 \
    rollback-count --count="$CNT" -Dtenant.schema=t_000043
ok "rollback отработал ($CNT changeset'ов)"

LEFT=$($PSQL -tAc "SELECT count(*) FROM information_schema.tables
                   WHERE table_schema='t_000043' AND table_name <> 'databasechangelog'
                     AND table_name <> 'databasechangeloglock';")
[ "$LEFT" = "0" ] || fail "после отката в схеме остались таблицы: $LEFT"
ok "схема вычищена до состояния «только служебные таблицы»"

step "8. Rollback общей схемы ячейки"
# До задачи 0103 разворачивался только арендатор: шаг 7 считает changeset'ы
# в его схеме и откатывает их, а до public и catalog дело не доходило вовсе —
# то есть откат changeset'ов ОБЩЕЙ схемы не выполнял никто. Схема арендатора
# одна на клиента, общая — одна на всю ячейку, и неверный откат здесь кладёт
# всех сразу.
#
# Проверяется тут ровно то же, что шагом 7 у арендатора: что Liquibase эти
# откаты УМЕЕТ ВЫПОЛНИТЬ — тела откатов выполнимы, порядок зависимостей
# сходится. Возвращают ли они схему к прежнему виду — другое утверждение,
# и на него отвечает перебор по шагам (db/verify-rollback.py): откат до
# пустоты проходит и при неверном откате отдельного changeset'а, потому что
# следующий снесёт объект целиком и спрячет разницу.
#
# Схемы арендаторов приходится снести ДО этого, и шаг поэтому стоит последним:
# donor ссылается внешними ключами на catalog.brand и catalog.model, а
# public_code выдаётся умолчанием через pgcrypto — то есть DROP TABLE
# catalog.brand и DROP EXTENSION упёрлись бы в зависимости живых схем,
# и красным оказался бы исправный откат.
$PSQL -c "DROP SCHEMA IF EXISTS t_000042 CASCADE;
          DROP SCHEMA IF EXISTS t_000043 CASCADE;" >/dev/null
CCNT=$($PSQL -tAc "SELECT count(*) FROM public.databasechangelog;")
$LB --changelog-file=changelog/db.changelog-catalog.xml $CRED \
    --liquibase-schema-name=public rollback-count --count="$CCNT"
ok "rollback общей схемы отработал ($CCNT changeset'ов)"

# Здесь проверяется ПОЛНАЯ пустота, в отличие от шага 7. У арендатора первый
# changeset не откатывают — его rollback делает DROP SCHEMA CASCADE и сносит
# вместе со схемой сам DATABASECHANGELOG. У каталога журнал лежит в public,
# а первый changeset заводит расширения: цепочка проходит до конца, и после
# неё не должно остаться ни схемы catalog, ни служебных таблиц каталога
# в public (реестр арендаторов, shedlock, хранилище сессий).
CLEFT=$($PSQL -tAc "SELECT count(*) FROM information_schema.schemata
                     WHERE schema_name = 'catalog';")
[ "$CLEFT" = "0" ] || fail "после отката общей схемы схема catalog осталась"
PLEFT=$($PSQL -tAc "SELECT coalesce(string_agg(table_name, ',' ORDER BY table_name), '')
                      FROM information_schema.tables
                     WHERE table_schema = 'public'
                       AND table_name NOT LIKE 'databasechangelog%';")
[ -z "$PLEFT" ] || fail "после отката общей схемы в public остались таблицы: $PLEFT"
ok "общая схема вычищена: ни catalog, ни служебных таблиц в public"

printf '\n\033[1;32mВсе проверки пройдены.\033[0m\n'
printf 'Погасить: docker compose -p %s down -v\n' "$PROJECT"
printf 'Заглянуть в базу: docker compose -p %s exec postgres psql -U app -d parts\n' "$PROJECT"
