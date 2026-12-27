#!/usr/bin/env python3
"""Повторяемая ЛОКАЛЬНАЯ репетиция 0084; существующую ячейку не принимает.

ops/rehearse-restore.py --image IMAGE:полный_SHA --output report.json
ops/rehearse-restore.py --selftest

Объём по умолчанию: 35841 позиция, 440 машин, 12001 сделка, 197124 строки
снимков, 143364 записи аудита, 49148 движений; зеркало — 15000 объектов
по 130000 байт. Исторические 398 МБ схемы / 14 МБ дампа — ориентир,
а не обещание: программа печатает измеренные байты и ВСЕ прогоны.
Фото — синтетические двоичные объекты; 197124 ссылки используют этот образец
из 15000 ключей. Это проба объёма восстановления, не проверка обработки JPEG.
База и фото возвращаются последовательно, как в 0084; PITR не измеряется.
"""

import argparse
import csv
import importlib.util
import json
import math
import os
import platform
from pathlib import Path
import random
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import urllib.error
import urllib.parse
import uuid

ROOT = Path(__file__).resolve().parent.parent
# Общая оснастка уже изолирует настоящую ячейку и проверяет SHA образа.
# Импорт по пути нужен из-за дефисов в имени; её CLI не запускается.
spec = importlib.util.spec_from_file_location("restore_cell_support", ROOT / "tools/deploy-loss-check.py")
support = importlib.util.module_from_spec(spec)
spec.loader.exec_module(support)
Error = support.ProbeError
TABLES = ("part", "donor", "deal", "deal_item", "payment", "part_photo", "audit_log",
          "stock_movement", "tenant_member")
VIEWS = ("v_stock_discrepancy", "v_reservation_discrepancy", "v_account_discrepancy")
STOCK_PATH = "/api/parts/stock?q=" + urllib.parse.quote("Фара")


class RehearsalApi(support.Api):
    def request(self, method, path, body=None):
        if path != "/api/provisioning/tenants":
            return super().request(method, path, body)
        # Провижининг накатывает всю схему; восемь секунд обычного HTTP
        # недостаточны на занятой машине. Измеряемые обращения соседа
        # сохраняют обычный короткий таймаут и не получают скрытых повторов.
        token = next((c.value for c in self.jar if c.name == "XSRF-TOKEN"), "")
        request = urllib.request.Request(self.base + path, method=method,
            headers={"Content-Type": "application/json", "X-XSRF-TOKEN": token},
            data=None if body is None else json.dumps(body).encode())
        try:
            with self.opener.open(request, timeout=300) as response:
                return response.status, json.load(response)
        except urllib.error.HTTPError as error:
            return error.code, None


# Модуль оснастки загружен отдельно только для этого процесса; его start()
# получает тот же протокол API с увеличенным таймаутом лишь провижининга.
support.Api = RehearsalApi


def require_local_docker():
    # Проверяем локальную настройку клиента до первого обращения к серверу:
    # репетиция не должна оказаться на удалённом Docker из текущего context.
    configured = os.environ.get("DOCKER_HOST", "")
    if configured and not configured.startswith(("unix://", "npipe://")):
        raise Error("Репетиции нужен локальный Docker через unix/npipe, удалённый DOCKER_HOST запрещён")
    endpoint = support.command(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"])
    if not endpoint.startswith(("unix://", "npipe://")):
        raise Error("Репетиции нужен локальный Docker: текущий context указывает на удалённый сервер")


def validate_config(config, project):
    if config.get("name") != project:
        raise Error("Compose не подтвердил собственное имя проекта")
    for name, service in config["services"].items():
        if service.get("container_name"):
            raise Error("Фиксированное имя контейнера: " + name)
        for port in service.get("ports", []):
            if name in ("postgres", "minio") or port.get("host_ip") != "127.0.0.1":
                raise Error("Общий порт у сервиса " + name)
    for volume in config.get("volumes", {}).values():
        if volume.get("external") or not volume.get("name", "").startswith(project + "_"):
            raise Error("Чужой или общий том Compose")


def require_neighbor(before, after):
    counts = {key: after.get(key, 0) - before.get(key, 0)
              for key in ("read_ok", "write_ok", "failed")}
    if counts["failed"] or counts["read_ok"] < 1 or counts["write_ok"] < 1:
        raise Error("Сосед не подтвердил работу во время возврата: " + json.dumps(counts))
    return counts


def require_snapshot(expected, actual):
    if actual != expected:
        raise Error("Содержимое после возврата отличается от снимка: " + json.dumps(actual))


def require_audit_shape(seeded, incomplete):
    if seeded < 1 or incomplete:
        raise Error(f"Объём аудита занижен: полных снимков не подтверждено; строк {seeded}, неполных {incomplete}")


def latency_summary(samples):
    def distribution(rows):
        values = sorted(row["seconds"] for row in rows)
        if not values:
            return {"count": 0}
        return {"count": len(values), "min": values[0], "max": values[-1],
                **{"p" + str(p): values[max(0, math.ceil(len(values) * p / 100) - 1)]
                   for p in (50, 90, 95, 99)},
                "histogram_le_seconds": {str(bound): sum(value <= bound for value in values)
                                         for bound in (0.01, 0.05, 0.1, 0.25, 0.5, 1, 2, 4, 8)}}
    def methods(rows):
        return {method: distribution([row for row in rows if row["method"] == method])
                for method in ("GET", "POST")}
    return {"overall": methods(samples),
            "by_start_phase": {phase: methods([row for row in samples if row["phase_start"] == phase])
                               for phase in sorted({row["phase_start"] for row in samples})},
            "crossed_phase_requests": sum(row["phase_start"] != row["phase_end"] for row in samples),
            "percentile_method": "nearest rank; seconds; all completed attempts, including failures"}


class Rehearsal(support.Cell):
    def __init__(self, args, root):
        super().__init__(args.image, args.image.rsplit(":", 1)[1], root)
        self.args = args
        self.project = "parts0093" + uuid.uuid4().hex[:12]
        self.source_db = "restore0093_" + uuid.uuid4().hex[:12]
        self.company = "restore0093" + uuid.uuid4().hex[:8]
        self.neighbor_counts = {"read_ok": 0, "write_ok": 0, "failed": 0}
        self.neighbor_failures = []
        self.neighbor_max_seconds = 0.0
        self.neighbor_phase = "setup"
        self.neighbor_samples = []
        self.neighbor_lock = threading.Lock()
        self.report = {"image": args.image, "project": self.project, "runs": [],
                       "machine": platform.platform(), "python_version": platform.python_version(),
                       "historical_0084": {"parts": 35841, "donors": 440, "deals": 12001,
                                           "schema_mb": 398, "dump_mb": 14},
                       "photo_sample": "синтетические объекты; ссылки повторяют ключи образца",
                       "cleanup_verified": False}

    def prepare(self):
        super().prepare()
        # Внешний COMPOSE_PROJECT_NAME иначе сильнее имени в compose и мог бы
        # направить restore в соседнюю ячейку, несмотря на отдельный каталог.
        self.env["COMPOSE_PROJECT_NAME"] = self.project
        with (self.root / ".env").open("a") as stream:
            stream.write("COMPOSE_PROJECT_NAME=" + self.project + "\n")
        config = json.loads(self.dc("config", "--format", "json"))
        validate_config(config, self.project)
        self.report["published_ports"] = {name: service["ports"] for name, service in config["services"].items()
                                          if service.get("ports")}
        self.report["database"] = self.source_db

    def pg(self, *args):
        return self.dc("exec", "-T", "postgres", *args)

    def mc(self, *args, mount=None):
        options = ["run", "--rm", "--no-deps", "-T"]
        if mount is not None:
            options += ["-v", str(mount.resolve()) + ":/sample"]
        return self.dc(*options, "mc", *args)

    def sql_here(self, sql):
        return self.sql(self.source_db, sql)

    def snapshot(self):
        s = self.schema
        queries = [f"'{name}', (SELECT count(*) FROM {s}.{name})" for name in TABLES]
        queries += [f"'qty', (SELECT COALESCE(sum(qty),0) FROM {s}.part_stock)"]
        return json.loads(self.sql_here("SELECT jsonb_build_object(" + ",".join(queries) + ");"))

    def discrepancies(self):
        for view in VIEWS:
            if self.sql_here(f"SELECT count(*) FROM {self.schema}.{view};") != "0":
                raise Error("Сверка не пуста: " + view)

    def import_stock(self):
        a = self.args
        paths = {}
        for name, headers, rows in (
            ("donors", ["Номер донора", "Марка", "Модель", "Год выпуска", "Поставка", "Статус"],
             ([str(i), "Toyota", "Camry", "2006", "Репетиция", "Разбор"] for i in range(1, a.donors + 1))),
            ("catalog", ["Номер товара", "Запчасть", "Номер донора", "Марка", "Модель", "Цена",
                         "Репетиция (свободно)", "Репетиция (резерв)", "Репетиция (ожидается)", "Выгружать"],
             ([str(i), "Фара", str((i - 1) % a.donors + 1), "Toyota", "Camry", "1000", "2", "0", "0", "да"]
              for i in range(1, a.parts + 1)))):
            path = self.root / (name + ".csv")
            with path.open("w", encoding="cp1251", newline="") as stream:
                writer = csv.writer(stream, delimiter=";", quoting=csv.QUOTE_ALL)
                writer.writerow(headers)
                writer.writerows(rows)
            paths[name] = path
        boundary = "restore0093" + uuid.uuid4().hex
        body = bytearray()
        for field, path in paths.items():
            body.extend((f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"; '
                         f'filename="{field}.csv"\r\nContent-Type: text/csv\r\n\r\n').encode())
            body.extend(path.read_bytes())
            body.extend(b"\r\n")
        body.extend(f"--{boundary}--\r\n".encode())
        token = next(c.value for c in self.api.jar if c.name == "XSRF-TOKEN")
        request = urllib.request.Request(self.api.base + "/api/import/bazon", data=bytes(body),
            headers={"Content-Type": "multipart/form-data; boundary=" + boundary, "X-XSRF-TOKEN": token})
        with self.api.opener.open(request, timeout=1800) as response:
            result = json.load(response)
        if result.get("problemCount", len(result.get("problems", []))):
            raise Error("Штатный импорт сообщил проблемы: " + json.dumps(result, ensure_ascii=False))

    def seed(self):
        began = time.monotonic()
        self.import_stock()
        self.report["import_seconds"] = time.monotonic() - began
        a, s = self.args, self.schema
        # Только синтетическая собственная схема. Склад создаётся штатным
        # импортом, SQL дополняет историю так же, как при замере 0084.
        sql = (ROOT / "ops/rehearse-restore-seed.sql").read_text()
        for key, value in {"schema": s, "parts": a.parts, "deals": a.deals,
                           "objects": a.objects, "photos": a.photo_rows,
                           "audits": a.audits, "movements": a.movements,
                           "object_bytes": a.object_bytes}.items():
            sql = sql.replace("${" + key + "}", str(value))
        self.sql_here(sql)
        self.audit_shape()
        self.discrepancies()
        self.expected = self.snapshot()
        for name, count in {"part": a.parts, "donor": a.donors, "deal": a.deals,
                            "part_photo": a.photo_rows, "audit_log": a.audits,
                            "stock_movement": a.movements}.items():
            if self.expected[name] != count:
                raise Error(f"Не набран объём {name}: {self.expected[name]} вместо {count}")
        self.report["volume"] = self.expected
        self.report["schema_bytes"] = int(self.sql_here(f"SELECT sum(pg_total_relation_size(oid)) "
            f"FROM pg_class WHERE relnamespace='{s}'::regnamespace AND relkind IN ('r','m');"))
        self.report["postgres_version"] = self.sql_here("SHOW server_version;")
        self.report["tenant_changesets"] = int(self.sql_here(f"SELECT count(*) FROM {s}.databasechangelog;"))
        self.report["objects"] = a.objects
        self.report["object_bytes"] = a.object_bytes
        self.report["photo_bytes"] = a.objects * a.object_bytes
        support.log("Объём: " + json.dumps({**self.expected, "schema_bytes": self.report["schema_bytes"],
                     "objects": a.objects, "photo_bytes": a.objects * a.object_bytes}, ensure_ascii=False))
        source = self.root / "source"
        source.mkdir()
        rng = random.Random(93)
        payload = bytes(rng.getrandbits(8) for _ in range(a.object_bytes))
        for i in range(1, a.objects + 1):
            (source / f"{i:08d}.bin").write_bytes(payload)
        self.target = f"cell/parts-photos/{s}/parts/"
        self.mc("mirror", "--overwrite", "--quiet", "/sample/", self.target, mount=source)
        self.verify_photos()
        backup = self.root / "photos"
        backup.mkdir()
        began = time.monotonic()
        self.mc("mirror", "--quiet", self.target, "/sample/", mount=backup)
        self.report["photo_backup_seconds"] = time.monotonic() - began
        if len(list(backup.iterdir())) != a.objects:
            raise Error("Зеркало бэкапа неполно")
        shutil.rmtree(source)
        began = time.monotonic()
        self.pg("pg_dump", "-U", "cellowner", "-d", self.source_db,
                "-Fc", "-n", s, "-f", "/tmp/rehearsal.dump")
        self.report["dump_seconds"] = time.monotonic() - began
        self.report["dump_bytes"] = int(self.pg("wc", "-c", "/tmp/rehearsal.dump").split()[0])
        support.log(f"Схема {self.report['schema_bytes']} байт; дамп {self.report['dump_bytes']} байт; "
                    f"снимки {self.report['photo_bytes']} байт")

    def audit_shape(self):
        s = self.schema
        # Набор колонок берётся из самой карточки, поэтому новая колонка
        # не выпадает из проверки при росте схемы через год.
        answer = self.sql_here(f"""WITH keys AS (
            SELECT array_agg(attname::text) AS names FROM pg_attribute
            WHERE attrelid='{s}.part'::regclass AND attnum>0 AND NOT attisdropped)
            SELECT count(*), count(*) FILTER (WHERE old_value IS NULL
                OR NOT (old_value ?& keys.names) OR NOT (new_value ?& keys.names))
            FROM {s}.audit_log CROSS JOIN keys WHERE new_value ? 'rehearsal';""")
        seeded, incomplete = map(int, answer.split("|"))
        require_audit_shape(seeded, incomplete)
        self.report["audit_seeded_snapshots"] = seeded

    def verify_photos(self):
        rows = [json.loads(row) for row in self.mc("ls", "--recursive", "--json", self.target).splitlines()]
        actual = {row.get("key"): row.get("size") for row in rows if row.get("type") == "file"}
        expected = {f"{i:08d}.bin": self.args.object_bytes for i in range(1, self.args.objects + 1)}
        if actual != expected or any(row.get("status") == "error" for row in rows):
            raise Error(f"Снимки в хранилище не совпали с образцом: {len(actual)}/{len(expected)}")

    def start_neighbor(self):
        company = self.company + "n"
        self.api.require("POST", "/api/provisioning/tenants", {
            "token": self.password, "companyCode": company, "companyName": "Сосед репетиции0093",
            "ownerLogin": "owner", "ownerPassword": self.password, "ownerName": "Сосед0093"})
        self.neighbor = support.Api(self.api.base)
        auth = self.neighbor.login(company, self.password)
        self.neighbor_schema = auth["companySchema"]
        warehouse = self.neighbor.require("GET", "/api/organization/warehouses")[0]["id"]
        receipt = self.neighbor.require("POST", "/api/intake/receipts", {
            "warehouseId": warehouse, "requestId": "restore0093-" + uuid.uuid4().hex,
            "items": [{"rawName": "Фара соседа0093", "quantity": 1,
                       "price": 1000, "costPrice": 100, "condition": "USED"}]})
        self.neighbor_part = receipt["parts"][0]
        def writer():
            counter = 0
            while not self.stop.is_set():
                counter += 1
                for method, path, body, key, codes in (
                    ("GET", STOCK_PATH, None, "read_ok", (200,)),
                    ("POST", "/api/customers", {"name": f"Репетиция0093 {counter}", "customerType": "PERSON"},
                     "write_ok", (200, 201))):
                    self.observe_neighbor(method, path, body, key, codes)
                self.stop.wait(0.05)
        self.worker = threading.Thread(target=writer, name=self.project + "-neighbor")
        self.worker.start()
        support.wait_for(lambda: self.neighbor_counts["write_ok"] >= 2, seconds=30,
                         description="чтение и запись соседнего клиента")

    def observe_neighbor(self, method, path, body, key, codes):
        began, status, reason = time.monotonic(), 0, ""
        phase_start = self.neighbor_phase
        try:
            status, answer = self.neighbor.request(method, path, body)
            valid = status in codes and isinstance(answer, dict)
            if status not in codes:
                reason = "HTTP" + str(status)
            elif not valid:
                reason = "invalid_reply"
            elif key == "read_ok":
                # В соседней схеме ID может совпадать с ID возвращаемой
                # позиции. Публичный код отличает настоящую позицию соседа.
                valid = any(row.get("partId") == self.neighbor_part["id"]
                            and row.get("publicCode") == self.neighbor_part["publicCode"]
                            for row in answer.get("rows", []))
                if not valid:
                    reason = "neighbor_part_missing"
        except Exception as error:
            valid, reason = False, type(error).__name__
        elapsed = time.monotonic() - began
        failure = {"method": method, "http_status": status, "reason": reason, "seconds": elapsed,
                   "phase_start": phase_start, "phase_end": self.neighbor_phase}
        with self.neighbor_lock:
            self.neighbor_counts[key if valid else "failed"] += 1
            self.neighbor_samples.append({**failure, "ok": valid})
            self.neighbor_max_seconds = max(self.neighbor_max_seconds, elapsed)
            if not valid and len(self.neighbor_failures) < 10:
                self.neighbor_failures.append(failure)
        if not valid:
            support.log("Отказ соседа: " + json.dumps(failure, ensure_ascii=False))

    def counts(self):
        with self.neighbor_lock:
            return dict(self.neighbor_counts)

    def trial(self, number):
        row = {"number": number}
        self.report["runs"].append(row)
        before = self.counts()
        began = time.monotonic()
        self.neighbor_phase = f"{number}/drop"
        self.sql_here(support.command(["bash", str(ROOT / "ops/restore-catalog-locks.sh"), self.schema]))
        row["drop_seconds"] = time.monotonic() - began
        # Те же pre-data/COPY/post-data, что у pg_restore --no-owner в
        # restore-tenant.sh, разделены ради измерения индексов, как в 0084.
        for section in ("pre-data", "data", "post-data"):
            self.neighbor_phase = f"{number}/database-{section}"
            step = time.monotonic()
            self.pg("pg_restore", "-U", "cellowner", "-d", self.source_db, "--no-owner",
                    "--exit-on-error", "--section=" + section, "/tmp/rehearsal.dump")
            row[section + "_seconds"] = time.monotonic() - step
        row["database_seconds"] = time.monotonic() - began
        step = time.monotonic()
        self.neighbor_phase = f"{number}/photo-remove"
        self.mc("rm", "--recursive", "--force", self.target)
        if self.mc("ls", "--recursive", "--json", self.target):
            raise Error("Перед возвратом снимки не удалены")
        row["photo_remove_seconds"] = time.monotonic() - step
        step = time.monotonic()
        self.neighbor_phase = f"{number}/photos"
        self.mc("mirror", "--overwrite", "--quiet", "/sample/", self.target, mount=self.root / "photos")
        row["photos_seconds"] = time.monotonic() - step
        row["restore_seconds"] = time.monotonic() - began
        step = time.monotonic()
        self.neighbor_phase = f"{number}/verify"
        require_snapshot(self.expected, self.snapshot())
        self.discrepancies()
        self.verify_photos()
        self.api.require("GET", STOCK_PATH)
        row["verify_seconds"] = time.monotonic() - step
        row["total_seconds"] = time.monotonic() - began
        row["neighbor"] = require_neighbor(before, self.counts())
        row["verified"] = True
        self.neighbor_phase = "between-runs"
        support.log("Прогон: " + json.dumps(row, ensure_ascii=False))

    def cleanup(self):
        self.stop.set()
        if self.worker is not None:
            self.worker.join(timeout=20)
            if self.worker.is_alive():
                raise Error("Писатель соседа не остановился")
        if self.started:
            self.dc("down", "-v", "--remove-orphans", "--timeout", "10")
            for kind, plural in (("ps", "containers"), ("volume", "volumes"), ("network", "networks")):
                args = ["docker", kind]
                args += ["-aq"] if kind == "ps" else ["ls", "-q"]
                if support.command([*args, "--filter", "label=com.docker.compose.project=" + self.project]):
                    raise Error("После уборки остались свои " + plural)
        self.report["neighbor_total"] = self.counts()
        self.report["neighbor_failures"] = list(self.neighbor_failures)
        self.report["neighbor_max_request_seconds"] = self.neighbor_max_seconds
        self.report["neighbor_latency"] = latency_summary(self.neighbor_samples)
        self.report["neighbor_request_samples"] = list(self.neighbor_samples)
        self.report["cleanup_verified"] = True

    def run(self):
        try:
            self.report["phase"] = "start"
            self.start()
            self.report["docker_version"] = support.command(["docker", "version", "--format", "{{.Server.Version}}"])
            self.report["image_id"] = support.command(["docker", "image", "inspect", "--format", "{{.Id}}", self.image])
            self.report["phase"] = "seed"
            self.seed()
            self.report["phase"] = "neighbor"
            self.start_neighbor()
            for number in range(1, self.args.runs + 1):
                self.report["phase"] = "restore-" + str(number)
                try:
                    self.trial(number)
                except BaseException as error:
                    row = self.report["runs"][-1]
                    row["verified"] = False
                    row["error"] = str(error)
                    support.log("Прогон НЕ подтверждён: " + json.dumps(row, ensure_ascii=False))
                    raise
            # Останавливаем писателя до окончательной сверки, иначе он может
            # подтвердить следующего покупателя между SELECT и чтением счёта.
            self.stop.set()
            self.worker.join(timeout=20)
            persisted = int(self.sql_here(f"SELECT count(*) FROM {self.neighbor_schema}.customer "
                                         "WHERE name LIKE 'Репетиция0093 %';"))
            if persisted != self.counts()["write_ok"] or self.counts()["failed"]:
                raise Error("Подтверждённая запись соседа не сохранилась")
            self.report["verified"] = True
            self.report["phase"] = "verified"
        except BaseException as error:
            self.report["verified"] = False
            self.report["error"] = str(error)
            raise
        finally:
            try:
                self.cleanup()
            except BaseException as error:
                self.report["verified"] = False
                self.report["cleanup_error"] = str(error)
                raise
            finally:
                Path(self.args.output).write_text(json.dumps(self.report, ensure_ascii=False, indent=2) + "\n")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--selftest", action="store_true", help="самопроверка без Docker")
    parser.add_argument("--image", help="заранее собранный локальный IMAGE:полный_SHA")
    parser.add_argument("--output", default="restore-rehearsal.json", help="JSON всех прогонов, включая неудачный")
    for name, default in (("parts", 35841), ("donors", 440), ("deals", 12001), ("photo-rows", 197124),
                          ("audits", 143364), ("movements", 49148), ("objects", 15000),
                          ("object-bytes", 130000), ("runs", 3)):
        parser.add_argument("--" + name, type=int, default=default)
    args = parser.parse_args(argv)
    if args.selftest:
        return subprocess.call([sys.executable, str(ROOT / "ops/rehearse-restore-selftest.py"),
                                str(Path(__file__).resolve())])
    if not args.image or not re.fullmatch(r"[^\s]+:[0-9a-f]{40}", args.image):
        parser.error("нужен локальный --image IMAGE:полный_SHA")
    if any(getattr(args, name) < 1 for name in ("parts", "donors", "deals", "photo_rows", "audits",
                                               "movements", "objects", "object_bytes")) or args.runs < 2:
        parser.error("объёмы положительные; минимум два прогона, включая первый")
    if args.parts < max(args.donors, args.deals) or args.photo_rows < args.objects:
        parser.error("позиций не меньше машин и сделок, ссылок не меньше объектов")
    extra = args.movements - args.parts - args.deals
    if extra < 0 or extra % 2:
        parser.error("движения: позиции + сделки + чётное число компенсирующих движений")
    output = Path(args.output).resolve()
    if not output.parent.is_dir() or output.is_dir():
        parser.error("каталог отчёта должен существовать, путь отчёта должен быть файлом")
    args.output = str(output)
    require_local_docker()
    support.command(["docker", "image", "inspect", args.image])
    if shutil.disk_usage(tempfile.gettempdir()).free < args.objects * args.object_bytes * 4 + 2**30:
        raise Error("Недостаточно места для трёх копий снимков и базы")
    def interrupted(signum, frame):
        raise KeyboardInterrupt("Прогон прерван сигналом " + str(signum))
    signal.signal(signal.SIGTERM, interrupted)
    with tempfile.TemporaryDirectory(prefix="parts0093-") as temporary:
        probe = Rehearsal(args, Path(temporary) / "cell")
        support.log("Собственная ячейка: " + probe.project)
        probe.run()
    support.log("Все прогоны сохранены; собственные контейнеры, тома и базы сняты")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (Error, OSError, ValueError, subprocess.SubprocessError, KeyboardInterrupt) as error:
        print("Репетиция НЕ подтверждена: " + str(error), file=sys.stderr)
        sys.exit(1)
