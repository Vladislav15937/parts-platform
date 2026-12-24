#!/usr/bin/env python3
"""Агрегаты затрат выбранного дерева локальных JSONL без текстов сообщений.

python3 tools/token-report.py --sessions ~/.codex/sessions --root <thread-id> \
    --before 2026-12-24T15:26:33.041Z [--exclude <audit-thread-id>]
python3 tools/token-report.py --selftest

Обязательная исключающая граница --before отсекает текущий аудит. --exclude
отсекает указанные ветви целиком. Родство берётся из session_meta.parent_thread_id.
Считаются usage из token_usage_record и compacted.latest_token_usage_record;
response_id устраняет повторы, включая записанное при автоматическом сжатии.
Кэш — часть входа, reasoning_output — часть выхода; повторно не прибавляются.
Это счётчики API, не уникальный текст и не денежный счёт. Только агрегаты
в stdout. Повреждение/неизвестный формат — код 2, а не нулевой расход.
"""
import argparse
from datetime import datetime
import json
from pathlib import Path
import sys


class Invalid(ValueError):
    pass


def timestamp(value):
    try:
        parsed = datetime.fromisoformat(value.replace('Z', '+00:00'))
        if parsed.tzinfo is None:
            raise ValueError()
        return parsed
    except (ValueError, AttributeError):
        raise Invalid('нужна дата ISO с часовым поясом') from None


def records(path):
    with path.open(encoding='utf-8') as handle:
        for line in handle:
            try:
                value = json.loads(line)
            except ValueError:
                raise Invalid('повреждён JSONL; отчёт не получен') from None
            if not isinstance(value, dict):
                raise Invalid('неверная структура записи')
            yield value


def metadata(paths):
    result = {}
    for path in paths:
        found = False
        for record in records(path):
            if record.get('type') != 'session_meta':
                continue
            payload = record.get('payload', {})
            if not isinstance(payload, dict):
                raise Invalid('неверные метаданные потока')
            identity = payload.get('id')
            parent = payload.get('parent_thread_id')
            if not isinstance(identity, str) or not identity or parent is not None and not isinstance(parent, str):
                raise Invalid('неверные метаданные потока')
            if identity in result and result[identity][0] != parent:
                raise Invalid('противоречивое родство потоков')
            if identity not in result:
                result[identity] = (parent, [])
            result[identity][1].append(path)
            found = True
            break
        if not found:
            raise Invalid('у JSONL нет session_meta; дерево неизвестно')
    return result


def descendants(meta, root):
    if root not in meta:
        raise Invalid('корень дерева не найден')
    selected = {root}
    while True:
        new = {key for key, (parent, _) in meta.items() if parent in selected}
        if new <= selected:
            return selected
        selected |= new


def usage_values(payload):
    identity = payload.get('response_id')
    usage = payload.get('usage')
    if not isinstance(identity, str) or not identity or not isinstance(usage, dict):
        raise Invalid('у usage нет response_id или счётчиков')
    keys = ('input_tokens', 'cached_input_tokens', 'output_tokens', 'reasoning_output_tokens')
    values = tuple(usage.get(key, 0) if key == 'reasoning_output_tokens' else usage.get(key) for key in keys)
    if any(type(value) is not int or value < 0 for value in values):
        raise Invalid('неверный счётчик usage')
    if values[1] > values[0] or values[3] > values[2]:
        raise Invalid('часть счётчика больше целого')
    return identity, values


def report(paths, root, before, excluded=()):
    meta = metadata(paths)
    selected = descendants(meta, root)
    for identity in excluded:
        selected -= descendants(meta, identity)
    if not selected:
        raise Invalid('выбор дерева пуст')
    usage = {}
    compactions = set()
    for identity in sorted(selected):
        for path in meta[identity][1]:
            for record in records(path):
                kind = record.get('type')
                if kind not in ('token_usage_record', 'compacted'):
                    continue
                if timestamp(record.get('timestamp')) >= before:
                    continue
                payload = record.get('payload', {})
                if not isinstance(payload, dict):
                    raise Invalid('неверный payload счётчика')
                if kind == 'compacted':
                    compact_id = payload.get('compaction_response_id')
                    if not isinstance(compact_id, str) or not compact_id:
                        raise Invalid('у сжатия нет response_id')
                    compactions.add(compact_id)
                    payload = payload.get('latest_token_usage_record')
                    if not isinstance(payload, dict):
                        raise Invalid('у сжатия нет usage; расход неизвестен')
                    if payload.get('response_id') != compact_id:
                        raise Invalid('сжатие и usage относятся к разным ответам')
                response, values = usage_values(payload)
                if response in usage and usage[response] != values:
                    raise Invalid('разные счётчики одного response_id')
                usage[response] = values
    totals = [sum(values[i] for values in usage.values()) for i in range(4)]
    return dict(schema_version=1, threads=len(selected), calls=len(usage),
                input_tokens=totals[0], cached_input_tokens=totals[1],
                uncached_input_tokens=totals[0] - totals[1], output_tokens=totals[2],
                reasoning_output_tokens=totals[3], compaction_responses=len(compactions))


def selftest():
    import tempfile
    def record(kind, payload, time='2026-12-24T00:00:00Z'):
        return dict(type=kind, payload=payload, timestamp=time)
    def usage(response, amount):
        return dict(response_id=response, usage=dict(input_tokens=amount, cached_input_tokens=amount-2,
                                                     output_tokens=7, reasoning_output_tokens=3))
    with tempfile.TemporaryDirectory() as directory:
        def put(name, parent, body):
            path = Path(directory) / (name + '.jsonl')
            rows = [record('session_meta', dict(id=name, parent_thread_id=parent))] + body
            path.write_text(''.join(json.dumps(row) + '\n' for row in rows))
            return path
        root_usage = record('token_usage_record', usage('first', 10))
        compact = record('compacted', dict(compaction_response_id='compact', latest_token_usage_record=usage('compact', 20)))
        paths = [put('root', None, [record('response_item', {'text': 'MUST NEVER PRINT'}), root_usage, root_usage, compact]),
                 put('child', 'root', [record('token_usage_record', usage('compact', 20)),
                     record('compacted', dict(compaction_response_id='only-compact', latest_token_usage_record=usage('only-compact', 30)))]),
                 put('audit', 'root', [record('token_usage_record', usage('audit', 900))]),
                 put('audit-child', 'audit', [record('token_usage_record', usage('audit-child', 900))]),
                 put('other', None, [record('token_usage_record', usage('other', 900))])]
        cutoff = timestamp('2026-12-25T00:00:00Z')
        result = report(paths, 'root', cutoff, ['audit'])
        assert result == dict(schema_version=1, threads=2, calls=3, input_tokens=60, cached_input_tokens=54,
                              uncached_input_tokens=6, output_tokens=21, reasoning_output_tokens=9, compaction_responses=2), result
        assert report(paths, 'root', timestamp('2026-12-24T00:00:00Z'))['calls'] == 0
        for changed in (
                record('token_usage_record', dict(usage={})),
                record('token_usage_record', usage('first', 99)),
                record('compacted', dict(compaction_response_id='missing'))):
            extra = put('invalid', 'root', [changed])
            try:
                report(paths + [extra], 'root', cutoff, ['audit'])
            except Invalid:
                pass
            else:
                raise AssertionError('приняты неверные счётчики')
        extra.write_text('{broken\n')
        try:
            report(paths + [extra], 'root', cutoff)
        except Invalid:
            pass
        else:
            raise AssertionError('повреждённый JSONL принят')
    print('token-report: самопроверка пройдена (дерево, аудит, дедупликация, сжатие, счётчики)')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selftest', action='store_true')
    parser.add_argument('--sessions', type=Path)
    parser.add_argument('--root')
    parser.add_argument('--before')
    parser.add_argument('--exclude', action='append', default=[])
    args = parser.parse_args()
    try:
        if args.selftest:
            selftest()
            return 0
        if not args.sessions or not args.root or not args.before:
            parser.error('обязательны --sessions, --root, --before')
        paths = sorted(args.sessions.rglob('*.jsonl'))
        if not paths:
            raise Invalid('файлы потоков не найдены')
        print(json.dumps(report(paths, args.root, timestamp(args.before), args.exclude), indent=2))
        return 0
    except (Invalid, OSError, UnicodeError, TypeError, KeyError):
        print('Отчёт затрат не получен: недоступные или неполные данные; содержимое скрыто', file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
