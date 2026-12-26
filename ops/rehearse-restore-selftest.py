#!/usr/bin/env python3
"""Направленные проверки репетиции без Docker.

python3 ops/rehearse-restore-selftest.py [путь-к-копии-в-.scratch]
Полный прогон и уборка на настоящем Docker проверяются отдельными запусками.
"""
import argparse
import copy
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent
TARGET = Path(sys.argv.pop(1)) if len(sys.argv) > 1 else ROOT / "ops/rehearse-restore.py"
spec = importlib.util.spec_from_file_location("rehearsal_under_test", TARGET)
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


class RestoreTest(unittest.TestCase):
    def test_remote_docker_is_rejected_before_server_access(self):
        with patch.dict(m.os.environ, {}, clear=True), \
                patch.object(m.support, "command", return_value="unix:///local/docker.sock") as command:
            m.require_local_docker()
            self.assertEqual(command.call_args.args[0][:3], ["docker", "context", "inspect"])
        with patch.dict(m.os.environ, {"DOCKER_HOST": "tcp://remote:2376"}, clear=True), \
                patch.object(m.support, "command") as command:
            with self.assertRaisesRegex(m.Error, "DOCKER_HOST"):
                m.require_local_docker()
            command.assert_not_called()
        with patch.dict(m.os.environ, {}, clear=True), \
                patch.object(m.support, "command", return_value="ssh://remote"):
            with self.assertRaisesRegex(m.Error, "context"):
                m.require_local_docker()

    def test_isolation(self):
        config = {"name": "parts0093test", "services": {
            "postgres": {}, "minio": {}, "caddy": {"ports": [{"host_ip": "127.0.0.1", "published": "34567"}]}
        }, "volumes": {"db": {"name": "parts0093test_db"}}}
        m.validate_config(config, "parts0093test")
        variants = []
        other = copy.deepcopy(config)
        other["services"]["postgres"]["ports"] = [{"host_ip": "127.0.0.1", "published": "5432"}]
        variants.append(other)
        other = copy.deepcopy(config)
        other["services"]["minio"]["container_name"] = "shared-minio"
        variants.append(other)
        other = copy.deepcopy(config)
        other["volumes"]["db"]["name"] = "foreign_db"
        variants.append(other)
        other = copy.deepcopy(config)
        other["name"] = "foreign"
        variants.append(other)
        for variant in variants:
            with self.assertRaises(m.Error):
                m.validate_config(variant, "parts0093test")

    def test_neighbor(self):
        self.assertEqual(m.require_neighbor({}, {"read_ok": 2, "write_ok": 1})["read_ok"], 2)
        for answer in ({}, {"read_ok": 1}, {"read_ok": 2, "write_ok": 2, "failed": 1}):
            with self.assertRaises(m.Error):
                m.require_neighbor({}, answer)

    def test_snapshot(self):
        m.require_snapshot({"part": 10, "stock_movement": 10}, {"part": 10, "stock_movement": 10})
        with self.assertRaises(m.Error):
            m.require_snapshot({"part": 10, "stock_movement": 10}, {"part": 10, "stock_movement": 0})

    def test_short_audit_is_not_the_same_volume(self):
        m.require_audit_shape(100, 0)
        for seeded, incomplete in ((0, 0), (100, 100), (100, 1)):
            with self.assertRaisesRegex(m.Error, "Объём аудита занижен"):
                m.require_audit_shape(seeded, incomplete)

    def make_probe(self, root):
        args = argparse.Namespace(image="local:" + "a"*40, output=str(root / "result.json"),
                                  runs=3, objects=2, object_bytes=10)
        return m.Rehearsal(args, root / "cell")

    def test_neighbor_failure_keeps_reason_and_rejects_foreign_part(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.neighbor = m.support.Api("http://unused.invalid")
            probe.neighbor_part = {"id": 1, "publicCode": "OWN"}
            with patch.object(probe.neighbor, "request", return_value=(200, {"rows": [{"partId": 1, "publicCode": "OWN"}]})):
                probe.observe_neighbor("GET", m.STOCK_PATH, None, "read_ok", (200,))
            self.assertEqual(probe.counts()["read_ok"], 1)
            with patch.object(m.support, "log"), \
                    patch.object(probe.neighbor, "request", return_value=(200, {"rows": [{"partId": 1, "publicCode": "FOREIGN"}]})):
                probe.observe_neighbor("GET", m.STOCK_PATH, None, "read_ok", (200,))
            with patch.object(m.support, "log"), patch.object(probe.neighbor, "request", return_value=(503, None)):
                probe.observe_neighbor("POST", "/api/customers", {}, "write_ok", (200, 201))
            with patch.object(m.support, "log"), patch.object(probe.neighbor, "request", side_effect=TimeoutError()):
                probe.observe_neighbor("GET", m.STOCK_PATH, None, "read_ok", (200,))
            self.assertEqual(probe.counts()["failed"], 3)
            self.assertEqual([r["reason"] for r in probe.neighbor_failures],
                             ["neighbor_part_missing", "HTTP503", "TimeoutError"])

    def test_latency_keeps_long_request_and_phase_crossing(self):
        samples = [{"method": "GET", "seconds": seconds, "phase_start": "1/drop",
                    "phase_end": "1/drop" if seconds < 1 else "1/database-data"}
                   for seconds in (.01, .02, .03, 2.0)]
        report = m.latency_summary(samples)
        self.assertEqual(report["overall"]["GET"]["p50"], .02)
        self.assertEqual(report["overall"]["GET"]["p95"], 2.0)
        self.assertEqual(report["by_start_phase"]["1/drop"]["GET"]["max"], 2.0)
        self.assertEqual(report["crossed_phase_requests"], 1)
        self.assertEqual(report["overall"]["POST"]["count"], 0)

    def test_seed_reaches_audit_volume_check(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.schema = "t_12000001"
            vars(probe.args).update(parts=30, deals=10, photo_rows=50, audits=120, movements=44)
            def answer(sql):
                return "1|0" if "WITH keys AS" in sql else "0"
            with patch.object(probe, "import_stock"), patch.object(probe, "sql_here", side_effect=answer) as sql, \
                    patch.object(probe, "snapshot", side_effect=m.Error("snapshot-stop")):
                with self.assertRaisesRegex(m.Error, "snapshot-stop"):
                    probe.seed()
            self.assertTrue(any("WITH keys AS" in call.args[0] for call in sql.call_args_list))
            self.assertEqual(probe.report["audit_seeded_snapshots"], 1)

    def test_every_run_and_cleanup_on_failure(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            probe = self.make_probe(root)
            calls = []
            def trial(number):
                probe.report["runs"].append({"number": number, "total_seconds": [138, 52.8, 60.4][number-1]})
                if number == 3:
                    raise m.Error("снимки не вернулись")
            with patch.object(probe, "start"), patch.object(probe, "seed"), \
                    patch.object(probe, "start_neighbor"), patch.object(probe, "trial", side_effect=trial), \
                    patch.object(m.support, "command", return_value="test"), \
                    patch.object(m.support, "log") as log, \
                    patch.object(probe, "cleanup", side_effect=lambda: calls.append("cleanup")):
                with self.assertRaisesRegex(m.Error, "снимки не вернулись"):
                    probe.run()
            report = json.loads((root / "result.json").read_text())
            self.assertEqual([r["total_seconds"] for r in report["runs"]], [138, 52.8, 60.4])
            self.assertFalse(report["verified"])
            self.assertEqual(calls, ["cleanup"])
            self.assertIn('"number": 3', log.call_args.args[0])
            self.assertFalse(report["runs"][-1]["verified"])

    def test_actual_cleanup_commands_are_scoped(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.started = True
            with patch.object(probe, "dc", return_value="") as dc, \
                    patch.object(m.support, "command", return_value="") as command:
                probe.cleanup()
            self.assertIn("--remove-orphans", dc.call_args.args)
            self.assertTrue(probe.report["cleanup_verified"])
            self.assertEqual(len(command.call_args_list), 3)
            for call in command.call_args_list:
                self.assertIn("label=com.docker.compose.project=" + probe.project, call.args[0])

    def test_cleanup_detects_leftover(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.started = True
            with patch.object(probe, "dc", return_value=""), patch.object(m.support, "command", return_value="leftover"):
                with self.assertRaisesRegex(m.Error, "остались"):
                    probe.cleanup()
            self.assertFalse(probe.report["cleanup_verified"])

    def test_external_project_is_overridden(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.env["COMPOSE_PROJECT_NAME"] = "foreign"
            (probe.root / ".env").write_text("")
            config = {"name": probe.project, "services": {}, "volumes": {}}
            with patch.object(m.support.Cell, "prepare"), patch.object(probe, "dc", return_value=json.dumps(config)):
                probe.prepare()
            self.assertEqual(probe.env["COMPOSE_PROJECT_NAME"], probe.project)
            self.assertEqual((probe.root / ".env").read_text(), "COMPOSE_PROJECT_NAME=" + probe.project + "\n")

    def test_provisioning_timeout_does_not_hide_neighbor_failure(self):
        class Reply:
            status = 200
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
            def read(self):
                return b'{}'
        api = m.RehearsalApi("http://unused.invalid")
        with patch.object(api.opener, "open", return_value=Reply()) as opened:
            api.request("POST", "/api/provisioning/tenants", {})
            self.assertEqual(opened.call_args.kwargs["timeout"], 300)
            api.request("GET", "/api/parts/stock")
            self.assertEqual(opened.call_args.kwargs["timeout"], 8)

    def test_photo_destination_is_checked(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.target = "cell/parts-photos/t_1/parts/"
            healthy = '\n'.join(json.dumps({"key": f"{i:08d}.bin", "size": 10, "type": "file"}) for i in (1, 2))
            with patch.object(probe, "mc", return_value=healthy):
                probe.verify_photos()
            for answer in ("", healthy.replace("00000002", "00000003"), healthy.replace('"size": 10', '"size": 0')):
                with patch.object(probe, "mc", return_value=answer):
                    with self.assertRaisesRegex(m.Error, "Снимки"):
                        probe.verify_photos()

    def test_trial_reaches_each_verification(self):
        # Возврат дефекта в точке вызова обязан краснеть, даже когда сама
        # функция проверки по-прежнему исправна и её чистые тесты зелёные.
        for failing in ("snapshot", "discrepancies", "verify_photos"):
            with self.subTest(failing=failing), tempfile.TemporaryDirectory() as temporary:
                probe = self.make_probe(Path(temporary))
                probe.schema = "t_12000001"
                probe.target = "cell/parts-photos/t_12000001/parts/"
                probe.expected = {"part": 10}
                probe.api = m.support.Api("http://unused.invalid")
                with patch.object(probe, "sql_here", return_value=""), patch.object(probe, "pg"), \
                        patch.object(probe, "mc", return_value=""), \
                        patch.object(probe, "snapshot", return_value=probe.expected) as snapshot, \
                        patch.object(probe, "discrepancies") as discrepancies, \
                        patch.object(probe, "verify_photos") as photos, \
                        patch.object(probe.api, "require"), \
                        patch.object(probe, "counts", side_effect=[{}, {"read_ok": 1, "write_ok": 1}]):
                    {"snapshot": snapshot, "discrepancies": discrepancies,
                     "verify_photos": photos}[failing].side_effect = m.Error("дефект " + failing)
                    with self.assertRaisesRegex(m.Error, "дефект " + failing):
                        probe.trial(1)

    def test_trial_records_first_and_checks_neighbor(self):
        with tempfile.TemporaryDirectory() as temporary:
            probe = self.make_probe(Path(temporary))
            probe.schema = "t_12000001"
            probe.target = "cell/parts-photos/t_12000001/parts/"
            probe.expected = {"part": 10}
            probe.api = m.support.Api("http://unused.invalid")
            with patch.object(probe, "sql_here", return_value=""), patch.object(probe, "pg") as pg, \
                    patch.object(probe, "mc", return_value=""), \
                    patch.object(probe, "snapshot", return_value=probe.expected), \
                    patch.object(probe, "discrepancies"), patch.object(probe, "verify_photos"), \
                    patch.object(probe.api, "require"), \
                    patch.object(probe, "counts", return_value={"read_ok": 0, "write_ok": 0}):
                with self.assertRaisesRegex(m.Error, "Сосед"):
                    probe.trial(1)
                self.assertEqual(probe.report["runs"][0]["number"], 1)
                self.assertEqual(len(pg.call_args_list), 3)
                self.assertEqual([call.args[-2] for call in pg.call_args_list],
                                 ["--section=pre-data", "--section=data", "--section=post-data"])


if __name__ == "__main__":
    unittest.main()
