#!/usr/bin/env python3
"""Подготовить логическую копию между двумя базами одного PostgreSQL 16.

Вызывается ops/deploy.sh. Имена публикации, слота и подписки сохраняются
до первого изменения, чтобы --abort мог убрать их после разрыва связи.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import queue
import shlex
import subprocess
import sys
import threading
import time
import uuid


def ident(value):
    return '"' + value.replace('"', '""') + '"'


def literal(value):
    return "'" + value.replace("'", "''") + "'"


def run(args, *, data=None, timeout=120):
    return subprocess.run(args, input=data, capture_output=True, check=True,
                          timeout=timeout).stdout


RELATIONS = """
SELECT n.nspname, c.relname,
       c.relreplident IN ('f','i') OR (c.relreplident='d' AND EXISTS
         (SELECT FROM pg_index i WHERE i.indrelid=c.oid AND i.indisprimary)) AS has_identity
FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
WHERE c.relkind='r' AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
ORDER BY 1,2
"""


class Session:
    """Одно psql-соединение на базу: в коротком окне Docker не запускается на каждый SELECT."""

    def __init__(self, docker, db, user):
        self.process = subprocess.Popen([*docker, "env", "PGOPTIONS=-c default_transaction_read_only=off",
            "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", db],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self.lines = queue.Queue()
        self.reader = threading.Thread(target=self.read)
        self.reader.start()

    def read(self):
        try:
            for line in self.process.stdout:
                self.lines.put(line)
        finally:
            self.lines.put(None)

    def query(self, sql, timeout):
        mark = uuid.uuid4().hex.encode()
        deadline = time.monotonic() + timeout
        self.process.stdin.write(f"SET statement_timeout={max(1,int(timeout*1000))};\n{sql}\n;\n".encode()
                                 + b"\\echo " + mark + b"\n")
        self.process.stdin.flush()
        result = []
        while True:
            try:
                line = self.lines.get(timeout=max(0, deadline - time.monotonic()))
            except queue.Empty:
                raise TimeoutError("PostgreSQL не завершил запрос репликации в пределах ожидания")
            if line is None:
                raise RuntimeError("PostgreSQL отказал при выполнении шага репликации")
            if line.rstrip(b"\r\n") == mark:
                return b"".join(result).decode().strip()
            result.append(line)

    def close(self):
        try:
            self.process.stdin.close()
        except BrokenPipeError:
            pass
        try:
            self.process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
        self.reader.join()


class Copy:
    def __init__(self, args):
        self.src, self.dst, self.user = args.source, args.target, args.user
        if not re.fullmatch(r'parts_(?:green|blue)_[0-9a-f]{12}(?:_[0-9]+)?', self.dst) or self.src == self.dst:
            raise ValueError("Неверное имя копии")
        self.path = Path(os.environ.get("ENV_FILE", ".env")).resolve().parent / (".logical-" + self.dst + ".json")
        self.timeout = args.timeout
        compose = shlex.split(os.environ.get("COMPOSE", "docker compose -f docker-compose.prod.yml"))
        cid = run([*compose, "ps", "-q", "postgres"]).decode().strip()
        if not re.fullmatch(r'[0-9a-f]{12,64}', cid):
            raise ValueError("Не определён единственный контейнер PostgreSQL ячейки")
        self.docker = ["docker", "exec", "-i", cid]
        self.deadline = None
        self.sessions = {}

    def remaining(self):
        if self.deadline is None:
            return 600
        left = self.deadline - time.monotonic()
        if left <= 0:
            raise TimeoutError("Копия не догнала источник за отведённое время")
        return left

    def sql(self, db, sql):
        # Только служебное соединение выкладки пишет барьер и применяет DDL
        # внутри заморозки. Настройка базы для обеих сборок остаётся прежней.
        if db not in self.sessions:
            self.sessions[db] = Session(self.docker, db, self.user)
        return self.sessions[db].query(sql, self.remaining())

    def close(self):
        for session in self.sessions.values():
            session.close()

    def rows(self, db, query):
        return json.loads(self.sql(db, f"SELECT coalesce(json_agg(row_to_json(q)), '[]') FROM ({query}) q"))

    def relations(self, db):
        return {ident(r["nspname"]) + "." + ident(r["relname"]): r["has_identity"]
                for r in self.rows(db, RELATIONS)}

    def identities(self, namespaces):
        names = ", ".join(literal(ns) for ns in sorted(namespaces))
        # DROP/CREATE или перезапись через ALTER ... USING могут оставить
        # прежний текст DDL, хотя публикация уже не описывает прежние строки.
        return self.sql(self.src, f"""
            SELECT md5(coalesce(string_agg(format('%s/%s', c.oid, pg_relation_filenode(c.oid)), ',' ORDER BY c.oid), ''))
            FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE c.relkind='r' AND n.nspname IN ({names})""")

    def verify_publication(self):
        expected = {name for name, keyed in self.relations(self.src).items() if keyed}
        published = self.rows(self.src, f"SELECT schemaname,tablename FROM pg_publication_tables WHERE pubname='{self.name}'")
        subscribed = self.rows(self.dst, f"""
            SELECT n.nspname AS schemaname,c.relname AS tablename FROM pg_subscription_rel r
            JOIN pg_subscription s ON s.oid=r.srsubid JOIN pg_class c ON c.oid=r.srrelid
            JOIN pg_namespace n ON n.oid=c.relnamespace WHERE s.subname='{self.name}' AND srsubstate='r'""")
        for group in (published, subscribed):
            if {ident(r['schemaname']) + '.' + ident(r['tablename']) for r in group} != expected:
                raise ValueError("Состав готовой подписки не совпадает с таблицами источника")

    def dump(self, *args):
        return [*self.docker, "pg_dump", "--no-publications", "--no-subscriptions",
                "-U", self.user, "-d", self.src, *args]

    def schema(self, *args):
        return run(self.dump("--schema-only", *args), timeout=self.remaining())

    @staticmethod
    def digest(script):
        # pg_dump генерирует случайный ключ для команд restrict/unrestrict.
        body = re.sub(rb'^\\(?:un)?restrict .*$', b'', script, flags=re.M)
        return hashlib.sha256(body).hexdigest()

    def transfer(self, args, before=""):
        # Обе стороны потока внутри контейнера. pg_dump не удерживает
        # память Python объёмом склада, таймаут действует на весь конвейер.
        script = """
            set -eo pipefail
            { printf '%s\\n' 'BEGIN; SET LOCAL session_replication_role=replica;' "$3"
              pg_dump --no-publications --no-subscriptions -U "$1" -d "$2" "${@:5}" || exit 1
              printf '%s\\n' 'COMMIT;'
            } | psql -Xq -v ON_ERROR_STOP=1 -U "$1" -d "$4" >/dev/null
        """
        run([*self.docker, "env", "PGOPTIONS=-c default_transaction_read_only=off",
             "timeout", str(max(1, int(self.remaining()))), "bash", "-c", script,
             "transfer", self.user, self.src, before, self.dst, *args], timeout=self.remaining())

    def load(self):
        self.state = json.loads(self.path.read_text())
        if self.state["source"] != self.src or self.state["target"] != self.dst:
            raise ValueError("Метка репликации принадлежит другой паре баз")
        self.name = self.state["name"]
        if not re.fullmatch(r'pf_[0-9a-f]{32}', self.name):
            raise ValueError("Повреждено имя подписки")

    def save(self):
        temporary = self.path.with_suffix(".tmp")
        temporary.write_text(json.dumps(self.state))
        temporary.replace(self.path)

    def supported(self, publication=""):
        bad = self.sql(self.src, f"""
            SELECT EXISTS (SELECT FROM pg_largeobject_metadata)
                OR EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database())
                OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON c.relnamespace=n.oid
                    WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
                      AND (c.relkind IN ('f','m','p') OR c.relpersistence='u' OR c.relispartition))
                OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                                                                       WHERE datname=current_database()))
                OR EXISTS (SELECT FROM pg_publication WHERE pubname <> {literal(publication)})
                OR EXISTS (SELECT FROM pg_replication_slots WHERE database=current_database() AND slot_name <> {literal(publication)})""")
        if bad != 'f':
            raise ValueError("В базе есть объекты вне договора репликации. Выберите выкладку со снимком")

    def namespaces(self, db):
        return {r['nspname'] for r in self.rows(db, """
          SELECT nspname FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname <> 'information_schema'""")}

    def unkeyed(self, tables, existing=True):
        names = [name for name, keyed in tables.items() if not keyed]
        if names:
            self.transfer(["--data-only", *(v for name in names for v in ("--table", name))],
                          " ".join("DELETE FROM ONLY " + n + ";" for n in names) if existing else "")
        print(f"Таблиц без REPLICA IDENTITY для UPDATE/DELETE: {len(names)}. Строки перенесены целиком.", flush=True)

    def wait_ready(self):
        while self.sql(self.dst, f"""
          SELECT count(*)>0 AND bool_and(srsubstate='r') FROM pg_subscription_rel r
          JOIN pg_subscription s ON r.srsubid=s.oid WHERE s.subname='{self.name}'""") != 't':
            time.sleep(0.25)

    def precheck(self):
        version = int(self.sql(self.src, "SHOW server_version_num"))
        if not 160000 <= version < 170000:
            raise ValueError("Логическая выкладка проверена на PostgreSQL 16. Выберите снимок")
        if self.sql(self.src, "SHOW wal_level") != "logical":
            raise ValueError("Нужен wal_level=logical. Доступна выкладка со снимком")
        self.supported()
        same_locale = self.sql("postgres", f"""
            SELECT (a.encoding,a.datlocprovider,a.datcollate,a.datctype,a.daticulocale,a.dattablespace)
              IS NOT DISTINCT FROM (b.encoding,b.datlocprovider,b.datcollate,b.datctype,b.daticulocale,b.dattablespace)
            FROM pg_database a, pg_database b WHERE a.datname={literal(self.src)} AND b.datname='template0'""")
        if same_locale != 't':
            raise ValueError("Шаблон PostgreSQL имеет другую локаль, кодировку или табличное пространство. Выберите снимок")

    def database_settings(self, db):
        # Эти свойства хранятся в общем каталоге кластера. pg_dump без
        # --create их не включает. Собственная заморозка выкладки временная.
        return self.sql("postgres", f"""
            SELECT md5(jsonb_build_array(
                d.datdba, d.datconnlimit, d.datallowconn, d.datistemplate, d.dattablespace,
                d.encoding, d.datlocprovider, d.datcollate, d.datctype, d.daticulocale,
                d.daticurules, d.datcollversion, shobj_description(d.oid,'pg_database'),
                (SELECT jsonb_agg(jsonb_build_array(l.provider,l.label) ORDER BY l.provider)
                 FROM pg_shseclabel l WHERE l.classoid='pg_database'::regclass AND l.objoid=d.oid),
                (SELECT jsonb_agg(to_jsonb(a) ORDER BY a.grantor,a.grantee,a.privilege_type)
                 FROM aclexplode(coalesce(d.datacl,acldefault('d',d.datdba))) a),
                (SELECT jsonb_agg(jsonb_build_array(s.setrole, val) ORDER BY s.setrole,val)
                 FROM pg_db_role_setting s CROSS JOIN LATERAL unnest(s.setconfig) val
                 WHERE s.setdatabase=d.oid AND (s.setrole<>0 OR
                     split_part(val,'=',1)<>'default_transaction_read_only'))
            )::text) FROM pg_database d WHERE d.datname={literal(db)}""")

    def create_db(self):
        owner = self.sql("postgres", "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname=" + literal(self.src))
        self.sql("postgres", f"CREATE DATABASE {ident(self.dst)} TEMPLATE template0 OWNER {ident(owner)}")

    def rehearsal(self):
        self.precheck()
        self.create_db()
        # Отдельная согласованная копия только для дымовой продажи. Её
        # удаляют до создания реплики, одновременно хранится одна копия.
        self.transfer([])

    def prepare(self):
        self.precheck()
        script = self.schema()
        self.name = "pf_" + uuid.uuid4().hex
        self.state = dict(source=self.src, target=self.dst, name=self.name, ddl=self.digest(script))
        self.state["database_settings"] = self.database_settings(self.src)
        with self.path.open("x") as f:
            json.dump(self.state, f)
        self.create_db()
        self.sql(self.dst, script.decode())
        namespaces = self.namespaces(self.dst)
        self.state["base_tables"] = self.identities(namespaces)
        self.save()
        tables = self.relations(self.dst)
        keyed = [name for name, yes in tables.items() if yes]
        if '"public"."shedlock"' not in keyed:
            raise ValueError("Нет таблицы для барьера транзакций")
        self.unkeyed(tables, existing=False)
        self.sql(self.src, f"CREATE PUBLICATION {self.name} FOR TABLE " + ", ".join(keyed))
        # CREATE SUBSCRIPTION с автоматическим слотом внутри того же кластера
        # ждёт собственную транзакцию. Создаём слот отдельным соединением.
        self.sql(self.src, f"SELECT pg_create_logical_replication_slot('{self.name}', 'pgoutput')")
        conn = "dbname=" + self.conn_value(self.src) + " user=" + self.conn_value(self.user) + " host=/var/run/postgresql"
        self.sql(self.dst, f"CREATE SUBSCRIPTION {self.name} CONNECTION {literal(conn)} PUBLICATION {self.name} WITH (create_slot=false)")
        self.deadline = time.monotonic() + self.timeout
        self.wait_ready()
        self.barrier()
        self.sql("postgres", f"ALTER DATABASE {ident(self.dst)} SET default_transaction_read_only=on")
        print("Копия догнала источник. Подготовка сборки идёт при открытой записи в источнике.", flush=True)

    @staticmethod
    def conn_value(value):
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

    def barrier(self):
        marker = uuid.uuid4().hex
        self.sql(self.src, f"""INSERT INTO public.shedlock VALUES ('{self.name}',now(),now(),'{marker}')
            ON CONFLICT(name) DO UPDATE SET locked_by=EXCLUDED.locked_by""")
        until = time.monotonic()
        distance = self.sql(self.src, f"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),confirmed_flush_lsn) FROM pg_replication_slots WHERE slot_name='{self.name}'")
        print(f"Отставание слота: {distance} байт WAL, предел ожидания {self.timeout} с", flush=True)
        while self.sql(self.dst, f"SELECT locked_by FROM public.shedlock WHERE name='{self.name}'") != marker:
            if self.deadline - time.monotonic() < 0.2:
                raise TimeoutError(f"Барьер не применён за {self.timeout} с, переключение отменено")
            time.sleep(0.1)
        print(f"Барьер транзакции применён за {time.monotonic()-until:.2f} с", flush=True)

    def history(self):
        # --check нового образа разрешает раннюю выдачу прав, только если
        # changeset действительно не применился и не поменялся ни у кого.
        hashes = self.sql(self.dst, """
          SELECT format('SELECT %L, md5(coalesce(string_agg(to_jsonb(h)::text, chr(10) ORDER BY to_jsonb(h)::text), %L)) FROM %I.%I h',
                        schemaname,'',schemaname,tablename)
          FROM pg_tables WHERE tablename='databasechangelog' ORDER BY schemaname
          \\gexec""")
        if not hashes:
            raise ValueError("Не найдена история Liquibase")
        print(hashlib.sha256(hashes.encode()).hexdigest())

    def sequence_state(self, db):
        return self.sql(db, """
            SELECT format('SELECT format(''SELECT pg_catalog.setval(%%L, %%s, %%L);'', %L, last_value, is_called) FROM %I.%I',
                format('%I.%I', schemaname, sequencename), schemaname, sequencename)
            FROM pg_sequences WHERE schemaname !~ '^pg_' ORDER BY schemaname, sequencename
            \\gexec""")
    def sequences(self):
        sql = self.sequence_state(self.src)
        self.sql(self.dst, sql)
        print(f"Подняты последовательности: {len(sql.splitlines())}", flush=True)

    def verify_sequences(self):
        if self.sequence_state(self.src) == self.sequence_state(self.dst):
            return
        # Наглядное доказательство последствий на уже забракованной копии:
        # следующий настоящий nextval выдаёт порядковый номер существующей детали.
        duplicate = self.sql(self.dst, """
            SELECT format('SELECT number FROM %I.part WHERE number=(SELECT nextval(%L))',
                          schemaname, format('%I.%I', schemaname, sequencename))
            FROM pg_sequences WHERE sequencename='part_number_seq'
            \\gexec""")
        if duplicate:
            raise ValueError("Повтор номера позиции " + duplicate.splitlines()[0])
        raise ValueError("Состояния последовательностей источника и копии различаются")

    def late_schemas(self):
        for db in (self.src, self.dst):
            if self.database_settings(db) != self.state.get("database_settings"):
                raise ValueError("Настройки или права базы изменились либо не перенесены в копию")
        late = self.namespaces(self.src) - self.namespaces(self.dst)
        if any(not re.fullmatch(r't_\d{6,}', ns) for ns in late):
            raise ValueError("В источнике появилась неизвестная схема")
        extra = set(late)
        for group, digest, tables in self.state.get("late_ddl", []):
            args = [arg for ns in group for arg in ("--schema", ns)]
            if self.digest(self.schema(*args)) != digest or self.identities(group) != tables:
                raise ValueError("DDL позднего арендатора поменялся во время выкладки")
            extra.update(group)
        exclude = [arg for ns in sorted(extra) for arg in ("--exclude-schema", ns)]
        if (self.digest(self.schema(*exclude)) != self.state["ddl"]
                or self.identities(self.namespaces(self.src) - extra) != self.state["base_tables"]):
            raise ValueError("DDL источника изменился во время подготовки; переключение отменено")
        return late

    def refresh(self):
        self.load()
        self.deadline = time.monotonic() + self.timeout
        late = self.late_schemas()
        if not late:
            return
        before = self.relations(self.dst)
        args = [arg for ns in sorted(late) for arg in ("--schema", ns)]
        ddl = self.schema(*args)
        tables = self.identities(late)
        self.sql(self.dst, ddl.decode())
        added = {name: keyed for name, keyed in self.relations(self.dst).items() if name not in before}
        # История Liquibase обычно без ключа. Она нужна --check ещё до
        # переключения. После заморозки эти таблицы копируются заново.
        self.unkeyed(added, existing=False)
        new = [name for name, keyed in added.items() if keyed]
        self.sql(self.src, f"ALTER PUBLICATION {self.name} ADD TABLE " + ", ".join(new))
        self.sql(self.dst, f"ALTER SUBSCRIPTION {self.name} REFRESH PUBLICATION WITH (copy_data=true)")
        self.wait_ready()
        # Отдельные отпечатки не позволяют DDL в прежней схеме проскочить
        # между сравнением и сохранением новой контрольной суммы.
        self.state.setdefault("late_ddl", []).append([sorted(late), self.digest(ddl), tables])
        self.save()
        print(f"Во время подготовки включено схем в публикацию: {len(late)}", flush=True)

    def finish(self):
        self.load()
        self.deadline = time.monotonic() + self.timeout
        frozen = self.sql("postgres", f"""
          SELECT count(*) FROM pg_db_role_setting s JOIN pg_database d ON d.oid=s.setdatabase
          WHERE d.datname IN ({literal(self.src)}, {literal(self.dst)}) AND s.setrole=0
            AND 'default_transaction_read_only=on'=ANY(s.setconfig)""")
        if frozen != "2":
            raise ValueError("Для переключения обе базы должны быть заморожены")
        self.supported(self.name)
        self.barrier()
        late = self.late_schemas()
        self.unkeyed(self.relations(self.dst))
        if late:
            old = self.relations(self.dst)
            self.transfer([arg for ns in sorted(late) for arg in ("--schema", ns)])
            new = [name for name, yes in self.relations(self.dst).items() if yes and name not in old]
            self.sql(self.src, f"ALTER PUBLICATION {self.name} ADD TABLE " + ", ".join(new))
            self.sql(self.dst, f"ALTER SUBSCRIPTION {self.name} REFRESH PUBLICATION WITH (copy_data=false)")
            self.wait_ready()
            self.barrier()
        print(f"Новых схем арендаторов перенесено: {len(late)}", flush=True)
        self.verify_publication()
        self.sequences()
        self.verify_sequences()
        # Штатный DROP подписки удаляет её слот. Для незаконченной подготовки
        # --abort отдельно убирает слот, который уже создан до самой подписки.
        self.sql(self.dst, f"DROP SUBSCRIPTION {self.name}")
        self.sql(self.dst, f"DELETE FROM public.shedlock WHERE name='{self.name}'")
        self.sql(self.src, f"DROP PUBLICATION {self.name}; DELETE FROM public.shedlock WHERE name='{self.name}'")
        self.path.unlink()

    def cancel(self):
        if not self.path.exists():
            return
        self.load()
        if self.sql("postgres", "SELECT 1 FROM pg_database WHERE datname=" + literal(self.dst)):
            if self.sql(self.dst, f"SELECT 1 FROM pg_subscription WHERE subname='{self.name}' AND subdbid=(SELECT oid FROM pg_database WHERE datname=current_database())"):
                self.sql(self.dst, f"ALTER SUBSCRIPTION {self.name} DISABLE")
                self.sql(self.dst, f"ALTER SUBSCRIPTION {self.name} SET (slot_name=NONE)")
                self.sql(self.dst, f"DROP SUBSCRIPTION {self.name}")
            if self.sql(self.dst, "SELECT to_regclass('public.shedlock')"):
                self.sql(self.dst, f"DELETE FROM public.shedlock WHERE name='{self.name}'")
        self.sql(self.src, f"SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name='{self.name}' AND database=current_database()")
        self.sql(self.src, f"DROP PUBLICATION IF EXISTS {self.name}; DELETE FROM public.shedlock WHERE name='{self.name}'")
        self.path.unlink()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("rehearsal", "prepare", "refresh", "finish", "cancel", "history"))
    parser.add_argument("source")
    parser.add_argument("target")
    parser.add_argument("user")
    parser.add_argument("--timeout", type=int, default=120)
    args = parser.parse_args()
    if args.timeout < 1:
        parser.error("Предел ожидания должен быть положительным числом секунд")
    copy = Copy(args)
    try:
        getattr(copy, args.action)()
    finally:
        copy.close()


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        # Детали psql/pg_dump могут содержать значения строк арендатора.
        sys.exit(f"PostgreSQL не подтвердил шаг репликации, код {error.returncode}")
    except (ValueError, RuntimeError, OSError, subprocess.TimeoutExpired) as error:
        sys.exit(str(error))
