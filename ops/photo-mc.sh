#!/bin/sh
# Ключ с "/" или "+" легален у S3. Передаём значения отдельно, без сборки URL с паролем.
# Для проверки копии достаточно одного archive, даже когда рабочий S3 недоступен.
set -eu
cell_ready= archive_ready=
for arg do
    case "$arg" in
        cell/*)
            if [ -z "$cell_ready" ]; then
                mc alias set cell "$S3_ENDPOINT" "$S3_ACCESS_KEY" "$S3_SECRET_KEY" >/dev/null
                cell_ready=yes
            fi ;;
        archive/*)
            if [ -z "$archive_ready" ]; then
                mc alias set archive "${S3_BACKUP_ENDPOINT:?укажите S3_BACKUP_ENDPOINT}" \
                    "${S3_BACKUP_ACCESS_KEY:?укажите ключ копии}" "${S3_BACKUP_SECRET_KEY:?укажите секрет копии}" >/dev/null
                archive_ready=yes
            fi ;;
    esac
done
exec mc "$@"
