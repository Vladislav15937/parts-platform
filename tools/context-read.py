#!/usr/bin/env python3
"""Пакетное чтение списка codex-context без записи и без удалённой модели.

python3 tools/context-read.py <пути-задачи> --batch 0 --limit-bytes 24000
python3 tools/context-read.py --selftest

Нумерация с нуля. Каждый пакет объявляет продолжение и диапазоны БАЙТОВ
исходного файла [start,end), SHA256 и размер. Лимит включает разделители;
UTF-8 не обрезается. Вывод — текст для чтения, не заявление о чтении моделью.
Сам маршрутизатор codex-context.py по-прежнему выводит только список файлов.
"""
import argparse
import hashlib
import importlib.util
import sys
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('codex_context', ROOT / 'tools/codex-context.py')
router = importlib.util.module_from_spec(spec)
spec.loader.exec_module(router)


def block(record):
    path, digest, start, end, size, payload = record
    return (f'\n=== {path} sha256={digest} bytes=[{start},{end})/{size} ===\n'
            + payload.decode('utf-8') + '\n=== конец диапазона ===\n')


def render(records, number, total):
    return (f'Пакет {number}/{total - 1}; продолжение: '
            + (f'--batch {number + 1}' if number + 1 < total else 'НЕТ, список завершён')
            + '\nДиапазоны — байты [начало,конец); это вывод файлов, не свидетельство чтения моделью.\n'
            + ''.join(block(record) for record in records))


def pack(entries, limit):
    if limit < 1024:
        raise ValueError('лимит должен быть не меньше 1024 байт')
    batches, current = [], []
    # Запас под заголовок пакета с номерами, проверяемый ещё раз после сборки.
    available = limit - 300
    used = 0
    for path, data in entries:
        data.decode('utf-8')
        digest = hashlib.sha256(data).hexdigest()
        offset = 0
        first = True
        while offset < len(data) or first:
            empty = (path, digest, offset, offset, len(data), b'')
            overhead = len(block(empty).encode('utf-8')) + 32
            capacity = available - used - overhead
            if capacity < 4:
                if not current:
                    raise ValueError('разделитель файла не помещается в лимит: ' + path)
                batches.append(current)
                current, used = [], 0
                continue
            end = min(len(data), offset + capacity)
            if end < len(data):
                # Граница Unicode сначала; затем предпочитаем целую строку.
                while end > offset and data[end] & 0xC0 == 0x80:
                    end -= 1
                newline = data.rfind(b'\n', offset, end)
                if newline >= offset:
                    end = newline + 1
            payload = data[offset:end]
            record = (path, digest, offset, end, len(data), payload)
            used += len(block(record).encode('utf-8'))
            current.append(record)
            first = False
            offset = end
            if end < len(data):
                batches.append(current)
                current, used = [], 0
    if current or not batches:
        batches.append(current)
    if any(len(render(records, n, len(batches)).encode('utf-8')) > limit for n, records in enumerate(batches)):
        raise ValueError('пакет с разделителями превысил лимит; чтение не выполнено')
    return batches


def selftest():
    class Reading(unittest.TestCase):
        def test_limit_continuation_and_lossless_utf8(self):
            entries = [('docs/русский.md', ('строка🔥\n' * 1700).encode()),
                       ('empty.md', b''), ('long-line.md', ('я' * 5000).encode())]
            for limit in (1024, 24000):
                batches = pack(entries, limit)
                restored = {path: bytearray() for path, _ in entries}
                for n, records in enumerate(batches):
                    output = render(records, n, len(batches))
                    self.assertLessEqual(len(output.encode()), limit)
                    self.assertIn('--batch ' + str(n + 1) if n + 1 < len(batches) else 'список завершён', output)
                    for path, digest, start, end, size, payload in records:
                        self.assertEqual(len(restored[path]), start)
                        self.assertEqual(end - start, len(payload))
                        payload.decode('utf-8')
                        restored[path].extend(payload)
                self.assertEqual({p: bytes(v) for p, v in restored.items()}, dict(entries))

        def test_invalid_and_incomplete(self):
            for limit in (-1, 0, 1000):
                with self.assertRaises(ValueError):
                    pack([('file', b'data')], limit)
            with self.assertRaises(UnicodeDecodeError):
                pack([('file', b'\xff')], 1024)
            with self.assertRaises(ValueError):
                pack([('x' * 2000, b'data')], 1024)
            batches = pack([('file', ('я' * 3000).encode())], 1024)
            self.assertGreater(len(batches), 1)
            # Мутация «потеряли продолжение» не должна проходить реконструкцию.
            incomplete = b''.join(record[-1] for records in batches[:-1] for record in records)
            self.assertNotEqual(incomplete, ('я' * 3000).encode())
    return unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(Reading)).wasSuccessful()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('paths', nargs='*')
    parser.add_argument('--batch', type=int, default=0)
    parser.add_argument('--limit-bytes', type=int, default=24000)
    parser.add_argument('--selftest', action='store_true')
    args = parser.parse_args()
    if args.selftest:
        return 0 if selftest() else 1
    try:
        files = router.context(ROOT, args.paths)
        batches = pack([(path, (ROOT / path).read_bytes()) for path in files], args.limit_bytes)
        if not 0 <= args.batch < len(batches):
            raise ValueError(f'нет пакета {args.batch}; допустимы 0…{len(batches) - 1}')
        sys.stdout.write(render(batches[args.batch], args.batch, len(batches)))
        return 0
    except (OSError, ValueError) as error:
        print('Чтение НЕ выполнено: ' + str(error), file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
