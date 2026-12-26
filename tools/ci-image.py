#!/usr/bin/env python3
"""Проверенный runtime передаётся публикации файлом, без повторной сборки.

python3 tools/ci-image.py verify <SHA>
python3 tools/ci-image.py save <SHA> /tmp/partsflow-image.tar
python3 tools/ci-image.py load <SHA> /tmp/partsflow-image.tar
python3 tools/ci-image.py --selftest

save создаёт рядом <tar>.json (SHA, image ID, SHA256 файла). load проверяет
обе копии и jar до передачи управления docker tag/push в workflow.
Кэш слоёв не служит свидетельством проверки; jar читается и после cache hit.
Самопроверки без Docker: версия jar, целостность/подмена файла, запрет
пересборки, отсутствие следа save, отказы Docker и договор composite action.
Живой cold/warm BuildKit — отдельный замер; selftest его не изображает.
"""

import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent.parent
IMAGE = 'partsflow:ci'


def sha_arg(sha):
    if not re.fullmatch(r'[0-9a-f]{40}', sha):
        raise ValueError('Нужен полный SHA из 40 строчных hex-символов')
    return sha


def docker(*args):
    return subprocess.check_output(['docker', *map(str, args)], text=True).strip()


def digest(path):
    checksum = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            checksum.update(chunk)
    return checksum.hexdigest()


def verify_jar(content, sha):
    with zipfile.ZipFile(io.BytesIO(content)) as jar:
        info = jar.read('BOOT-INF/classes/META-INF/build-info.properties').decode('utf-8')
        versions = re.findall(r'^build\.sha=(.*)$', info, re.MULTILINE)
        if versions != [sha]:
            raise ValueError('SHA внутри jar не совпадает с проверяемым деревом')
        if not jar.read('BOOT-INF/classes/static/index.html').strip():
            raise ValueError('В runtime отсутствует собранный frontend')


def verify(sha, run=docker):
    sha_arg(sha)
    image_id = run('image', 'inspect', '--format', '{{.Id}}', IMAGE)
    if not re.fullmatch(r'sha256:[0-9a-f]{64}', image_id):
        raise ValueError('Docker не вернул image ID')
    # create не запускает приложение и не требует базы/секретов. Копируем
    # по image ID, чтобы смена локального тега не подменила проверяемые байты.
    container = run('create', image_id)
    if not re.fullmatch(r'[0-9a-f]{12,64}', container):
        raise ValueError('Docker не вернул ID созданного контейнера')
    try:
        with tempfile.TemporaryDirectory(prefix='parts-ci-image-') as tmp:
            jar = Path(tmp) / 'app.jar'
            run('cp', f'{container}:/app/app.jar', jar)
            verify_jar(jar.read_bytes(), sha)
    finally:
        run('rm', container)
    return image_id


def receipt_path(path):
    return Path(str(path) + '.json')


def save(sha, path, run=docker):
    receipt = receipt_path(path)
    # Старый результат не должен пережить неудачный новый save.
    receipt.unlink(missing_ok=True)
    path.unlink(missing_ok=True)
    image_id = verify(sha, run)
    run('save', IMAGE, '-o', path)
    if not path.is_file() or path.stat().st_size == 0:
        raise ValueError('docker save не создал непустой файл образа')
    # save использует тег ради совместимости docker load с прежним workflow;
    # проверяем ID тега ещё раз перед фиксацией свидетельства.
    if run('image', 'inspect', '--format', '{{.Id}}', IMAGE) != image_id:
        raise ValueError('Тег образа сменился во время сохранения')
    receipt.write_text(json.dumps({'sha': sha, 'image_id': image_id,
                                   'tar_sha256': digest(path)}, sort_keys=True) + '\n')


def load(sha, path, run=docker):
    sha_arg(sha)
    receipt = json.loads(receipt_path(path).read_text())
    if receipt.get('sha') != sha:
        raise ValueError('Файл образа сохранён для другого SHA')
    if receipt.get('tar_sha256') != digest(path):
        raise ValueError('Файл образа повреждён или подменён')
    run('load', '-i', path)
    if verify(sha, run) != receipt.get('image_id'):
        raise ValueError('Загружен другой image ID; публикация запрещена')


def selftest():
    import importlib.util
    spec = importlib.util.spec_from_file_location('ci_image_selftest', ROOT / 'tools/ci-image-selftest.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    module.run(sys.modules[__name__])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selftest', action='store_true')
    parser.add_argument('command', choices=['verify', 'save', 'load'], nargs='?')
    parser.add_argument('sha', nargs='?')
    parser.add_argument('path', type=Path, nargs='?')
    args = parser.parse_args()
    try:
        if args.selftest:
            selftest()
        elif not args.command or not args.sha:
            parser.error('Нужны команда и SHA')
        elif args.command == 'verify':
            verify(args.sha)
        elif not args.path:
            parser.error('Нужен путь файла образа')
        else:
            {'save': save, 'load': load}[args.command](args.sha, args.path)
    except (ValueError, OSError, KeyError, zipfile.BadZipFile, subprocess.CalledProcessError) as exc:
        print(f'Образ не проверен: {exc}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
