#!/usr/bin/env python3
"""Самопроверки tools/ci-image.py; запуск: python3 tools/ci-image.py --selftest.

Docker заменён протокольной заглушкой; настоящую сборку это не доказывает.
Подделки возврата дефекта выполняются плоскими копиями в .scratch/.
"""

import io
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

import yaml


def jar_bytes(sha, frontend=True):
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, 'w') as jar:
        jar.writestr('META-INF/build-info.properties', f'build.sha={sha}\n')
        if frontend:
            jar.writestr('BOOT-INF/classes/static/index.html', '<html>production</html>')
    return stream.getvalue()


class DockerProtocol:
    def __init__(self, sha):
        self.sha = sha
        self.image_id = 'sha256:' + 'b' * 64
        self.calls = []
        self.skip_save = False
        self.fail_cp = False

    def __call__(self, *args):
        self.calls.append(args)
        if args[:2] == ('image', 'inspect'):
            return self.image_id
        if args[0] == 'create':
            return 'c' * 64
        if args[0] == 'cp':
            if self.fail_cp:
                raise subprocess.CalledProcessError(1, ['docker', 'cp'])
            Path(args[2]).write_bytes(jar_bytes(self.sha))
        elif args[0] == 'save' and not self.skip_save:
            Path(args[3]).write_bytes(b'tested image archive')
        elif args[0] not in {'rm', 'save', 'load'}:
            raise AssertionError(f'Незнакомая операция Docker: {args}')
        return ''


def run(subject):
    class ImageTests(unittest.TestCase):
        def setUp(self):
            self.sha = 'a' * 40
            self.backend = DockerProtocol(self.sha)
            self.tmp = tempfile.TemporaryDirectory(prefix='ci-image-test-', dir=subject.ROOT / '.scratch')
            self.addCleanup(self.tmp.cleanup)
            self.path = Path(self.tmp.name) / 'image.tar'

        def test_roundtrip_no_rebuild(self):
            subject.save(self.sha, self.path, self.backend)
            subject.load(self.sha, self.path, self.backend)
            names = [call[0] for call in self.backend.calls]
            self.assertEqual(names.count('save'), 1)
            self.assertEqual(names.count('load'), 1)
            self.assertEqual(names.count('cp'), 2)
            self.assertNotIn('build', names)
            self.assertNotIn('buildx', names)

        def test_production_jar_layout(self):
            # Реальная linux/amd64 сборка cf45 хранит build-info в корне jar,
            # а frontend — под BOOT-INF/classes. Общая ошибочная фикстура
            # раньше скрывала отказ helper на исправном production-образе.
            content = io.BytesIO()
            with zipfile.ZipFile(content, 'w') as jar:
                jar.writestr('META-INF/build-info.properties', f'build.sha={self.sha}\n')
                jar.writestr('BOOT-INF/classes/static/index.html', '<html>runtime frontend</html>')
            subject.verify_jar(content.getvalue(), self.sha)
            with zipfile.ZipFile(content) as jar:
                self.assertNotIn('BOOT-INF/classes/META-INF/build-info.properties', jar.namelist())

        def test_wrong_version(self):
            self.backend.sha = 'd' * 40
            with self.assertRaisesRegex(ValueError, 'SHA внутри jar'):
                subject.save(self.sha, self.path, self.backend)
            self.assertFalse(subject.receipt_path(self.path).exists())
            self.assertNotIn('save', [call[0] for call in self.backend.calls])

        def test_missing_frontend(self):
            with self.assertRaises(KeyError):
                subject.verify_jar(jar_bytes(self.sha, frontend=False), self.sha)

        def test_corrupt_jar(self):
            with self.assertRaises(zipfile.BadZipFile):
                subject.verify_jar(b'broken', self.sha)

        def test_sha_required(self):
            for value in ['', 'main', self.sha[:7]]:
                with self.assertRaises(ValueError):
                    subject.verify(value, self.backend)
            self.assertEqual(self.backend.calls, [])

        def test_corrupt_archive_never_loads(self):
            subject.save(self.sha, self.path, self.backend)
            self.path.write_bytes(b'changed')
            with self.assertRaisesRegex(ValueError, 'повреждён'):
                subject.load(self.sha, self.path, self.backend)
            self.assertNotIn('load', [call[0] for call in self.backend.calls])

        def test_wrong_receipt_sha_never_loads(self):
            subject.save(self.sha, self.path, self.backend)
            with self.assertRaisesRegex(ValueError, 'другого SHA'):
                subject.load('d' * 40, self.path, self.backend)
            self.assertNotIn('load', [call[0] for call in self.backend.calls])

        def test_missing_receipt_never_loads(self):
            self.path.write_bytes(b'archive')
            with self.assertRaises(FileNotFoundError):
                subject.load(self.sha, self.path, self.backend)
            self.assertEqual(self.backend.calls, [])

        def test_wrong_loaded_id(self):
            subject.save(self.sha, self.path, self.backend)
            self.backend.image_id = 'sha256:' + 'd' * 64
            with self.assertRaisesRegex(ValueError, 'другой image ID'):
                subject.load(self.sha, self.path, self.backend)

        def test_wrong_loaded_jar(self):
            subject.save(self.sha, self.path, self.backend)
            self.backend.sha = 'e' * 40
            with self.assertRaisesRegex(ValueError, 'SHA внутри jar'):
                subject.load(self.sha, self.path, self.backend)

        def test_save_no_result_cannot_reuse_old_archive(self):
            subject.save(self.sha, self.path, self.backend)
            self.backend.skip_save = True
            with self.assertRaisesRegex(ValueError, 'не создал'):
                subject.save(self.sha, self.path, self.backend)
            self.assertFalse(subject.receipt_path(self.path).exists())

        def test_docker_failure_is_red_and_removes_container(self):
            self.backend.fail_cp = True
            with self.assertRaises(subprocess.CalledProcessError):
                subject.verify(self.sha, self.backend)
            self.assertEqual(self.backend.calls[-1][0], 'rm')

        def test_bases_outputs(self):
            action = yaml.safe_load((subject.ROOT / '.github/actions/build-image/action.yml').read_text())
            bases, = [s for s in action['runs']['steps'] if s.get('id') == 'bases']
            self.assertEqual(bases['shell'], 'bash')
            # Подменяем только Compose. Исполняем цикл из настоящего шага и
            # читаем именно выходы, которые получит build-push-action.
            stub = """docker() {
                test "$1 $2 $3 $4 $5" = "compose -f ops/images.yml config --images" || exit 1
                echo "fixture-$6"
            }
            """
            with tempfile.TemporaryDirectory(dir=subject.ROOT / '.scratch') as tmp:
                output = Path(tmp) / 'outputs'
                subprocess.run(['bash', '-eo', 'pipefail', '-c', stub + bases['run']],
                               env={'GITHUB_OUTPUT': str(output), 'PATH': '/usr/bin:/bin'}, check=True)
                self.assertEqual(output.read_text().splitlines(), [
                    'node=fixture-node', 'maven=fixture-maven',
                    'eclipse_temurin=fixture-eclipse-temurin',
                ])

        def test_composite_builds_production(self):
            action = yaml.safe_load((subject.ROOT / '.github/actions/build-image/action.yml').read_text())
            steps = action['runs']['steps']
            for step in steps:
                self.assertNotIn('if', step)
            builds = [step for step in steps if step.get('uses') == 'docker/build-push-action@v6']
            self.assertEqual(len(builds), 1)
            config = builds[0]['with']
            self.assertEqual(config['context'], '.')
            self.assertEqual(config['file'], 'Dockerfile')
            self.assertNotIn('target', config)
            self.assertEqual(config['platforms'], 'linux/amd64')
            self.assertIs(config['load'], True)
            self.assertIs(config['push'], False)
            self.assertEqual(config['build-args'].splitlines(), [
                'APP_VERSION=${{ inputs.sha }}',
                'NODE_IMAGE=${{ steps.bases.outputs.node }}',
                'MAVEN_IMAGE=${{ steps.bases.outputs.maven }}',
                'ECLIPSE_TEMURIN_IMAGE=${{ steps.bases.outputs.eclipse_temurin }}',
            ])
            self.assertIn('type=gha,scope=partsflow-linux-amd64-', config['cache-from'])
            for path in ['Dockerfile', 'ops/images.yml', '.dockerignore', 'pom.xml', '.mvn/**', 'frontend/package-lock.json']:
                self.assertIn(path, config['cache-from'])
                self.assertIn(path, config['cache-to'])
            self.assertIn("github.event_name == 'push'", config['cache-to'])
            self.assertIn("github.ref == 'refs/heads/main'", config['cache-to'])
            self.assertEqual(builds[0]['env']['DOCKER_BUILD_RECORD_UPLOAD'], 'false')
            self.assertEqual(steps[-1]['run'], 'python3 tools/ci-image.py verify "$IMAGE_SHA"')
            self.assertEqual(steps[0]['run'], 'test "$IMAGE_SHA" = "$(git rev-parse HEAD)"')

    (subject.ROOT / '.scratch').mkdir(exist_ok=True)
    result = unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(ImageTests))
    if not result.wasSuccessful():
        raise ValueError('Самопроверка образа не прошла')


if __name__ == '__main__':
    raise SystemExit('Запускать через python3 tools/ci-image.py --selftest')
