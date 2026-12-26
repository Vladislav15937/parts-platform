#!/usr/bin/env bash
# SQL короткой транзакции удаления схемы. Тот же порядок, что у читателя
# CatalogTableLocks: до первого обращения к данным захватить catalog по OID.
# pg_restore/COPY/индексы/зеркало выполняются ПОСЛЕ COMMIT этого SQL.
restore_drop_sql() {
    [[ "$1" =~ ^t_[0-9]{6,}$ ]] || { echo 'Неверное имя схемы арендатора' >&2; return 2; }
    cat <<'SQL'
BEGIN;
DO $catalog_locks$
DECLARE relation_name text;
BEGIN
    FOR relation_name IN
        SELECT format('%I.%I', n.nspname, c.relname)
          FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'catalog' AND c.relkind IN ('r', 'p')
         ORDER BY c.oid
    LOOP
        EXECUTE 'LOCK TABLE ONLY ' || relation_name || ' IN ACCESS EXCLUSIVE MODE';
    END LOOP;
END
$catalog_locks$;
SQL
    printf 'DROP SCHEMA IF EXISTS %s CASCADE;\nCOMMIT;\n' "$1"
}
if [[ "${BASH_SOURCE[0]}" = "$0" ]]; then
    [ "$#" = 1 ] || { echo 'Укажите схему арендатора' >&2; exit 2; }
    restore_drop_sql "$1"
fi
