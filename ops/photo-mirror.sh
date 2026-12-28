# Общий контракт трёх операций: один закрытый бакет обслуживает приложение,
# второй хранит зеркало. Рабочий ключ приложения не получает доступ к копии.
check_photo_dir() {
    [ -z "${PHOTO_DIR:-}" ] || { [ -d "$PHOTO_DIR" ] && [ -r "$PHOTO_DIR" ] && [ -x "$PHOTO_DIR" ]; } || {
        printf 'Явно заданное зеркало недоступно: %s. База не изменена.\n' "$PHOTO_DIR" >&2
        return 1
    }
}

external_photo_copy() {
    # Старые наборы могут иметь только каталог photos. Явный PHOTO_DIR позволяет
    # использовать проверенную локальную копию и при восстановлении на новой машине.
    [ -z "${PHOTO_DIR:-}" ] && { [ -n "${S3_BACKUP_BUCKET:-}" ] ||
        grep -q '^бакет копии снимков: ' "$1/manifest.txt" 2>/dev/null; }
}

photo_buckets() {
    if [ -z "${S3_BUCKET:-}" ] || [ -z "${S3_BACKUP_BUCKET:-}" ]; then
        echo 'Укажите S3_BUCKET и S3_BACKUP_BUCKET' >&2
        return 1
    fi
    LIVE_PHOTOS="cell/$S3_BUCKET"
    COPY_PHOTOS="archive/$S3_BACKUP_BUCKET"
    if [ "$S3_BUCKET" = "$S3_BACKUP_BUCKET" ]; then
        echo 'Укажите разные имена бакетов для снимков и копии' >&2
        return 1
    fi
}

photo_keys() {
    # Строка вывода mc ls для каталога и сообщение об ошибке не являются объектами.
    $COMPOSE run --rm -T mc ls --json --recursive "$1/" |
        python3 -c 'import json, sys
for line in sys.stdin:
    obj = json.loads(line)
    if obj["status"] != "success":
        sys.exit("Хранилище отказало при перечислении снимков")
    if obj["type"] == "file":
        print(obj["key"])'
}

restore_photo_objects() {
    local prefix="$1" sent got
    photo_buckets || return 1
    $COMPOSE run --rm -T mc stat "$COPY_PHOTOS" >/dev/null || return 1
    $COMPOSE run --rm -T mc stat "$LIVE_PHOTOS" >/dev/null || return 1
    sent=$(photo_keys "$COPY_PHOTOS$prefix" | wc -l) || return 1
    $COMPOSE run --rm -T mc mirror --overwrite --quiet "$COPY_PHOTOS$prefix/" "$LIVE_PHOTOS$prefix/" >/dev/null || return 1
    got=$(photo_keys "$LIVE_PHOTOS$prefix" | wc -l) || return 1
    photos_back_check "$((sent))" "$((got))" || return 1
    printf 'Снимков в хранилище: %d (из копии отправлено %d)\n' "$got" "$sent"
}
