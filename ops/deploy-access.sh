#!/usr/bin/env bash
# Доступ кнопки выкладки к стенду: ключ, отпечаток хоста, окружение GitHub.
#
#   ops/deploy-access.sh ключ prom
#   ops/deploy-access.sh стенд prom --host 1.2.3.4 --отпечаток SHA256:…
#   ops/deploy-access.sh секрет prom DEPLOY_SMOKE      # значение со stdin
#   ops/deploy-access.sh проверить prom
#   ops/deploy-access.sh --selftest
#
# Зачем он есть. До него доступ к стенду заводился руками: сгенерировать
# ключ, вспомнить про `restrict`, не забыть отпечаток хоста, разложить шесть
# секретов и три переменные по окружению в браузере — и всё это знал ровно
# один человек. Такой порядок не переживает ни отпуска, ни второго стенда,
# ни тестировщика, которому нужен свой ИФТ: «выложить может только владелец»
# — это не безопасность, а единственная точка отказа. Шаги здесь названы
# командами, значит их может повторить любой, у кого есть права на репозиторий
# и доступ к машине.
#
# ЧТО РЕШЕНО ЗА ВЛАДЕЛЬЦА (исполнитель, задача 0140 — сказать вслух):
#
# 1. Ключ СВОЙ НА КАЖДЫЙ СТЕНД, а не один на все три. Общий ключ означает,
#    что нажатие на ИФТ технически может дойти до ПРОМ: разделение стендов
#    держалось бы тогда на одном лишь тексте workflow. Ключей три, они
#    независимы, и отозвать ключ ИФТ можно, не трогая боевую ячейку.
#
# 2. `restrict` в authorized_keys, но БЕЗ принудительной команды. `restrict`
#    снимает проброс портов, агента, X11 и pty — всё, чего выкладке не нужно.
#    Принудительная команда (`command="…"`) была бы строже, но выкладка
#    запускает не одну команду, а несколько разных (rsync настроек, чтение
#    .env, ops/deploy.sh), — значит понадобился бы диспетчер-обёртка, то есть
#    НОВЫЙ КОД НА ПУТИ ВЫКЛАДКИ, который надо держать правдивым и который
#    сам станет местом отказа. Цена решения названа: ключ, утёкший из GitHub,
#    даёт оболочку на машине, а не только выкладку.
#
# 3. Отпечаток хоста СВЕРЯЕТСЯ, а не берётся молча. `ssh-keyscan` отвечает
#    тем, что ответил адрес, — то есть при перехвате адреса он честно принесёт
#    ключ перехватчика. Поэтому скрипт требует `--отпечаток`, прочитанный
#    на САМОЙ машине, и отказывается, если снятое не совпало. Без этого
#    `DEPLOY_SSH_KNOWN_HOSTS` был бы обрядом, а не проверкой.
#
# 4. Закрытая часть ключа НЕ ОСТАЁТСЯ в репозитории и не печатается. Она
#    живёт в ~/.parts-deploy-keys/<стенд> с правами 600 и уезжает в секрет
#    потоком из файла. Команда `забыть` стирает её, когда доступ настроен.
#
# Имена переменных латиницей не по вкусу, а по необходимости: bash не
# допускает кириллицу в именах и читает `стенд=prom` как команду «стенд».
set -euo pipefail

SELF="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"

# Точки подмены — только для самопроверки: ей нужно прогнать скрипт, не
# трогая ни настоящих ключей, ни настоящего репозитория, ни сети.
HOME_DIR="${DEPLOY_ACCESS_HOME:-$HOME}"
KEYSCAN="${DEPLOY_ACCESS_KEYSCAN:-ssh-keyscan}"
GH="${DEPLOY_ACCESS_GH:-gh}"
KEYS="$HOME_DIR/.parts-deploy-keys"

red()   { printf '\033[1;31m%s\033[0m\n' "$1" >&2; }
green() { printf '\033[1;32m%s\033[0m\n' "$1"; }
step()  { printf '\n\033[1m%s\033[0m\n' "$1"; }

fail() { red "$1"; exit 1; }

check_stand() {
  case "$1" in
    ift|psi|prom) ;;
    *) fail "Стенд «${1}» не из трёх: ift, psi, prom." ;;
  esac
}

repo_name() {
  "$GH" repo view --json nameWithOwner --jq .nameWithOwner 2>/dev/null \
    || fail "Не понял, какой это репозиторий. Запускать из рабочей копии, войдя в gh."
}

# Кто сейчас подтверждает выкладку на стенд, по словам самого GitHub. Одна
# функция на два места (после заведения окружения и «проверить»): два запроса
# с одним jq разъехались бы. Пусто — «никого ИЛИ спросить не вышло»; различать
# их здесь нечем, и обе беды для ПРОМ одинаково красные.
env_reviewers() {
  "$GH" api "repos/$1/environments/$2" \
    --jq '[.protection_rules[]?|select(.type=="required_reviewers")|.reviewers[]?.reviewer.login]|join(", ")' 2>/dev/null || true
}

# ── ключ ──────────────────────────────────────────────────────────────────
# Генерирует пару для одного стенда и печатает ровно ту строку, которую
# человек добавит на машине. Повторный запуск НЕ перетирает ключ молча:
# перетёртый ключ означает мгновенно сломанную выкладку этого стенда.
cmd_key() {
  local stand="$1"; check_stand "$stand"
  local file="$KEYS/$stand"

  mkdir -p "$KEYS"; chmod 700 "$KEYS"
  if [ -e "$file" ]; then
    fail "Ключ стенда «${stand}» уже есть: $file
Перевыпуск ломает выкладку этого стенда до момента, пока новый открытый ключ
не окажется на машине. Если это и нужно — уберите файл руками и повторите."
  fi

  ssh-keygen -t ed25519 -N '' -q -C "выкладка-$stand" -f "$file"
  chmod 600 "$file"

  step "1. Эту строку выполнить НА МАШИНЕ стенда «${stand}», под тем пользователем, которым ходит выкладка:"
  printf '\n'
  printf "mkdir -p ~/.ssh && chmod 700 ~/.ssh && echo '%s' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys\n" \
    "restrict $(cat "$file.pub")"
  printf '\n'
  step "2. Там же прочитать отпечаток хоста — его мы будем сверять, а не принимать на веру:"
  printf '\nssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub\n\n'
  step "3. Вернуться сюда и выполнить (подставив адрес и прочитанный отпечаток):"
  printf '\nops/deploy-access.sh стенд %s --host АДРЕС --отпечаток SHA256:…\n\n' "$stand"
  green "Закрытая часть лежит в $file и никуда не печатается."
}

# ── стенд ─────────────────────────────────────────────────────────────────
# Заводит окружение, сверяет отпечаток и раскладывает секреты с переменными.
cmd_stand() {
  local stand="$1"; shift; check_stand "$stand"
  local host='' user='deploy' port='22' path='parts-platform' url='' fp='' reviewer=''

  while [ $# -gt 0 ]; do
    case "$1" in
      --host)           host="$2"; shift 2 ;;
      --user)           user="$2"; shift 2 ;;
      --port)           port="$2"; shift 2 ;;
      --path)           path="$2"; shift 2 ;;
      --url)            url="$2"; shift 2 ;;
      --отпечаток)      fp="$2"; shift 2 ;;
      --подтверждающий) reviewer="$2"; shift 2 ;;
      *) fail "Не знаю ключа «${1}»." ;;
    esac
  done

  [ -n "$host" ] || fail "Не задан --host: адрес машины стенда."
  local file="$KEYS/$stand"
  [ -f "$file" ] || fail "Нет ключа стенда «${stand}». Сначала: ops/deploy-access.sh ключ $stand"

  # Отпечаток обязателен ВЕЗДЕ, а не только на ПРОМ. Стенд, на который можно
  # въехать перехватом адреса, отдаёт ключ, которым ходят и на соседние.
  [ -n "$fp" ] || fail "Не задан --отпечаток.
Прочитайте его НА САМОЙ МАШИНЕ (ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub)
и передайте сюда. Снятое с сети сверяется с ним: ssh-keyscan принесёт ключ
того, кто ответил по адресу, — при перехвате это будет ключ перехватчика."

  step "Снимаю ключ хоста $host:$port и сверяю с тем, что вы прочитали на машине"
  local scanned
  scanned="$("$KEYSCAN" -p "$port" "$host" 2>/dev/null || true)"
  [ -n "$scanned" ] || fail "Хост $host:$port не ответил ни одним ключом."

  local prints
  prints="$(printf '%s\n' "$scanned" | ssh-keygen -lf - 2>/dev/null | awk '{print $2}')"
  if ! printf '%s\n' "$prints" | grep -qxF "$fp"; then
    fail "Отпечаток НЕ СОВПАЛ.
Вы назвали: $fp
Адрес отдал: $(printf '%s' "$prints" | tr '\n' ' ')
Это либо опечатка, либо по адресу отвечает не та машина. Секреты не заливаю."
  fi
  green "Отпечаток совпал."

  local R; R="$(repo_name)"

  step "Завожу окружение «${stand}»"
  if [ "$stand" = prom ]; then
    # ПРОМ без подтверждающего — это кнопка, которой живые данные клиента
    # выкладывает любой, у кого есть доступ к Actions. Логин по умолчанию —
    # владелец репозитория.
    local who id
    who="${reviewer:-$("$GH" repo view --json owner --jq .owner.login 2>/dev/null || true)}"
    [ -n "$who" ] || fail "Не понял, кто подтверждает выкладку на ПРОМ: владельца репозитория узнать не вышло.
Назовите логин явно: --подтверждающий ЛОГИН. Окружение не заводилось."
    # Пустой или нечисловой ответ — не значение. Пустой id уходил в тело как
    # {"id":} — невалидный JSON; хуже, если GitHub стерпит тело без reviewers:
    # окружение prom заведётся без подтверждающего, а команда отчитается успехом.
    id="$("$GH" api "users/$who" --jq .id 2>/dev/null || true)"
    case "$id" in
      ''|*[!0-9]*)
        fail "GitHub не назвал номер пользователя «${who}» (ответ: «${id:-пусто}»).
Либо такого логина нет, либо опечатка, либо GitHub не ответил. Окружение
«${stand}» НЕ заводилось: без подтверждающего на ПРОМ выложит любой.
Укажите логин явно: --подтверждающий ЛОГИН." ;;
    esac
    printf '{"reviewers":[{"type":"User","id":%s}],"deployment_branch_policy":null}' "$id" \
      | "$GH" api -X PUT "repos/$R/environments/$stand" --input - >/dev/null
    # Принять запрос и сделать то, о чём просили, — разные вещи: спрашиваем
    # GitHub, что подтверждающий действительно стоит, а не верим молчанию PUT.
    local got; got="$(env_reviewers "$R" "$stand")"
    if ! printf '%s\n' "$got" | tr ',' '\n' | sed 's/^ *//' | grep -qixF "$who"; then
      fail "Окружение «${stand}» заведено, но подтверждающего «${who}» GitHub за ним не видит (видит: «${got:-никого}»).
На ПРОМ выложит любой — секреты НЕ заливаю. Проверьте Settings → Environments → ${stand}
и повторите команду."
    fi
    green "Подтверждающий: $who"
  else
    "$GH" api -X PUT "repos/$R/environments/$stand" >/dev/null
  fi

  step "Раскладываю секреты и переменные"
  "$GH" secret set DEPLOY_SSH_KEY  --env "$stand" --repo "$R" < "$file"
  printf '%s' "$host"    | "$GH" secret set DEPLOY_SSH_HOST --env "$stand" --repo "$R"
  printf '%s' "$user"    | "$GH" secret set DEPLOY_SSH_USER --env "$stand" --repo "$R"
  printf '%s\n' "$scanned" | "$GH" secret set DEPLOY_SSH_KNOWN_HOSTS --env "$stand" --repo "$R"
  "$GH" variable set DEPLOY_SSH_PORT --env "$stand" --repo "$R" --body "$port"
  "$GH" variable set DEPLOY_PATH     --env "$stand" --repo "$R" --body "$path"
  # Через `if`, а не `[ -n … ] && …`: при незаданном адресе такая строка
  # отдаёт ненулевой код, и `set -e` валит скрипт ПОСЛЕ того, как все секреты
  # уже залиты, — доступ настроен, а команда «упала», и человек идёт
  # перезаливать. Поймано самопроверкой, а не чтением.
  if [ -n "$url" ]; then
    "$GH" variable set STAND_URL --env "$stand" --repo "$R" --body "$url"
  fi

  # Проверка ЗОВЁТСЯ, а не советуется (задача 0240): совет, который никто
  # не выполнил, от выполненного не отличить, а залитое могло не лечь
  # (gh secret set вернул 0, в окружении секрета нет). Два секрета, которые
  # знает только человек, проверка называет «ожидаемо», а не красным.
  step "Проверяю, что залитое легло (спрашиваю у GitHub, а не верю ответу заливки)"
  cmd_check "$stand" после-стенда
  printf '\n'
  green "Осталось два секрета, которые знает только человек:"
  printf '  ops/deploy-access.sh секрет %s DEPLOY_FEED_URLS   # ссылки на прайсы через пробел, либо слово «нет»\n' "$stand"
  printf '  ops/deploy-access.sh секрет %s DEPLOY_SMOKE       # три строки: код компании, логин продавца, пароль\n' "$stand"
  printf '  ops/deploy-access.sh проверить %s                  # когда оба введены — полный ответ\n' "$stand"
}

# ── секрет ────────────────────────────────────────────────────────────────
# Значение читается со stdin и НЕ принимается аргументом: аргументы видны
# в `ps` любому на машине и оседают в истории оболочки. Тем же доводом живут
# ops/migrate-tenants.sh и шаги кнопки, кладущие .deploy-feeds и .deploy-smoke.
cmd_secret() {
  local stand="$1" name="$2"; check_stand "$stand"
  shift 2
  [ $# -eq 0 ] || fail "Значение секрета аргументом не принимается — его видно в «ps» и в истории команд.
Наберите:  ops/deploy-access.sh секрет $stand $name
и введите значение, закончив Ctrl-D."
  case "$name" in
    DEPLOY_FEED_URLS|DEPLOY_SMOKE|DEPLOY_SSH_KEY|DEPLOY_SSH_HOST|DEPLOY_SSH_USER|DEPLOY_SSH_KNOWN_HOSTS) ;;
    *) fail "Секрета «${name}» кнопка не читает. Список — docs/deploy-button.md." ;;
  esac
  local R; R="$(repo_name)"
  "$GH" secret set "$name" --env "$stand" --repo "$R"
  green "Секрет $name окружения «${stand}» записан."
}

# ── проверить ─────────────────────────────────────────────────────────────
# Отвечает на вопрос «доедет ли кнопка»: перечисляет, чего не хватает,
# и отказывает, если не хватает хоть чего-нибудь.
cmd_check() {
  local stand="$1" after_stand="${2:-}"; check_stand "$stand"
  local R; R="$(repo_name)"
  local bad=0

  step "Окружение «${stand}» в $R"
  local have name
  have="$("$GH" api "repos/$R/environments/$stand/secrets" --jq '.secrets[].name' 2>/dev/null || true)"
  for name in DEPLOY_SSH_KEY DEPLOY_SSH_HOST DEPLOY_SSH_USER DEPLOY_SSH_KNOWN_HOSTS DEPLOY_FEED_URLS DEPLOY_SMOKE; do
    if printf '%s\n' "$have" | grep -qxF "$name"; then
      printf '  ✓ %s\n' "$name"
    elif [ -n "$after_stand" ] && { [ "$name" = DEPLOY_FEED_URLS ] || [ "$name" = DEPLOY_SMOKE ]; }; then
      # Эти два знает только человек: сразу после заведения стенда их нет
      # законно, и красное здесь приучило бы не читать красное.
      printf '  · %s — ещё не задан (вводит человек, команда ниже)\n' "$name"
    else
      printf '  ✗ %s — не задан\n' "$name"; bad=1
    fi
  done

  # Переменные сверяются ПОИМЁННО, как секреты (задача 0240): раньше они только
  # печатались, и опечатка в имени (DEPLOY_SSH_PROT) оставляла порт 22 тихо.
  # Какие из них обязательны, измерено по .github/workflows/deploy.yml: НИ ОДНА —
  # у порта и каталога там умолчания (22 и parts-platform), STAND_URL нужен
  # только для ссылки на странице Environments. Поэтому отсутствие не краснит
  # (красное на исправном стенде дороже пропуска), а называет, что будет
  # вместо неё; краснит неспрошенное и негодное значение порта, а чужое имя
  # только предупреждает.
  local vars vrc=0 known="DEPLOY_SSH_PORT DEPLOY_PATH STAND_URL" val vname
  vars="$("$GH" api "repos/$R/environments/$stand/variables" --jq '.variables[]|"\(.name)=\(.value)"' 2>&1)" || vrc=$?
  if [ "$vrc" != 0 ]; then
    printf '  ✗ переменные окружения не спросились (gh вышел кодом %s: %s)\n' "$vrc" "$(printf '%s' "$vars" | tr '\n' ' ' | cut -c1-120)"
    bad=1
  else
    for vname in $known; do
      val="$(printf '%s\n' "$vars" | sed -n "s/^${vname}=//p" | sed -n 1p)"
      if [ -n "$val" ]; then
        case "$vname" in
          DEPLOY_SSH_PORT)
            case "$val" in
              *[!0-9]*) printf '  ✗ %s=%s — порт не число, ssh не подключится\n' "$vname" "$val"; bad=1 ;;
              *) if [ "$val" -ge 1 ] && [ "$val" -le 65535 ]; then printf '  ✓ %s=%s\n' "$vname" "$val"
                 else printf '  ✗ %s=%s — вне 1–65535\n' "$vname" "$val"; bad=1; fi ;;
            esac ;;
          *) printf '  ✓ %s=%s\n' "$vname" "$val" ;;
        esac
      else
        case "$vname" in
          DEPLOY_SSH_PORT) printf '  · %s не задана — кнопка берёт 22\n' "$vname" ;;
          DEPLOY_PATH)     printf '  · %s не задана — кнопка берёт parts-platform\n' "$vname" ;;
          STAND_URL)       printf '  · %s не задана — на странице Environments не будет ссылки\n' "$vname" ;;
        esac
      fi
    done
    local other
    for other in $(printf '%s\n' "$vars" | sed -n 's/=.*//p'); do
      case " $known " in
        *" $other "*) ;;
        *) printf '  ! переменная %s кнопке неизвестна — опечатка в имени? (читаются: %s)\n' "$other" "$known" ;;
      esac
    done
  fi

  if [ "$stand" = prom ]; then
    local revs
    revs="$(env_reviewers "$R" "$stand")"
    if [ -n "$revs" ]; then printf '  ✓ подтверждают: %s\n' "$revs"
    else printf '  ✗ подтверждающего нет — на ПРОМ выложит любой\n'; bad=1; fi
  fi

  # Вход ключом отсюда не проверяется, и это сказано вслух, а не скрыто:
  # адрес машины лежит СЕКРЕТОМ, прочитать его через API нельзя, а врать
  # «доступ есть» на непроверенном входе хуже, чем не проверять вовсе.
  local file="$KEYS/$stand"
  if [ -f "$file" ]; then
    step "Вход проверьте сами — адрес лежит секретом и мне не виден:"
    printf '  ssh -i %s -o BatchMode=yes <пользователь>@<адрес> "echo доступ есть"\n' "$file"
  else
    printf '\n  закрытого ключа стенда здесь нет (%s) — это нормально, если доступ заводили с другой машины\n' "$file"
  fi

  [ "$bad" = 0 ] || fail "Кнопка на «${stand}» сейчас не доедет — смотрите отметки ✗ выше."
  # Вход ключом отсюда не проверяется вовсе — адрес машины лежит секретом, —
  # и это сказано словами. Секреты и переменные сверены поимённо (0240).
  if [ -n "$after_stand" ]; then
    green "Залитое легло: окружение «${stand}» отвечает так, как заливали."
  else
    green "Секреты окружения «${stand}» заданы, переменные сверены поимённо."
  fi
  printf '  вход ключом здесь НЕ проверялся — см. строки выше\n'
}

# ── забыть ────────────────────────────────────────────────────────────────
cmd_forget() {
  local stand="$1"; check_stand "$stand"
  local file="$KEYS/$stand"
  [ -f "$file" ] || fail "Закрытого ключа стенда «${stand}» здесь и нет."
  rm -f "$file" "$file.pub"
  green "Закрытый ключ стенда «${stand}» стёрт с этой машины. В GitHub он остался — выкладка работает."
}

# ── самопроверка ──────────────────────────────────────────────────────────
# Проверяется то, что нельзя установить чтением: отказы. Скрипт, который
# не отказывает на подделке, хуже отсутствующего — он выдаёт настроенный
# доступ там, где доступа нет.
selftest() {
  local base; base="$(mktemp -d)"
  local bad=0

  # Подменный gh заводится ПЕРВЫМ делом и подставляется во ВСЕ пробы.
  # Разбор PR #253 показал, чем это было раньше: gh подменялся ровно в одной
  # пробе из одиннадцати, и выпотрошенный сторож доходил до repo_name(),
  # где падал настоящий gh — неаутентифицированный на раннере. Проба
  # засчитывала ЧУЖОЙ ненулевой код за отказ сторожа, и пять проб
  # не утверждали ничего: сверка отпечатка, запрет значения аргументом,
  # перевыпуск, требование --отпечаток и незнакомое имя секрета оставались
  # зелёными со снятыми проверками.
  local fakegh="$base/gh"
  {
    printf '#!/bin/sh\n'
    printf 'echo "ВЫЗВАН: $*" >> %s/gh.log\n' "$base"
    printf 'case "$*" in\n'
    printf '  *"--json nameWithOwner"*) echo "owner/repo" ;;\n'
    printf '  *"--json owner"*) echo "hozyain" ;;\n'
    # Режимы подложенных ответов задаёт окружение пробы (0141): FAKE_GH_USER
    # не задан — номер 42, задан пустым — пустой ответ, задан словом — слово.
    printf '  *users/*) echo "${FAKE_GH_USER-42}" ;;\n'
    # Состояние окружения (0240): заливка ложится в файлы, листинги читают их.
    # FAKE_GH_DROP — заливка «успешна», но не легла (ровно то, что проверка
    # после заведения обязана заметить); FAKE_GH_VARS_FAIL — GitHub не ответил.
    printf '  *"secret set"*) cat >/dev/null; [ -n "${FAKE_GH_DROP:-}" ] || echo "$3" >> %s/secrets.state ;;\n' "$base"
    printf '  *"variable set"*) for a; do last=$a; done; [ -n "${FAKE_GH_DROP:-}" ] || echo "$3=$last" >> %s/vars.state ;;\n' "$base"
    printf '  *"-X PUT"*"--input -"*) cat >/dev/null ;;\n'
    printf '  *"-X PUT"*) ;;\n'
    printf '  *environments/prom*protection_rules*) [ -n "${FAKE_GH_NO_REVIEWERS:-}" ] || echo hozyain ;;\n'
    printf '  */secrets*) cat %s/secrets.state 2>/dev/null ;;\n' "$base"
    printf '  */variables*) [ -z "${FAKE_GH_VARS_FAIL:-}" ] || { echo "HTTP 502" >&2; exit 1; }; cat %s/vars.state 2>/dev/null; [ -z "${FAKE_GH_EXTRA_VAR:-}" ] || echo "$FAKE_GH_EXTRA_VAR" ;;\n' "$base"
    printf 'esac\n'
    printf 'exit 0\n'
  } > "$fakegh"; chmod +x "$fakegh"

  printf 'Самопроверка ops/deploy-access.sh\n'

  # Настоящий gh принимает тело до ответа; заглушка без чтения stdin
  # закрывала pipe раньше printf и случайно роняла cmd_stand под pipefail.
  # PUT без --input не читает stdin: там тела запроса нет.
  # Вход больше буфера pipe делает раннее закрытие читающей стороны
  # воспроизводимым: маленький printf успевал записать и скрывал EPIPE.
  # Обе команды получают только пробелы, настоящих секретов здесь нет.
  probe_input() {
    local title="$1"; shift
    local codes=()
    if printf '%1048576s' '' | FAKE_GH_DROP=1 "$fakegh" "$@"; then
      codes=("${PIPESTATUS[@]}")
    else
      codes=("${PIPESTATUS[@]}")
    fi
    if [ "${codes[0]}" = 0 ] && [ "${codes[1]}" = 0 ]; then
      printf '  ✓ подложный gh дочитывает stdin: %s\n' "$title"
    else
      red "  ✗ подложный gh не дочитал stdin: $title (писатель ${codes[0]}, gh ${codes[1]})"
      bad=$((bad+1))
    fi
  }
  probe_input 'secret set' secret set DEPLOY_SMOKE --env ift --repo owner/repo
  probe_input 'PUT --input -' api -X PUT repos/owner/repo/environments/prom --input -

  run()  { env DEPLOY_ACCESS_HOME="$base" DEPLOY_ACCESS_GH="$fakegh" "$SELF" "$@"; }
  runk() { env DEPLOY_ACCESS_HOME="$base" DEPLOY_ACCESS_GH="$fakegh" \
               DEPLOY_ACCESS_KEYSCAN="$base/keyscan" "$SELF" "$@"; }

  # Мало ненулевого кода — надо установить, что отказал НАШ сторож, а не
  # упавшая рядом чужая программа. Поэтому проба требует ещё и кусок нашего
  # сообщения: без этого «отказ» ssh-keygen, спрашивающего про перезапись,
  # или падение gh засчитывались за работу защиты.
  probe() {
    local title="$1" want="$2"; shift 2
    # `out=$(…)` под `set -e` — это команда, и её ненулевой код убивает
    # самопроверку МОЛЧА: первая же проба, которая обязана отказать, обрывала
    # прогон сразу после заголовка. Прежняя редакция пряталась за `if`,
    # эта обязана ловить код явно.
    local out rc=0
    out="$("$@" 2>&1)" || rc=$?
    if [ "$rc" = 0 ]; then
      red "  ✗ $title — прошло, а должно было отказать"; bad=$((bad+1)); return
    fi
    case "$out" in
      *"$want"*) printf '  ✓ %s\n' "$title" ;;
      *) red "  ✗ $title — отказ есть, но НЕ наш (ждали «${want}»)"; bad=$((bad+1)) ;;
    esac
  }

  probe "стенд не из трёх — отказ" "не из трёх" run ключ бухгалтерия
  probe "незнакомая команда — отказ" "Не знаю команды" run разложить-всё

  run ключ ift >/dev/null 2>&1 || true
  if [ -f "$base/.parts-deploy-keys/ift" ]; then
    printf '  ✓ ключ заведён\n'
    # Порядок не произволен: на Linux `stat -f` — это не формат, а
    # `--file-system`; он печатает сведения о ФС в stdout и не даёт откату
    # сработать, так что в mode попадает простыня про блоки и иноды.
    # Сначала GNU (`-c`), потом BSD (`-f`). Поймано красным CI.
    local mode
    mode="$(stat -c '%a' "$base/.parts-deploy-keys/ift" 2>/dev/null \
         || stat -f '%Lp' "$base/.parts-deploy-keys/ift" 2>/dev/null)"
    if [ "$mode" = 600 ]; then printf '  ✓ закрытая часть 600\n'
    else red "  ✗ закрытая часть $mode, а должна быть 600"; bad=$((bad+1)); fi
    # Не конвейером в `grep -q`: тот закрывает поток на первом совпадении,
    # печатающая сторона получает EPIPE, и `pipefail` объявляет отказом
    # как раз успешный случай — первая редакция этой пробы так и покраснела.
    local printed
    printed="$(run ключ psi 2>/dev/null || true)"
    case "$printed" in
      *"restrict ssh-ed25519 "*) printf '  ✓ строка authorized_keys несёт restrict\n' ;;
      *) red "  ✗ в напечатанной строке authorized_keys нет restrict"; bad=$((bad+1)) ;;
    esac
  else
    red "  ✗ ключ не завёлся"; bad=$((bad+1))
  fi

  probe "повторный выпуск не перетирает ключ молча" "уже есть" run ключ ift
  probe "стенд без --отпечаток — отказ" "Не задан --отпечаток" run стенд ift --host 192.0.2.1

  # Подменяем keyscan: пусть отвечает ключом, отпечаток которого заведомо
  # не тот, что назвал человек.
  {
    printf '#!/bin/sh\n'
    printf 'sed "s|^|192.0.2.1 |" %s/.parts-deploy-keys/ift.pub\n' "$base"
  } > "$base/keyscan"; chmod +x "$base/keyscan"

  # Мало отказа: надо убедиться, что до заливки дело НЕ дошло. С этого края
  # дыра опаснее — сторож со снятой сверкой доходил до `secret set` и отдавал
  # ноль, то есть самопроверка на машине разработчика залила бы ключ
  # в настоящее окружение.
  : > "$base/gh.log"
  probe "чужой отпечаток — отказ" "Отпечаток НЕ СОВПАЛ" \
    runk стенд ift --host 192.0.2.1 --отпечаток 'SHA256:заведомо-не-тот'
  if grep -q 'secret set' "$base/gh.log" 2>/dev/null; then
    red "  ✗ при чужом отпечатке секреты ВСЁ РАВНО заливались"; bad=$((bad+1))
  else
    printf '  ✓ при чужом отпечатке заливки не было\n'
  fi

  # Обратный край: на совпавшем отпечатке дело обязано дойти до заливки —
  # иначе сторож отказывает всегда и не проверяет ничего.
  local real_fp
  real_fp="$(ssh-keygen -lf "$base/.parts-deploy-keys/ift.pub" | awk '{print $2}')"
  : > "$base/gh.log"
  if runk стенд ift --host 192.0.2.1 --отпечаток "$real_fp" >/dev/null 2>&1 \
     && grep -q 'secret set DEPLOY_SSH_KEY' "$base/gh.log"; then
    printf '  ✓ совпавший отпечаток — секреты заливаются\n'
  else
    red "  ✗ на совпавшем отпечатке заливка не дошла: сторож отказывает всегда"; bad=$((bad+1))
  fi

  # ПРОМ обязан получить подтверждающего: без него живые данные клиента
  # выкладывает любой, у кого есть доступ к Actions.
  run ключ prom >/dev/null 2>&1 || true
  : > "$base/gh.log"
  if runk стенд prom --host 192.0.2.1 --отпечаток "$real_fp" >/dev/null 2>&1 \
     && grep -q 'environments/prom' "$base/gh.log" \
     && grep -q 'reviewers\|--input' "$base/gh.log"; then
    printf '  ✓ ПРОМ заводится с подтверждающим\n'
  else
    red "  ✗ ПРОМ заведён без подтверждающего"; bad=$((bad+1))
  fi

  # Пустота от gh — не значение (задача 0141). Мало отказа словами: PUT
  # окружения не должен быть послан вовсе, иначе невалидное тело уже ушло,
  # а секреты — тем более. Журнал подменного gh видит и то, и другое.
  : > "$base/gh.log"
  FAKE_GH_USER= probe "ПРОМ: gh отдал пустой номер — отказ, логин назван" "«hozyain»" \
    runk стенд prom --host 192.0.2.1 --отпечаток "$real_fp"
  if grep -q 'X PUT' "$base/gh.log" || grep -q 'secret set' "$base/gh.log"; then
    red "  ✗ при пустом номере PUT окружения или заливка секретов ВСЁ РАВНО ушли"; bad=$((bad+1))
  else
    printf '  ✓ при пустом номере PUT и заливки не было\n'
  fi
  : > "$base/gh.log"
  FAKE_GH_USER=nobody probe "ПРОМ: gh отдал не число — отказ" "GitHub не назвал номер" \
    runk стенд prom --host 192.0.2.1 --отпечаток "$real_fp" --подтверждающий опечатка
  if grep -q 'X PUT' "$base/gh.log"; then
    red "  ✗ при нечисловом номере PUT ушёл"; bad=$((bad+1))
  else
    printf '  ✓ при нечисловом номере PUT не было\n'
  fi
  # Обратный край: GitHub принял PUT, но подтверждающего за окружением не
  # видит — молчание PUT не доказательство, секреты не заливаются.
  : > "$base/gh.log"
  FAKE_GH_NO_REVIEWERS=1 probe "ПРОМ: GitHub не видит подтверждающего после PUT — отказ" "не видит" \
    runk стенд prom --host 192.0.2.1 --отпечаток "$real_fp"
  if grep -q 'secret set' "$base/gh.log"; then
    red "  ✗ без подтверждающего секреты ВСЁ РАВНО заливались"; bad=$((bad+1))
  else
    printf '  ✓ без подтверждающего заливки не было\n'
  fi

  # «проверить» обязана краснеть на неполном окружении: после заведения
  # стендов выше в окружении нет двух секретов, которые вводит человек.
  probe "проверить краснеет на неполном окружении" "не доедет" run проверить ift

  # ── Отчёт говорит о результате, а не о запуске (задача 0240) ──────────────
  # Пустое окружение, стенд заводится с нуля, адрес указан.
  : > "$base/secrets.state"; : > "$base/vars.state"
  local sout src=0
  sout="$(runk стенд ift --host 192.0.2.1 --отпечаток "$real_fp" --url http://stand.example 2>&1)" || src=$?
  if [ "$src" = 0 ] && [[ $sout == *"Залитое легло"* ]] && [[ $sout == *"STAND_URL=http://stand.example"* ]] \
     && [[ $sout == *"ещё не задан"* ]]; then
    printf '  ✓ стенд сам зовёт проверку: залитое видно в ответе GitHub, два секрета человека — «ожидаемо»\n'
  else
    red "  ✗ после заведения стенда проверка не позвана или краснит ожидаемое (код $src)"
    printf '%s\n' "$sout" | sed 's/^/      /' >&2; bad=$((bad+1))
  fi

  # Заливка «прошла» (gh вернул 0), а в окружении ничего нет.
  : > "$base/secrets.state"; : > "$base/vars.state"
  src=0
  sout="$(FAKE_GH_DROP=1 runk стенд ift --host 192.0.2.1 --отпечаток "$real_fp" 2>&1)" || src=$?
  if [ "$src" != 0 ] && [[ $sout == *"DEPLOY_SSH_KEY — не задан"* ]] && [[ $sout != *"Залитое легло"* ]]; then
    printf '  ✓ заливка не легла — стенд краснеет и не говорит «легло»\n'
  else
    red "  ✗ незалитые секреты не замечены после заведения стенда (код $src)"
    printf '%s\n' "$sout" | sed 's/^/      /' >&2; bad=$((bad+1))
  fi

  # Возврат дефекта: копия без вызова проверки пропускает ту же незалитую заливку.
  grep -v '^  cmd_check "\$stand" после-стенда$' "$SELF" > "$base/bez-proverki.sh"; chmod +x "$base/bez-proverki.sh"
  : > "$base/secrets.state"; : > "$base/vars.state"
  src=0
  sout="$(FAKE_GH_DROP=1 env DEPLOY_ACCESS_HOME="$base" DEPLOY_ACCESS_GH="$fakegh" \
          DEPLOY_ACCESS_KEYSCAN="$base/keyscan" "$base/bez-proverki.sh" стенд ift --host 192.0.2.1 --отпечаток "$real_fp" 2>&1)" || src=$?
  if cmp -s "$SELF" "$base/bez-proverki.sh"; then
    red "  ✗ возврат дефекта: строка вызова проверки не найдена в скрипте"; bad=$((bad+1))
  elif [ "$src" = 0 ]; then
    printf '  ✓ возврат дефекта: без вызова проверки незалитое проходит с кодом 0\n'
  else
    red "  ✗ возврат дефекта: копия без проверки обязана пропустить незалитое (код $src)"; bad=$((bad+1))
  fi

  # Переменные — поимённо. Полное окружение: все шесть секретов.
  printf '%s\n' DEPLOY_SSH_KEY DEPLOY_SSH_HOST DEPLOY_SSH_USER DEPLOY_SSH_KNOWN_HOSTS DEPLOY_FEED_URLS DEPLOY_SMOKE > "$base/secrets.state"
  printf 'DEPLOY_SSH_PORT=2222\n' > "$base/vars.state"
  src=0; sout="$(run проверить ift 2>&1)" || src=$?
  if [ "$src" = 0 ] && [[ $sout == *"DEPLOY_SSH_PORT=2222"* ]] && [[ $sout == *"DEPLOY_PATH не задана — кнопка берёт parts-platform"* ]]; then
    printf '  ✓ переменные сверены поимённо: заданная названа, незаданная — с тем, что будет вместо неё\n'
  else
    red "  ✗ полное окружение обязано проходить, переменные — называться (код $src)"
    printf '%s\n' "$sout" | sed 's/^/      /' >&2; bad=$((bad+1))
  fi
  src=0; sout="$(FAKE_GH_EXTRA_VAR='DEPLOY_SSH_PROT=2222' run проверить ift 2>&1)" || src=$?
  if [[ $sout == *"DEPLOY_SSH_PROT кнопке неизвестна"* ]]; then
    printf '  ✓ переменная с опечаткой в имени названа\n'
  else
    red "  ✗ опечатка в имени переменной не замечена"; printf '%s\n' "$sout" | sed 's/^/      /' >&2; bad=$((bad+1))
  fi
  printf 'DEPLOY_SSH_PORT=dvadtsat\n' > "$base/vars.state"
  src=0; sout="$(run проверить ift 2>&1)" || src=$?
  if [ "$src" != 0 ] && [[ $sout == *"порт не число"* ]]; then
    printf '  ✓ негодный порт — красное\n'
  else
    red "  ✗ порт «dvadtsat» обязан краснить проверку (код $src)"; bad=$((bad+1))
  fi
  printf 'DEPLOY_SSH_PORT=2222\n' > "$base/vars.state"
  src=0; sout="$(FAKE_GH_VARS_FAIL=1 run проверить ift 2>&1)" || src=$?
  if [ "$src" != 0 ] && [[ $sout == *"переменные окружения не спросились"* ]]; then
    printf '  ✓ GitHub не ответил про переменные — «не спросились», а не «нет ни одной»\n'
  else
    red "  ✗ отказ GitHub по переменным выдан за пустой список (код $src)"
    printf '%s\n' "$sout" | sed 's/^/      /' >&2; bad=$((bad+1))
  fi

  # «забыть» стирает закрытую часть и говорит, если стирать нечего.
  if run забыть prom >/dev/null 2>&1 && [ ! -f "$base/.parts-deploy-keys/prom" ]; then
    printf '  ✓ забыть стирает закрытую часть\n'
  else
    red "  ✗ забыть не стёрло закрытую часть"; bad=$((bad+1))
  fi
  probe "забыть на отсутствующем ключе — отказ" "здесь и нет" run забыть prom

  probe "значение секрета аргументом не принимается" "аргументом не принимается" \
    run секрет ift DEPLOY_SMOKE пароль123
  probe "незнакомый секрет — отказ" "кнопка не читает" run секрет ift ЧУЖОЙ_СЕКРЕТ

  rm -rf "$base"
  if [ "$bad" = 0 ]; then green "Самопроверка пройдена: отказы и разбор. Стенд не проверялся — для этого «проверить <стенд>»."; else fail "Самопроверка провалена: $bad."; fi
}

what="${1:---help}"
case "$what" in
  --selftest) selftest ;;
  ключ)      shift; [ $# -ge 1 ] || fail "Какой стенд? ops/deploy-access.sh ключ prom"; cmd_key "$@" ;;
  стенд)     shift; [ $# -ge 1 ] || fail "Какой стенд?"; cmd_stand "$@" ;;
  секрет)    shift; [ $# -ge 2 ] || fail "ops/deploy-access.sh секрет <стенд> <ИМЯ>"; cmd_secret "$@" ;;
  проверить) shift; [ $# -ge 1 ] || fail "Какой стенд?"; cmd_check "$@" ;;
  забыть)    shift; [ $# -ge 1 ] || fail "Какой стенд?"; cmd_forget "$@" ;;
  --help|-h) sed -n '2,9p' "$SELF" ;;
  *) fail "Не знаю команды «${what}». Есть: ключ, стенд, секрет, проверить, забыть, --selftest." ;;
esac
