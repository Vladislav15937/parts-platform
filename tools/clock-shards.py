#!/usr/bin/env python3
"""Полнота групп самопроверок часов: plan / select / verify / --selftest.

Инвентарь выводится из того же фактического набора исполняемых ops/tools/db,
что прежний launcher. Веса лишь балансируют LPT и никогда не отбирают тесты.
Каждая группа запускает оба времени, выдаёт отдельные результаты каждой
попытки; пропуск, дубль, иной SHA/инвентарь и незавершение не зеленеют.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
SKIP = {'db/verify-rollback.py': 'Postgres/Liquibase по каждому changeset; без календарных дат, полный rollback job сохранён'}
PATTERNS = ('ops/*.sh', 'tools/*.sh', 'tools/*.py', 'db/*.py')

ADAPTERS = {'tools/deploy-loss-check.py': {
    'flag': '--unit-test',
    'reason': 'Прежний --selftest без --image выполнял unit_test(), затем argparse exit2. '
              'Сохраняем этот unit-набор на обеих датах. Полный live0120 требует образа; '
              'без образа раньше не выполнялся и здесь не покрыт.'}}


def flag_for(name, text):
    if name in ADAPTERS:
        return ADAPTERS[name]['flag']
    return '--самопроверка' if '--самопроверка' in text else '--selftest' if '--selftest' in text else None


def inventory(root=ROOT):
    found = []
    for entrypoint in ('tools/ci-image.py', 'tools/backend-shards.py'):
        path = root / entrypoint
        if path.exists() and (not os.access(path, os.X_OK) or '--selftest' not in path.read_text()):
            raise ValueError(entrypoint + ': обязательная самопроверка не попадает в инвентарь')
    for pattern in PATTERNS:
        for path in sorted(root.glob(pattern)):
            name = path.relative_to(root).as_posix()
            if name == 'tools/clock-shift-run.sh' or name in SKIP or not os.access(path, os.X_OK):
                continue
            text = path.read_text()
            flag = flag_for(name, text)
            if flag:
                found.append({'file': name, 'flag': flag, 'sha256': hashlib.sha256(path.read_bytes()).hexdigest()})
    return found


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def revision():
    return subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()


def plan(groups):
    if groups < 1:
        raise ValueError('групп должно быть больше нуля')
    items = inventory()
    if len(items) < groups:
        raise ValueError('пустая группа недопустима')
    weights = json.loads((ROOT / 'tools/clock-selfcheck-timings.json').read_text())
    timing = {r['file']: max(1, r['plain_seconds'] + r['shifted_seconds']) for r in weights['rows']}
    bins = [[] for _ in range(groups)]
    totals = [0] * groups
    for item in sorted(items, key=lambda x: (-timing.get(x['file'], 1), x['file'])):
        group = min(range(groups), key=lambda x: (totals[x], x))
        bins[group].append(item)
        totals[group] += timing.get(item['file'], 1)
    order = {item['file']: n for n, item in enumerate(items)}
    for group in bins:
        group.sort(key=lambda item: order[item['file']])
    body = {'version': 1, 'sha': revision(), 'days': 31, 'inventory': items,
            'groups': bins, 'estimated_seconds': totals, 'timing_source': weights['source'], 'skip': SKIP, 'adapters': ADAPTERS}
    body['digest'] = digest(body)
    return body


def validate_plan(value, current=True):
    body = dict(value)
    claimed = body.pop('digest')
    if digest(body) != claimed:
        raise ValueError('digest плана не совпал')
    flat = [item for group in value['groups'] for item in group]
    names = [item['file'] for item in flat]
    if len(names) != len(set(names)) or sorted(flat, key=lambda x:x['file']) != sorted(value['inventory'], key=lambda x:x['file']):
        raise ValueError('потеря или дубль назначения самопроверки')
    if not value['groups'] or any(not group for group in value['groups']):
        raise ValueError('пустая группа')
    if value['days'] != 31 or value['skip'] != SKIP or value.get('adapters') != ADAPTERS:
        raise ValueError('изменён сдвиг или исключения')
    if current and (value['sha'] != revision() or value['inventory'] != inventory()):
        raise ValueError('план другого SHA или инвентаря')


def verify(value, results, current=True):
    validate_plan(value, current)
    if len(results) != len(value['groups']):
        return 2
    seen = set()
    outcome = 0
    for result in results:
        group = result['group']
        if group in seen or type(group) is not int or not 1 <= group <= len(value['groups']):
            raise ValueError('дубль или неизвестная группа')
        seen.add(group)
        if result['sha'] != value['sha'] or result['plan_digest'] != value['digest']:
            raise ValueError('результат другого SHA или плана')
        if result.get('complete') is not True:
            return 2
        rows = result['rows']
        expected = [item['file'] for item in value['groups'][group-1]]
        if [row['file'] for row in rows] != expected:
            raise ValueError('потеря/дубль результатов внутри группы')
        for row in rows:
            if row['budget'] != (360 if row['file'] == 'ops/deploy.sh' else 180):
                raise ValueError('изменён предел самопроверки')
            if any(type(row[key]) is not int or row[key] < 0 for key in ('plain_seconds','shifted_seconds')):
                raise ValueError('нет измерений обеих попыток')
            codes = row['plain'], row['shifted']
            if any(type(code) is not int or code < 0 or code >= 124 or code == 2 for code in codes):
                outcome = 2 if outcome != 1 else 1
            elif any(code != 0 for code in codes):
                outcome = 1
        if result['exit'] not in (0, 1, 2):
            return 2
        if result['exit'] == 1:
            outcome = 1
        elif result['exit'] == 2 and outcome == 0:
            outcome = 2
    return outcome


def selftest():
    import copy
    assert flag_for('tools/deploy-loss-check.py', '--selftest --unit-test') == '--unit-test', 'потерян адаптер unit-набора deploy-loss'
    value = plan(4)
    validate_plan(value)
    results = [{'group': n+1, 'sha': value['sha'], 'plan_digest': value['digest'], 'complete': True, 'exit': 0,
                'rows': [{'file':item['file'], 'plain':0, 'shifted':0, 'plain_seconds':0, 'shifted_seconds':0,
                          'budget':360 if item['file'] == 'ops/deploy.sh' else 180} for item in group]}
               for n, group in enumerate(value['groups'])]
    assert verify(value, results) == 0
    assert verify(value, results[:-1]) == 2
    for mutate in ('duplicate_group', 'missing_row', 'duplicate_row', 'wrong_sha', 'unfinished', 'timeout', 'failed', 'unknown', 'budget', 'measurement'):
        forged = copy.deepcopy(results)
        if mutate == 'duplicate_group': forged[1] = forged[0]
        if mutate == 'missing_row': forged[0]['rows'].pop()
        if mutate == 'duplicate_row': forged[0]['rows'].append(forged[0]['rows'][0])
        if mutate == 'wrong_sha': forged[0]['sha'] = 'f' * 40
        if mutate == 'unfinished': forged[0]['complete'] = False
        if mutate == 'timeout': forged[0]['rows'][0]['plain'] = 124
        if mutate == 'failed': forged[0]['rows'][0]['plain'] = 1
        if mutate == 'unknown': forged[0]['rows'][0]['plain'] = 2
        if mutate == 'budget': forged[0]['rows'][0]['budget'] = 1
        if mutate == 'measurement': del forged[0]['rows'][0]['shifted_seconds']
        try: rc = verify(value, forged)
        except (ValueError, KeyError): rc = 1
        assert rc != 0, mutate
    forged = copy.deepcopy(value)
    forged['groups'][0].pop()
    forged.pop('digest'); forged['digest'] = digest(forged)
    try: validate_plan(forged)
    except ValueError: pass
    else: raise AssertionError('потеря назначения')
    import tempfile
    with tempfile.TemporaryDirectory(dir=ROOT / '.scratch', prefix='inventory-') as tmp:
        fixture = Path(tmp)
        (fixture / 'tools').mkdir()
        entry = fixture / 'tools/new-check.py'
        entry.write_text('#!/usr/bin/env python3\n# --selftest\n')
        entry.chmod(0o755)
        assert inventory(fixture)[0]['file'] == 'tools/new-check.py'
        entry.rename(fixture / 'tools/ci-image.py')
        (fixture / 'tools/ci-image.py').chmod(0o644)
        try: inventory(fixture)
        except ValueError: pass
        else: raise AssertionError('потерян entrypoint без executable')
    print('clock-shards: точная полнота, SHA, пропуски, дубли, незавершение и 0/1/2 проверены')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selftest', '--самопроверка', action='store_true')
    parser.add_argument('command', nargs='?', choices=['plan','select','verify','result','flag'])
    parser.add_argument('--file')
    parser.add_argument('--groups', type=int, default=4)
    parser.add_argument('--group', type=int)
    parser.add_argument('--plan', type=Path)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--rows', type=Path)
    parser.add_argument('--exit', type=int, dest='exit_code')
    parser.add_argument('--results', nargs='+', type=Path)
    args = parser.parse_args()
    try:
        if args.selftest:
            selftest(); return 0
        if args.command == 'flag':
            if args.file not in ADAPTERS:
                raise ValueError('нет адаптера для файла')
            print(ADAPTERS[args.file]['flag']); return 0
        if args.command == 'plan':
            value = plan(args.groups)
            args.output.write_text(json.dumps(value, ensure_ascii=False, indent=2)+'\n')
            print('clock plan:', len(value['inventory']), 'проверок; веса групп', value['estimated_seconds'])
            return 0
        value = json.loads(args.plan.read_text())
        validate_plan(value)
        if args.command == 'select':
            if not args.group or not 1 <= args.group <= len(value['groups']):
                raise ValueError('неизвестная группа')
            print('\n'.join(item['file'] for item in value['groups'][args.group-1]))
            return 0
        if args.command == 'result':
            rows = [json.loads(line) for line in args.rows.read_text().splitlines()]
            result = {'group':args.group, 'sha':value['sha'], 'plan_digest':value['digest'],
                      'complete': True, 'exit':args.exit_code, 'rows':rows}
            args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n')
            return 0
        if args.command == 'verify':
            rc = verify(value, [json.loads(path.read_text()) for path in args.results])
            print('clock groups:', 'полнота и оба времени подтверждены' if rc == 0 else 'отказ' if rc == 1 else 'НЕ ПРОВЕРЕНО')
            return rc
        parser.error('нужна команда')
    except (OSError, KeyError, TypeError, ValueError, subprocess.SubprocessError) as error:
        print('НЕ ПРОВЕРЕНО:', error, file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
