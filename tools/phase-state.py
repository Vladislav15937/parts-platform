#!/usr/bin/env python3
"""Короткий снимок фазы, schema_version=1; замена целиком, не журнал.

python3 tools/phase-state.py write .scratch/phase.json < prepared.json
python3 tools/phase-state.py read .scratch/phase.json
python3 tools/phase-state.py --selftest

До ожидания/передачи подготовьте JSON по docs/codex.md. Только явные поля,
не больше 8 КиБ, без диалогов/секретов. Валидатор не доказывает чтение моделью
и не распознаёт произвольный секрет: за очищенное содержимое отвечает автор.
Файл можно версионировать; временное состояние держите в .scratch/.
0 — записано/прочитано, 1 — неверные данные, 2 — ошибка ввода/вывода.
"""
import argparse
import json
import os
from pathlib import Path
import re
import sys
import tempfile

LIMIT = 8192
ACTIONS = {'read', 'local_write', 'local_commit', 'read_ci', 'push', 'pr', 'verdict', 'merge'}
EXTERNAL = {'push', 'pr', 'verdict', 'merge'}
EVIDENCE = {'file_found', 'instruction_present', 'tool_read', 'operator_claim', 'python_bytes'}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def exact(obj, keys):
    require(isinstance(obj, dict) and set(obj) == set(keys), 'неверный состав полей')


def safe_text(value, limit=240):
    require(isinstance(value, str) and 0 < len(value) <= limit, 'неверная длина строки')
    require(not any(ord(c) < 32 for c in value), 'управляющие символы запрещены')
    require(not re.search(r'(?i)(bearer\s|-----BEGIN|(?:password|secret|token|api_key)\s*[:=])', value),
            'возможный секрет запрещён')


def validate(data):
    exact(data, ('schema_version', 'phase', 'actor', 'worktree', 'heads',
                 'allowed_actions', 'checks', 'artifacts', 'reading', 'next_step'))
    require(type(data['schema_version']) is int and data['schema_version'] == 1, 'неизвестная версия')
    require(data['phase'] in ('implement', 'review', 'ci', 'handoff', 'done', 'blocked'), 'неверная фаза')
    require(data['actor'] in ('root', 'child'), 'неверный исполнитель')
    safe_text(data['worktree'], 1024)
    require(Path(data['worktree']).is_absolute(), 'worktree должен быть абсолютным')
    actions = data['allowed_actions']
    require(isinstance(actions, list) and all(isinstance(a, str) and a in ACTIONS for a in actions),
            'неверные действия')
    require(data['actor'] == 'root' or not EXTERNAL.intersection(actions), 'внешняя запись только у root')
    require(isinstance(data['heads'], list) and 1 <= len(data['heads']) <= 16, 'неверный список голов')
    for head in data['heads']:
        exact(head, ('sha', 'pr', 'task'))
        require(isinstance(head['sha'], str) and re.fullmatch('[0-9a-f]{40}', head['sha']), 'нужен полный SHA')
        require(head['pr'] is None or type(head['pr']) is int and head['pr'] > 0, 'неверный PR')
        safe_text(head['task'], 120)
    for name in ('checks', 'artifacts', 'reading'):
        require(isinstance(data[name], list) and len(data[name]) <= 32, 'слишком много записей')
    for check in data['checks']:
        exact(check, ('command', 'exit', 'artifact'))
        safe_text(check['command'])
        safe_text(check['artifact'], 1024)
        require(check['exit'] is None or type(check['exit']) is int and 0 <= check['exit'] <= 255,
                'неверный exit')
    for artifact in data['artifacts']:
        safe_text(artifact, 1024)
    for reading in data['reading']:
        exact(reading, ('path', 'evidence'))
        safe_text(reading['path'], 1024)
        require(reading['evidence'] in EVIDENCE, 'нужен характер свидетельства чтения')
    safe_text(data['next_step'])
    raw = (json.dumps(data, ensure_ascii=False, indent=2) + '\n').encode()
    require(len(raw) <= LIMIT, 'снимок больше 8 КиБ')
    return raw


def write(path, data):
    raw = validate(data)
    path = Path(path)
    require(not path.is_symlink(), 'ссылка вместо снимка запрещена')
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, prefix='.' + path.name, delete=False) as handle:
            temporary = handle.name
            handle.write(raw)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
    finally:
        if temporary and os.path.exists(temporary):
            os.unlink(temporary)


def read(path):
    with open(path, 'rb') as handle:
        raw = handle.read(LIMIT + 1)
    require(len(raw) <= LIMIT, 'снимок больше 8 КиБ')
    data = json.loads(raw)
    validate(data)
    return data


def selftest():
    import copy
    data = dict(schema_version=1, phase='ci', actor='child', worktree='/tmp/worker',
                heads=[dict(sha=c * 40, pr=n, task=str(n)) for n, c in ((1, 'a'), (2, 'b'))],
                allowed_actions=['read_ci'], checks=[dict(command='test', exit=0, artifact='/tmp/result')],
                artifacts=['/tmp/result'], reading=[dict(path='AGENTS.md', evidence='tool_read')], next_step='Передать root')
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / 'state.json'
        write(path, data)
        require(read(path) == data, 'не прочитан снимок двух задач')
        updated = dict(data, phase='done', checks=[], next_step='Завершено')
        write(path, updated)
        require(read(path) == updated and path.stat().st_size <= LIMIT, 'история не заменена')
        for mutate in (
                lambda d: d.update(raw_dialogue='private'),
                lambda d: d.update(schema_version=2),
                lambda d: d.update(allowed_actions=['push']),
                lambda d: d['heads'][0].update(sha='main'),
                lambda d: d['reading'][0].update(evidence='read'),
                lambda d: d.update(next_step='secret=hidden'),
                lambda d: d.update(artifacts=['x' * 1024] * 16)):
            bad = copy.deepcopy(data)
            mutate(bad)
            try:
                write(path, bad)
            except ValueError:
                pass
            else:
                raise AssertionError('принят неверный снимок')
            require(read(path) == updated, 'неверная запись повредила прежний снимок')
    print('phase-state: самопроверка пройдена (замена, две задачи, границы, запреты)')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selftest', action='store_true')
    parser.add_argument('action', nargs='?', choices=('read', 'write'))
    parser.add_argument('path', nargs='?')
    args = parser.parse_args()
    try:
        if args.selftest:
            selftest()
            return 0
        if not args.action or not args.path:
            parser.error('нужны действие и путь')
        if args.action == 'write':
            raw = sys.stdin.buffer.read(LIMIT + 1)
            require(len(raw) <= LIMIT, 'снимок больше 8 КиБ')
            write(args.path, json.loads(raw))
            print('Снимок фазы заменён')
        else:
            print(validate(read(args.path)).decode(), end='')
        return 0
    except (ValueError, TypeError, KeyError) as error:
        print('Снимок отклонён: ' + str(error), file=sys.stderr)
        return 1
    except OSError:
        print('Снимок: ввод/вывод недоступен', file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
