#!/usr/bin/env python3
"""Повторяемая проверка подтверждённых операций при локальной выкладке.

    tools/deploy-loss-check.py --image IMAGE:FULL_SHA
    tools/deploy-loss-check.py --selftest --image IMAGE:FULL_SHA
    tools/deploy-loss-check.py --logical-selftest [--apply-migrations] --image IMAGE:FULL_SHA
    tools/deploy-loss-check.py --return-proof --image IMAGE:FULL_SHA
    tools/deploy-loss-check.py --unit-test

Создаёт собственную ячейку, вызывает настоящий ops/deploy.sh, пишет через
Caddy и сверяет подтверждённое по client_request_id приёмки. --selftest
дополнительно снимает заморозку только в игнорируемой копии выкладки и
требует настоящую потерю. Исторические 52/52/52 и35 — сравнение, не норматив.
Существующий .env, чужие проекты Docker и crontab хоста не используются.
Образ должен содержать полный build.sha; его совпадение проверяет ячейка.
"""

import argparse
import base64
from collections import Counter
import http.client
import http.cookiejar
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from unittest.mock import patch


ROOT = Path(__file__).resolve().parent.parent
TRANSIENT = {401, 403, 429, 500, 502, 503, 504}


class ProbeError(RuntimeError):
    pass


class DataLoss(ProbeError):
    def __init__(self, result):
        self.result = result
        super().__init__(f"Не найдены подтверждённые операции: {len(result['lost'])}; "
                         f"номеров со сменившейся деталью: {len(result['numbers_changed'])}")


def command(args, *, cwd=ROOT, env=None, data=None, timeout=600):
    result = subprocess.run(args, cwd=cwd, env=env, input=data, text=True,
                            capture_output=True, timeout=timeout)
    if result.returncode:
        # Значения .env и SQL с паролями не попадают в сообщение ошибки.
        raise ProbeError(f"{args[0]} завершился кодом {result.returncode}: "
                         + result.stderr[-1500:])
    return result.stdout.strip()


def log(message):
    print(time.strftime("%H:%M:%S"), message, flush=True)


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_for(test, *, seconds=180, description="готовность"):
    until = time.monotonic() + seconds
    last = "нет ответа"
    while time.monotonic() < until:
        try:
            value = test()
            if value:
                return value
        except (ProbeError, urllib.error.URLError, OSError, ValueError) as error:
            last = str(error)
        time.sleep(0.5)
    raise ProbeError(f"Не получена {description} за {seconds}с: {last}")


class Api:
    def __init__(self, base):
        self.base = base
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def request(self, method, path, body=None):
        headers = {"Content-Type": "application/json"}
        token = next((c.value for c in self.jar if c.name == "XSRF-TOKEN"), "")
        if token:
            headers["X-XSRF-TOKEN"] = token
        req = urllib.request.Request(self.base + path, method=method, headers=headers,
                                     data=None if body is None else json.dumps(body).encode())
        try:
            with self.opener.open(req, timeout=120 if path == "/api/provisioning/tenants" else 8) as response:
                text = response.read()
                return response.status, json.loads(text) if text else None
        except urllib.error.HTTPError as error:
            return error.code, None
        except (http.client.IncompleteRead, urllib.error.URLError, OSError):
            # Оборванный ответ через Caddy оставляет результат неизвестным.
            # Только приёмка повторится с тем же идентификатором запроса.
            return 0, None

    def require(self, method, path, body=None, codes=(200, 201, 204)):
        status, answer = self.request(method, path, body)
        if status not in codes:
            raise ProbeError(f"{method} {path}: HTTP{status}")
        return answer

    def login(self, company, password):
        self.require("GET", "/api/auth/csrf")
        return self.require("POST", "/api/auth/login",
                            {"company": company, "login": "owner", "password": password})


def compare(records, rows):
    """Номер строки БД не является идентичностью операции в другой базе."""
    by_key = {row["key"]: row for row in rows}
    by_number = {row["number"]: row["key"] for row in rows}
    confirmed = Counter(record["kind"] for record in records)
    found = Counter()
    lost = []
    changed = set()
    for record in records:
        row = by_key.get(record["key"])
        kind = record["kind"]
        present = row is not None and (kind == "receipt" or row.get(kind, False))
        if present:
            found[kind] += 1
        else:
            lost.append({"kind": kind, "key": record["key"]})
        number = record.get("number")
        if number is not None and number in by_number and by_number[number] != record["key"]:
            changed.add(number)
    return {"confirmed": dict(confirmed), "found": dict(found),
            "confirmed_total": sum(confirmed.values()), "found_total": sum(found.values()),
            "lost": lost, "numbers_changed": sorted(changed)}


def short_freeze(snapshot_seconds, logical_seconds):
    # Граница репетиции из задачи 0119 — «не полминуты». Длительность в
    # рабочей ячейке с другими данными и миграциями измеряют отдельно.
    return 0 < logical_seconds < min(30, snapshot_seconds)


def unit_test():
    assert short_freeze(43, 6) and short_freeze(35, 10)
    assert not any(short_freeze(a, b) for a, b in ((67, 39), (43, 30), (8, 8), (43, 0)))
    api = Api("http://127.0.0.1")
    with patch.object(api.opener, "open", side_effect=http.client.IncompleteRead(b'{"id":')):
        assert api.request("GET", "/probe") == (0, None)
    records = [{"kind": "receipt", "key": "first", "number": 1, "id": 7},
               {"kind": "deal", "key": "first", "number": 1, "id": 9},
               {"kind": "payment", "key": "first", "number": 1, "id": 10}]
    # Те же ID и номер выданы другой операции после копирования базы.
    wrong = [{"key": "other", "number": 1, "id": 7, "deal": True, "payment": True}]
    result = compare(records, wrong)
    assert result["found_total"] == 0 and result["numbers_changed"] == [1], result
    try:
        require_complete(result)
    except DataLoss:
        pass
    else:
        raise AssertionError("Потеря подтверждённой операции обязана красить проверку")
    own = [{"key": "first", "number": 1, "id": 100, "deal": True, "payment": True}]
    assert compare(records, own)["found_total"] == 3
    own[0]["payment"] = False
    assert compare(records, own)["found_total"] == 2
    with patch.object(socket, "socket", side_effect=AssertionError("Чистая проверка не должна открывать порт")), \
            tempfile.TemporaryDirectory(prefix="parts0120-unit-") as temporary:
        cell = Cell("local:" + "a" * 40, "a" * 40, Path(temporary) / "cell")
        cell.env["APP_DB_GREEN"] = "foreign"
        cell.settings()
        keys = re.findall(r"^([A-Z0-9_]+)=", (cell.root / ".env").read_text(), re.M)
        assert keys.count("APP_DB_GREEN") == 1, "Дубль ключа отменяет запись новой базы"
        assert "APP_DB_GREEN" not in cell.env, "Чужое окружение отменило бы локальную ячейку"
    log("Сверка отличает ключ приёмки от повторившихся ID и проверяет каждый вид операции")


def require_complete(result):
    if result["lost"] or result["numbers_changed"]:
        raise DataLoss(result)


class Cell:
    def __init__(self, image, sha, artifacts, broken=False):
        self.root = artifacts
        self.sha = sha
        self.image = image
        self.broken = broken
        self.logical_pair = False
        self.migrations = "не-трогать"
        self.target = "GREEN"
        self.project = "parts0120" + uuid.uuid4().hex[:12]
        self.source_db = "loss0120_" + uuid.uuid4().hex[:12]
        self.company = "loss0120" + uuid.uuid4().hex[:8]
        self.prefix = "deploy-loss-" + uuid.uuid4().hex + "-"
        self.password = uuid.uuid4().hex
        self.owner_password = uuid.uuid4().hex
        self.runtime_password = uuid.uuid4().hex
        self.s3_password = uuid.uuid4().hex
        # Конструктор нужен чистой самопроверке окружения без Docker/сети.
        # Настоящий порт выделяется только при подъёме отдельной ячейки.
        self.port = 0
        self.service_ports = {"am": 0, "push": 0}
        self.records = []
        self.failures = Counter()
        self.stop = threading.Event()
        self.writer_error = None
        self.worker = None
        self.started = False
        self.frozen_replies = 0
        self.env = dict(os.environ)
        self.root.mkdir(parents=True, mode=0o700)

    def dc(self, *args, data=None):
        return command(["docker", "compose", "-p", self.project, "-f",
                        str(self.root / "docker-compose.prod.yml"), "--env-file",
                        str(self.root / ".env"), *args], cwd=self.root, env=self.env, data=data)

    def sql(self, db, sql):
        return self.dc("exec", "-T", "postgres", "psql", "-U", "cellowner", "-d", db,
                       "-v", "ON_ERROR_STOP=1", "-tAq", data=sql)

    def inspect(self, service):
        cid = self.dc("ps", "-q", service)
        return json.loads(command(["docker", "inspect", cid]))[0]

    def settings(self):
        values = {
            "APP_IMAGE": self.image.rsplit(":", 1)[0], "APP_IMAGE_TAG": self.sha,
            "APP_IMAGE_TAG_BLUE": self.sha, "APP_IMAGE_TAG_GREEN": self.sha,
            "APP_DB_BLUE": self.source_db, "APP_DB_GREEN": self.source_db,
            "DB_USER": "cellowner", "DB_PASSWORD": self.owner_password,
            "APP_RUNTIME_ROLE": "partsflow_app", "APP_RUNTIME_PASSWORD": self.runtime_password,
            "APP_DDL_URL": "enabled", "APP_DDL_USERNAME": "cellowner",
            "APP_DDL_PASSWORD": self.owner_password, "APP_PROVISIONING_TOKEN": self.password,
            "APP_CRYPTO_KEY": base64.b64encode(os.urandom(32)).decode(),
            "APP_CELL": self.project, "APP_CELL_NUMBER": "12", "COMPOSE_PROFILES": "blue",
            "APP_DOMAIN": "http://localhost:8080", "S3_DOMAIN": "http://localhost:9002",
            "ACME_EMAIL": "local@example.invalid", "PROVISIONING_ALLOW": "0.0.0.0/0",
            "PUBLIC_ORIGIN": f"http://localhost:{self.port}",
            "S3_PUBLIC_ENDPOINT": "http://localhost:9002", "S3_ACCESS_KEY": "local-user",
            "S3_SECRET_KEY": self.s3_password, "S3_ENDPOINT": "http://minio:9000",
            "S3_BUCKET": "parts-photos", "S3_BACKUP_BUCKET": "parts-photos-backup",
            "S3_BACKUP_ENDPOINT": "http://minio:9000", "S3_BACKUP_ACCESS_KEY": "local-user",
            "S3_BACKUP_SECRET_KEY": self.s3_password, "APP_MAIL_PROVIDER": "log",
            "APP_MAIL_API_KEY": "", "APP_MAIL_WEBHOOK_SECRET": "",
            "ALERT_TELEGRAM_TOKEN_FILE": str(self.root / "token"),
            "ALERT_TELEGRAM_CHAT_ID": "1", "ALERTMANAGER_PORT": str(self.service_ports["am"]),
            "PUSHGATEWAY_PORT": str(self.service_ports["push"]), "WAL_ARCHIVE_DIR": str(self.root / "wal"),
            "WAL_ARCHIVE_GID": str(os.getgid()),
        }
        text = re.sub(r"^([A-Z0-9_]+)=$", r"\1=local-placeholder",
                      (ROOT / ".env.example").read_text(), flags=re.M)
        # set_env у выкладки меняет первую запись ключа. Дубли из шаблона
        # сделали бы новую базу только напечатанной, а последняя запись
        # по-прежнему отправляла бы сборку в замороженный источник.
        for key in values:
            text = re.sub(r"^#?" + re.escape(key) + r"=.*\n?", "", text, flags=re.M)
        text += "\n" + "\n".join(f"{key}={value}" for key, value in values.items()) + "\n"
        # Настройки пользовательской ячейки из оболочки не должны иметь
        # приоритет над собственной локальной конфигурацией прогона.
        for key in re.findall(r"^([A-Z0-9_]+)=", text, flags=re.M):
            self.env.pop(key, None)
        path = self.root / ".env"
        path.write_text(text)
        path.chmod(0o600)

    def prepare(self):
        self.port = free_port()
        self.service_ports = {"am": free_port(), "push": free_port()}
        shutil.copytree(ROOT / "ops", self.root / "ops", ignore=shutil.ignore_patterns("secrets"))
        shutil.copy(ROOT / "docker-compose.prod.yml", self.root / "docker-compose.prod.yml")
        (self.root / "token").write_text("local-unused-token")
        (self.root / "token").chmod(0o600)
        (self.root / "wal").mkdir()
        self.settings()
        config = json.loads(command(["docker", "compose", "-p", self.project,
            "-f", str(ROOT / "docker-compose.prod.yml"), "--env-file", str(self.root / ".env"),
            "--profile", "blue", "--profile", "green", "--profile", "backup", "config", "--format", "json"],
            env=self.env))
        for service in config["services"].values():
            for volume in service.get("volumes", []):
                source = volume.get("source", "")
                if volume.get("type") == "bind" and source.startswith(str(ROOT / "ops") + "/"):
                    volume["source"] = str(self.root / "ops" / Path(source).relative_to(ROOT / "ops"))
        # Прогон владеет своим S3 и никогда не обращается к провайдеру из примера .env.
        image = command(["docker", "compose", "-f", str(ROOT / "ops/images.yml"),
                         "config", "--images", "minio"], env=self.env)
        config["services"]["minio"] = {
            "image": image, "command": ["server", "/data"], "mem_limit": "512m",
            "environment": {"MINIO_ROOT_USER": "local-user", "MINIO_ROOT_PASSWORD": self.s3_password},
            "networks": {"default": None},
        }
        # У прежнего mc только один псевдоним. Оба ведут в эту тестовую ячейку.
        mc_env = config["services"]["mc"]["environment"]
        if "MC_HOST_cell" in mc_env:
            mc_env["MC_HOST_archive"] = mc_env["MC_HOST_cell"]
        if self.logical_pair:
            caddyfile = self.root / "ops/Caddyfile"
            with caddyfile.open("a") as sink:
                sink.write('\n:8119 {\n log\n respond /email/send.json `{"job_id":"local-0119"}` 200\n}\n')
        for color in ("blue", "green"):
            app = config["services"]["app-" + color]
            # В отличие от остальных настроек эти значения меняет сама выкладка.
            app["image"] = "${APP_IMAGE}:${APP_IMAGE_TAG_" + color.upper() + ":-$APP_IMAGE_TAG}"
            app["environment"]["DB_URL"] = "jdbc:postgresql://postgres:5432/${APP_DB_" + color.upper() + "}"
            app["environment"]["APP_DDL_URL"] = app["environment"]["DB_URL"]
            if self.logical_pair:
                app["environment"].update({"APP_MAIL_PROVIDER": "unisender", "APP_MAIL_API_KEY": "local-probe",
                    "APP_MAIL_FROM": "probe@example.invalid", "APP_MAIL_BASE_URL": "http://caddy:8119"})
            app["pull_policy"] = "never"  # артефакт уже проверен локальным docker image inspect
            app["healthcheck"]["interval"] = "2s"
            app["healthcheck"]["start_period"] = "0s"
            app["healthcheck"]["retries"] = 90
        if self.logical_pair:
            config["services"]["postgres"]["command"].extend(["-c", "wal_level=logical"])
        config["services"]["postgres"]["environment"]["POSTGRES_DB"] = self.source_db
        check = config["services"]["postgres"].get("healthcheck", {}).get("test", [])
        config["services"]["postgres"]["healthcheck"]["test"] = [
            value.replace("-d parts", "-d " + self.source_db) for value in check]
        config["services"]["caddy"]["ports"] = [{"target": 8080, "published": str(self.port),
            "host_ip": "127.0.0.1", "protocol": "tcp"}]
        if "alerts6" in config.get("networks", {}):
            config["networks"]["alerts6"]["ipam"]["config"][0]["subnet"] = \
                "fd12:120:" + uuid.uuid4().hex[:4] + "::/64"
        (self.root / "docker-compose.prod.yml").write_text(json.dumps(config, ensure_ascii=False, indent=2))
        self.env.update({
            "ENV_FILE": str(self.root / ".env"), "COMPOSE_FILE": "docker-compose.prod.yml",
            "COMPOSE": f"docker compose -p {self.project} -f {self.root}/docker-compose.prod.yml --env-file {self.root}/.env",
            "DC": f"docker compose -p {self.project}",
            "DEPLOY_COPY_METHOD": "snapshot", "DEPLOY_STAND": "ift", "DEPLOY_HTTP_URL": "http://localhost:8080/",
            "DEPLOY_FEED_URLS": "нет", "SMOKE_URL": "http://localhost:8080",
            "DEPLOY_CURL": "caddy", "SMOKE_COMPANY": self.company,
            "SMOKE_LOGIN": "owner", "SMOKE_PASSWORD": self.password,
            # Расписание машины не часть изолированной ячейки Docker.
            "APPLY_CONFIG_CRON_SH": str(self.root / "no-host-cron"),
        })

    def start(self):
        self.prepare()
        self.started = True
        self.dc("up", "-d", "postgres", "minio")
        wait_for(lambda: self.inspect("postgres")["State"].get("Health", {}).get("Status") == "healthy")
        self.sql(self.source_db, f"CREATE ROLE partsflow_app LOGIN PASSWORD '{self.runtime_password}';")
        self.dc("run", "--rm", "--no-deps", "-T", "-e", "DB_USER=cellowner",
                "-e", "DB_PASSWORD=" + self.owner_password, "app-blue", "--schema-sync")
        self.sql(self.source_db, "GRANT USAGE ON SCHEMA catalog TO partsflow_app; "
            "GRANT SELECT ON ALL TABLES IN SCHEMA catalog TO partsflow_app; "
            "ALTER DEFAULT PRIVILEGES IN SCHEMA catalog GRANT SELECT ON TABLES TO partsflow_app; "
            "GRANT USAGE ON SCHEMA public TO partsflow_app; "
            "GRANT SELECT ON public.tenant_registry TO partsflow_app; "
            "GRANT SELECT, INSERT, UPDATE, DELETE ON public.shedlock TO partsflow_app;")
        self.dc("up", "-d", "app-blue", "caddy")
        self.api = Api(f"http://localhost:{self.port}")
        wait_for(lambda: self.api.request("GET", "/api/auth/csrf")[0] == 204)
        wait_for(lambda: self.inspect("app-blue")["State"].get("Health", {}).get("Status") == "healthy",
                 description="готовность настоящего приложения")
        ready = self.dc("exec", "-T", "app-blue", "wget", "-qO-", "http://localhost:8080/actuator/readiness")
        if self.sha not in ready:
            raise ProbeError("Запущенное приложение не подтвердило полный SHA проверяемого образа")
        self.dc("run", "--rm", "-T", "mc", "mb", "--ignore-existing", "archive/parts-photos-backup")
        tenant = self.api.require("POST", "/api/provisioning/tenants", {
            "token": self.password, "companyCode": self.company, "companyName": "Проба потерь0120",
            "ownerLogin": "owner", "ownerPassword": self.password, "ownerName": "Проверка0120"})
        self.schema = tenant.get("schemaName", tenant.get("schema", tenant.get("companySchema")))
        auth = self.api.login(self.company, self.password)
        self.schema = auth.get("companySchema", self.schema)
        if not re.fullmatch(r"t_[0-9]+", self.schema or ""):
            raise ProbeError("Ответ входа не подтвердил собственную схему арендатора")
        self.warehouse = self.api.require("GET", "/api/organization/warehouses")[0]["id"]
        log(f"Своя ячейка {self.project} поднята, компания создана через Caddy")

    def remember(self, kind, key, number=None):
        record = {"kind": kind, "key": key, "number": number, "time": time.time()}
        self.records.append(record)
        with (self.root / "confirmed.jsonl").open("a") as stream:
            stream.write(json.dumps(record) + "\n")
            stream.flush()

    def writer(self):
        try:
            counter = 0
            while not self.stop.is_set():
                counter += 1
                key = self.prefix + str(counter)
                payload = {"warehouseId": self.warehouse, "requestId": key,
                    "items": [{"rawName": "Проверка выкладки " + key, "quantity": 1,
                               "price": 1000, "costPrice": 100, "condition": "USED"}]}
                receipt = None
                while not self.stop.is_set():
                    status, receipt = self.api.request("POST", "/api/intake/receipts", payload)
                    if status in (200, 201):
                        break
                    self.failures[str(status)] += 1
                    if status == 503:
                        self.frozen_replies += 1
                    if status not in TRANSIENT and status != 0:
                        raise ProbeError(f"Приёмка отказала HTTP{status}")
                    self.stop.wait(0.15)
                if self.stop.is_set():
                    break
                part = receipt["parts"][0]
                self.remember("receipt", key)
                # Читаем номер из исходной базы: при снятой заморозке трафик
                # может уйти на копию раньше следующего HTTP-чтения позиции.
                def find_number():
                    number = self.sql(self.source_db, f"SELECT p.number FROM {self.schema}.stock_document r "
                        f"JOIN {self.schema}.stock_document_line l ON l.document_id=r.id "
                        f"JOIN {self.schema}.part p ON p.id=l.part_id WHERE r.client_request_id='{key}';")
                    if number:
                        return int(number)
                    status, stock = self.api.request("GET", "/api/parts/stock?q=" + part["publicCode"])
                    if status == 200:
                        return next((row["number"] for row in stock.get("rows", [])
                                     if row["partId"] == part["id"]), None)
                number = wait_for(find_number, seconds=30, description="номер подтверждённой позиции")
                self.records[-1]["number"] = number
                status, deal = self.api.request("POST", "/api/deals", {
                    "items": [{"partId": part["id"], "quantity": 1, "warehouseId": self.warehouse}]})
                if status not in (200, 201):
                    self.failures[str(status)] += 1
                    continue
                self.remember("deal", key, number)
                status, _ = self.api.request("POST", f"/api/deals/{deal['id']}/payments",
                                             {"amount": deal["totalAmount"]})
                if status in (200, 201, 204):
                    self.remember("payment", key, number)
                else:
                    self.failures[str(status)] += 1
                self.stop.wait(0.1)
        except Exception as error:
            self.writer_error = error
            self.stop.set()

    def destination(self):
        text = (self.root / ".env").read_text()
        return re.findall(r"^APP_DB_" + self.target + r"=(.+)$", text, re.M)[-1]

    def rows(self):
        s = self.schema
        sql = f"""SELECT COALESCE(jsonb_agg(jsonb_build_object(
          'key', r.client_request_id, 'number', p.number,
          'deal', EXISTS(SELECT 1 FROM {s}.deal_item i WHERE i.part_id=p.id),
          'payment', EXISTS(SELECT 1 FROM {s}.deal_item i JOIN {s}.payment m
                           ON m.deal_id=i.deal_id WHERE i.part_id=p.id AND m.amount=1000)
        )), '[]'::jsonb) FROM {s}.stock_document r
        JOIN {s}.stock_document_line l ON l.document_id=r.id
        JOIN {s}.part p ON p.id=l.part_id
        WHERE r.client_request_id IS NOT NULL;"""
        return json.loads(self.sql(self.destination(), sql))

    def exercise(self, mode):
        writer = threading.Thread(target=self.writer, name=self.project + "-writer")
        self.worker = writer
        writer.start()
        wait_for(lambda: sum(r["kind"] == "payment" for r in self.records) >= 3 or self.writer_error,
                 description="три подтверждённые продажи до выкладки")
        if self.writer_error:
            raise self.writer_error
        script = self.root / "ops/deploy.sh"
        if self.broken:
            scratch = ROOT / ".scratch"
            scratch.mkdir(exist_ok=True)
            script = scratch / (self.project + "-deploy-no-freeze.sh")
            source = (self.root / "ops/deploy.sh").read_text()
            marker = "\nfreeze_db() {  # база\n"
            if source.count(marker) != 1:
                raise ProbeError("Не найдено единственное место возврата заморозки")
            source = source.replace(marker, "\nfreeze_db() { return 0; }\nold_" + marker.lstrip("\n"), 1)
            source = source.replace('cd "$(dirname "$0")/.."', 'cd "$DEPLOY_LOSS_CELL"', 1)
            script.write_text(source)
            self.env["DEPLOY_LOSS_CELL"] = str(self.root)
        late = None
        if mode == "without-sequences":
            helper = self.root / "ops/logical-replication.py"
            scratch = ROOT / ".scratch"
            scratch.mkdir(exist_ok=True)
            mutant = scratch / (self.project + "-without-sequences.py")
            source = helper.read_text()
            marker = "        self.sequences()"
            if source.count(marker) != 1:
                raise ProbeError("Не найден единственный подъём последовательностей")
            mutant.write_text(source.replace(marker, "        pass", 1))
            helper.unlink()
            helper.symlink_to(mutant)
        if mode == "logical":
            self.sql(self.source_db, """
                INSERT INTO public.mail_message (idempotency_key,template,recipient,subject,body_text,body_html,next_attempt_at)
                VALUES ('logical-0119','probe','sink@example.invalid','Проверка','Проверка','Проверка',now()+interval '20 seconds')""")
        began = time.time()
        logfile = self.root / ("deploy.log" if mode == "snapshot" else mode + ".log")
        with logfile.open("w") as stream:
            process = subprocess.Popen(["bash", str(script), "--tag", self.sha,
                "--migrations", self.migrations], cwd=self.root, env=self.env,
                stdout=stream, stderr=subprocess.STDOUT, start_new_session=True)
            try:
                if mode == "logical":
                    wait_for(lambda: list(self.root.glob(".logical-*.json")) or process.poll() is not None,
                             description="начало подготовки логической копии")
                    if process.poll() is None:
                        tenant = self.api.require("POST", "/api/provisioning/tenants", {
                            "token": self.password, "companyCode": self.company + "late", "companyName": "Новая компания",
                            "ownerLogin": "owner", "ownerPassword": self.password, "ownerName": "Владелец"})
                        late = tenant["schemaName"]
                code = process.wait(timeout=420)
            except subprocess.TimeoutExpired:
                raise ProbeError("Собственная выкладка не завершилась за 420 с")
            finally:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                        process.wait()
        ended = time.time()
        if mode == "without-sequences":
            collision = re.search(r"Повтор номера позиции (\d+)", logfile.read_text())
            if not code or not collision:
                raise ProbeError("Отключение подъёма последовательностей не поймало занятый номер: " + str(logfile))
            self.stop.set()
            writer.join(timeout=20)
            active = command(["bash", "ops/switch-build.sh", "--current-db"], cwd=self.root, env=self.env)
            if active != self.source_db or self.sql(active, "SHOW transaction_read_only") != "off":
                raise ProbeError("После отказа трафик или запись не вернулись в источник")
            self.check_cleanup(active)
            log("Возвращённый дефект обнаружен: повтор номера позиции " + collision.group(1))
            return {"duplicate_number": int(collision.group(1))}
        if code:
            raise ProbeError(f"Настоящий ops/deploy.sh отказал кодом{code}; журнал {logfile}")
        log("Выкладка завершилась; писатель проверяет запись после переключения")
        before = len(self.records)
        wait_for(lambda: len(self.records) >= before + 9 or self.writer_error,
                 description="подтверждения после переключения")
        self.stop.set()
        writer.join(timeout=20)
        if writer.is_alive():
            raise ProbeError("Собственный писатель не остановился")
        if self.writer_error:
            raise self.writer_error
        rows = self.rows()
        result = compare(self.records, rows)
        during = compare([r for r in self.records if began <= r["time"] <= ended], rows)
        duration = re.search(r"Запись была заморожена (\d+) с", logfile.read_text())
        if not duration:
            raise ProbeError("Выкладка не сообщила измеренную длительность заморозки")
        if mode == "logical":
            self.check_cleanup(self.source_db)
            discrepancies = self.sql(self.destination(), "SELECT " + " + ".join(
                f"(SELECT count(*) FROM {self.schema}.{view})" for view in
                ("v_stock_discrepancy", "v_reservation_discrepancy", "v_account_discrepancy")))
            if discrepancies != "0" or not all(during["found"].get(op, 0) for op in ("receipt","deal","payment")):
                raise ProbeError("Сверки разошлись или в окне отсутствует подтверждение одного из видов операций")
        if late:
            if not re.fullmatch(r"t_\d+", late) or self.sql(self.destination(),
                    f"SELECT count(*) FROM public.tenant_registry WHERE schema_name='{late}'") != "1":
                raise ProbeError("После переключения нет нового арендатора в реестре")
            Api(self.api.base).login(self.company + "late", self.password)
            sent = self.sql(self.destination(), "SELECT status FROM public.mail_message WHERE idempotency_key='logical-0119'")
            requests = self.dc("logs", "--no-color", "caddy").count('"uri":"/email/send.json"')
            if sent != "SENT" or requests != 1:
                raise ProbeError(f"Контрольное письмо: в базе {sent}, локальный получатель получил {requests} запросов")
            log("Контрольное письмо принято локальным получателем ровно один раз")
        result.update({"freeze_seconds": int(duration.group(1)), "late_tenant": late, "tested_sha": self.sha, "project": self.project, "records": self.records,
            "source_db": self.source_db, "destination_db": self.destination(),
            "freeze_removed": self.broken, "frozen_http_503": self.frozen_replies,
            "http_failures": dict(self.failures), "deployment_started": began,
            "deployment_ended": ended,
            "during_deployment": during})
        if not self.broken and self.frozen_replies == 0:
            raise ProbeError("Писатель не встретил заморозку: контрольное окно не проверено")
        (self.root / ("result.json" if mode == "snapshot" else mode + "-result.json")).write_text(json.dumps(result, ensure_ascii=False, indent=2))
        log("Подтверждено операций: " + str(result["confirmed_total"]))
        log("Найдено после переключения: " + str(result["found_total"]))
        log("Номеров позиций со сменившейся деталью: " + str(len(result["numbers_changed"])))
        log("По видам: " + json.dumps({"подтверждено": result["confirmed"], "найдено": result["found"]}, ensure_ascii=False))
        log("В окне выкладки: подтверждено " + str(during["confirmed_total"])
            + ", найдено " + str(during["found_total"]) + ", подмен номеров "
            + str(len(during["numbers_changed"])))
        return result

    def check_cleanup(self, source):
        remains = self.sql(source, """
            SELECT (SELECT count(*) FROM pg_publication WHERE pubname LIKE 'pf_%') +
                   (SELECT count(*) FROM pg_subscription WHERE subname LIKE 'pf_%') +
                   (SELECT count(*) FROM pg_replication_slots WHERE slot_name LIKE 'pf_%');""")
        if remains != "0" or list(self.root.glob(".logical-*.json")):
            raise ProbeError("После выкладки остались слот, подписка, публикация или метка подготовки")

    def early_refusal(self):
        # Незавершённая запись должна закоммититься в том же соединении
        # после отказа подготовки. Откат не должен оборвать пул источника.
        self.sql(self.source_db, "CREATE UNLOGGED TABLE early_refusal_probe(value int)")
        args = ["docker", "compose", "-p", self.project, "-f", str(self.root / "docker-compose.prod.yml"),
                "--env-file", str(self.root / ".env"), "exec", "-T", "-e", "PGAPPNAME=early_refusal_0119",
                "postgres", "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "cellowner", "-d", self.source_db]
        with subprocess.Popen(args, cwd=self.root, env=self.env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True) as client:
            try:
                client.stdin.write("BEGIN; INSERT INTO early_refusal_probe VALUES(17);\n")
                client.stdin.flush()
                wait_for(lambda: self.sql(self.source_db, """SELECT count(*) FROM pg_stat_activity
                    WHERE application_name='early_refusal_0119' AND state='idle in transaction'""") == "1")
                refused = subprocess.run(["bash", "ops/deploy.sh", "--tag", self.sha], cwd=self.root,
                    env=dict(self.env, DEPLOY_COPY_METHOD="logical"), capture_output=True, text=True, timeout=180)
                if not refused.returncode or "вне договора репликации" not in refused.stdout + refused.stderr:
                    raise ProbeError("Выкладка не отказала до заморозки на неподдерживаемой таблице")
                client.communicate("COMMIT;\n", timeout=15)
                if client.returncode or self.sql(self.source_db, "TABLE early_refusal_probe") != "17":
                    raise ProbeError("Ранний отказ оборвал клиентскую транзакцию")
            finally:
                if client.poll() is None:
                    client.kill()
                self.sql(self.source_db, "DROP TABLE early_refusal_probe")
        log("Открытая транзакция сохранила запись после раннего отказа выкладки")

    def replication_rules(self):
        # Своя пара баз в том же кластере. У рабочего писателя другая база.
        source = "rules_" + uuid.uuid4().hex[:12]
        target = "parts_blue_" + uuid.uuid4().hex[:12]
        helper = ["python3", str(self.root / "ops/logical-replication.py")]

        def invoke(action, *args, failure=None):
            result = subprocess.run([*helper, action, source, target, "cellowner", *args],
                                    cwd=self.root, env=self.env, capture_output=True, text=True, timeout=150)
            if failure:
                if not result.returncode or failure not in result.stderr:
                    raise ProbeError(f"Проверка {action} не обнаружила ожидаемый отказ: {failure}")
            elif result.returncode:
                raise ProbeError(f"{action} отказал: {result.stderr[-300:]}")
            return result.stdout

        self.sql("postgres", f"CREATE DATABASE {source}")
        self.sql(source, """
            CREATE TABLE public.shedlock(name text PRIMARY KEY, lock_until timestamptz, locked_at timestamptz, locked_by text);
            CREATE TABLE no_key(value text);
            INSERT INTO no_key VALUES ('заменить'), ('удалить');
            CREATE TABLE items(id int PRIMARY KEY);""")
        try:
            invoke("prepare")
            self.sql(source, "UPDATE no_key SET value='изменено' WHERE value='заменить'; DELETE FROM no_key WHERE value='удалить'")
            self.sql(source, """CREATE SCHEMA t_000999; CREATE TABLE t_000999.late(id int PRIMARY KEY);
                CREATE TABLE t_000999.history(value text); INSERT INTO t_000999.history VALUES ('готово')""")
            invoke("refresh")
            if self.sql(target, "TABLE t_000999.history") != "готово":
                raise ProbeError("История поздней схемы недоступна до заморозки")
            self.sql(source, "INSERT INTO t_000999.late VALUES(71)")
            self.sql("postgres", f"ALTER DATABASE {source} SET default_transaction_read_only=on")
            state = json.loads((self.root / (".logical-" + target + ".json")).read_text())
            def admin(db, sql):
                return self.dc("exec", "-T", "-e", "PGOPTIONS=-c default_transaction_read_only=off",
                               "postgres", "psql", "-U", "cellowner", "-d", db, "-XAtq", "-v", "ON_ERROR_STOP=1", data=sql)
            name = state["name"]
            admin(target, f"ALTER SUBSCRIPTION {name} DISABLE")
            invoke("finish", "--timeout", "4", failure="Барьер не применён")
            admin(target, f"ALTER SUBSCRIPTION {name} ENABLE")
            invoke("finish")
            if self.sql(target, "TABLE no_key") != "изменено" or self.sql(target, "TABLE t_000999.late") != "71":
                raise ProbeError("UPDATE/DELETE без ключа или запись в поздней схеме потерялась")
            log("Поздняя таблица приняла реплицированную запись, UPDATE/DELETE без ключа перенесены, остановленная подписка достигла предела")
            self.sql("postgres", f"DROP DATABASE {target};")
            self.sql("postgres", f"ALTER DATABASE {source} RESET default_transaction_read_only")
            invoke("prepare")
            self.sql("postgres", f"ALTER DATABASE {source} SET statement_timeout='5s'")
            invoke("refresh", failure="Настройки или права базы")
            self.sql("postgres", f"ALTER DATABASE {source} SET default_transaction_read_only=on")
            invoke("finish", failure="Настройки или права базы")
            self.sql("postgres", f"ALTER DATABASE {source} RESET default_transaction_read_only")
            self.sql("postgres", f"ALTER DATABASE {source} RESET statement_timeout")
            self.sql("postgres", f"ALTER ROLE cellowner IN DATABASE {target} SET work_mem='8MB'")
            invoke("refresh", failure="Настройки или права базы")
            self.sql("postgres", f"ALTER ROLE cellowner IN DATABASE {target} RESET work_mem")
            self.sql("postgres", f"REVOKE TEMP ON DATABASE {source} FROM PUBLIC")
            invoke("refresh", failure="Настройки или права базы")
            self.sql("postgres", f"GRANT TEMP ON DATABASE {source} TO PUBLIC")
            log("Изменения настройки базы, настройки роли и прав доступа остановили переключение")
            self.sql(source, "ALTER TABLE items ADD COLUMN note text")
            if self.sql(target, "SELECT count(*) FROM information_schema.columns WHERE table_name='items' AND column_name='note'") != "0":
                raise ProbeError("Проба не отличила DDL источника от DDL нового образа")
            self.sql("postgres", f"ALTER DATABASE {source} SET default_transaction_read_only=on")
            invoke("finish", failure="DDL источника изменился")
            log("DDL источника не приехал в копию, переключение остановлено до трафика")
        finally:
            invoke("cancel")
            self.sql("postgres", f"DROP DATABASE IF EXISTS {target} WITH (FORCE)")
            self.sql("postgres", f"DROP DATABASE {source} WITH (FORCE)")

    def next_deployment(self):
        self.source_db = self.destination()
        self.target = "BLUE" if self.target == "GREEN" else "GREEN"
        self.prefix = "deploy-loss-" + uuid.uuid4().hex + "-"
        self.records = []
        self.failures.clear()
        self.frozen_replies = 0
        self.stop.clear()

    def run(self):
        try:
            self.start()
            if self.logical_pair:
                self.early_refusal()
            baseline = self.exercise("snapshot")
            if self.logical_pair:
                require_complete(baseline)
                self.replication_rules()
                self.next_deployment()
                self.env["DEPLOY_COPY_METHOD"] = "logical"
                replica = self.exercise("logical")
                require_complete(replica)
                if not short_freeze(baseline["freeze_seconds"], replica["freeze_seconds"]):
                    raise ProbeError(f"Заморозка в репетиции должна быть короче снимка и полминуты. "
                                     f"Снимок {baseline['freeze_seconds']} с, реплика {replica['freeze_seconds']} с")
                self.next_deployment()
                self.exercise("without-sequences")
                log(f"На одной ячейке: снимок {baseline['freeze_seconds']} с, реплика {replica['freeze_seconds']} с")
            return baseline
        finally:
            self.stop.set()
            if self.worker is not None and self.worker.is_alive():
                self.worker.join(timeout=20)
            if self.started:
                try:
                    (self.root / "containers.log").write_text(self.dc("logs", "--no-color"))
                finally:
                    self.dc("down", "-v", "--remove-orphans")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter,
                                     add_help=False)
    parser.add_argument("-h", "--help", action="help", help="показать справку и выйти")
    parser._optionals.title = "Параметры"
    parser.add_argument("--image", help="локальный проверяемый образ IMAGE:полный_SHA")
    parser.add_argument("--apply-migrations", action="store_true", help="выполнять накат штатным образом при каждой выкладке")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--selftest", action="store_true", help="настоящие прогоны с заморозкой и без неё")
    mode.add_argument("--logical-selftest", action="store_true", help="снимок и реплика на одной ячейке, затем возврат дефекта последовательностей")
    mode.add_argument("--return-proof", action="store_true", help="только живой возврат снятой заморозки")
    mode.add_argument("--unit-test", action="store_true", help="направленные проверки сверки без Docker")
    args = parser.parse_args(argv)
    unit_test()
    if args.unit_test:
        return 0
    if not args.image or not re.fullmatch(r"[^\s]+:[0-9a-f]{40}", args.image):
        parser.error("нужен --image IMAGE:полный_SHA; образ заранее собирается обычным путём проекта")
    sha = args.image.rsplit(":", 1)[1]
    try:
        command(["docker", "image", "inspect", args.image])
    except ProbeError:
        log("Забираем проверяемый артефакт до создания ячейки")
        command(["docker", "pull", args.image])
    artifacts = Path(tempfile.mkdtemp(prefix="parts0120-"))
    log("Собственные артефакты: " + str(artifacts))
    if not args.return_proof:
        cell = Cell(args.image, sha, artifacts / "frozen")
        cell.logical_pair = args.logical_selftest
        if args.apply_migrations:
            cell.migrations = "накатить"
        normal = cell.run()
        require_complete(normal)
    if args.selftest or args.return_proof:
        cell = Cell(args.image, sha, artifacts / "without-freeze", broken=True)
        if args.apply_migrations:
            cell.migrations = "накатить"
        broken = cell.run()
        try:
            require_complete(broken)
        except DataLoss:
            log("Сверка со снятой заморозкой красная: настоящая потеря обнаружена")
        else:
            raise ProbeError("Снятая заморозка не показала потерю: доказательство не получено")
        log("Возврат дефекта обнаружен реальной сверкой; исторический опыт:52/52/52 потеряны,35 номеров подменены")
    log("Проверка завершена. Все созданные проекты Docker сняты; артефакты сохранены")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ProbeError, subprocess.SubprocessError, OSError, ValueError, AssertionError) as error:
        print("Проверка НЕ выполнена или найдена потеря: " + str(error), file=sys.stderr)
        sys.exit(1)
