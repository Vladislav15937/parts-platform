#!/usr/bin/env python3
"""Полный backend по независимым JVM/БД; 0 успешно, 1 дефект, 2 нет результата.

plan --shards N --mode ordinary|shifted --output DIR
run --plan DIR/plan.json --shard N --output NEW_DIR [--java-prefix JSON]
run-baseline --plan DIR/plan.json --output NEW_DIR [--java-prefix JSON]
verify --plan DIR/plan.json --results RESULT_JSON... --baseline-receipt BASELINE_RESULT_JSON
verify-full --plan PLAN --receipt FULL_RESULT_JSON --reports DOWNLOADED_XML_DIR
inventory --reports DIR --output FILE
--selftest

run вызывается на отдельном runner с новым PostgreSQL Testcontainers. Параллель
внутри JVM не включается. Перед run Maven и образы прогреваются настоящими
часами. Для shifted вызывающий проверяет календарь JVM +31 день и передаёт
--java-prefix '["faketime","-f","+31d"]'; сам Python остаётся под обычными
часами. Монотонные часы/таймауты libfaketime проверяет вызывающий; явный
FAKETIME_DONT_FAKE_MONOTONIC=1 допустим после такой пробы, а не как обещание
ускорения. XML, maven.log и
result.json сохраняются даже при отказе. Каталог результата обязан быть новым:
старый отчёт не может заменить незавершившийся прогон. Все result.json нужны
verify; одного зелёного Maven недостаточно. SHA плана и digest backend-входов
связывают группы с одним деревом. Публикация и общий workflow — у вызывающего.

Веса — измерение CI, а не список тестов: новые классы включаются автоматически.
Полнота назначения выводится из исходников, фактическое исполнение — из XML,
эквивалентность методов/пропусков — из обязательного отдельного полного
исполнения текущего дерева (run-baseline) на тех же часах. Его цена — ещё
один полный Maven/PostgreSQL прогон каждого режима; он может идти параллельно
группам. Обычный baseline не получает фильтра -Dtest, shifted получает только
прежние два S3-исключения. Простой inventory JSON не является receipt: нужны
успешный Maven, полный набор классов, завершение и привязка к плану/SHA.
verify-full перечитывает скачанные XML полного прогона и сверяет receipt.
Он не заменяет независимый baseline в verify(shards) и не обещает обнаружить
одновременную согласованную подделку receipt+XML. Сравнивается мультимножество: @RepeatedTest законно повторяет XML-имя,
поэтому запрещать все одинаковые имена нельзя. Отсутствие oracle закрывает gate.
"""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import os
import signal
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
WEIGHTS = ROOT / 'tools/backend-test-timings.json'
S3_EXCLUSIONS = {
    'ru.partsflow.inventory.PhotoServiceTest': 'S3 подписывает запрос настоящими часами MinIO; +31 день даёт 403',
    'ru.partsflow.inventory.PhotoArchiveStreamTest': 'S3 подписывает запрос настоящими часами MinIO; +31 день даёт 403',
}


class Unchecked(Exception):
    pass


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def load(path):
    return json.loads(Path(path).read_text())


def save(path, value):
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def discover(root):
    # Строки/комментарии не являются аннотациями. Наследуемые JUnit-методы
    # учитываются и у потомка без собственных методов; @Nested живёт с родителем.
    sources = {}
    for path in sorted((root / 'src/test/java').rglob('*.java')):
        text = path.read_text()
        code = re.sub(r'""".*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|/\*.*?\*/|//[^\n]*', '', text, flags=re.S)
        filename = path.stem
        matches = filename.startswith('Test') or filename.endswith(('Test', 'Tests', 'TestCase'))
        package = re.search(r'\bpackage\s+([\w.]+)\s*;', code)
        declaration = re.search(r'\b(abstract\s+)?class\s+' + re.escape(path.stem) + r'\b(?:\s+extends\s+([\w.]+))?', code)
        if matches:
            require(package and declaration, 'Неподдержанный исходник Surefire: ' + str(path))
        if package and declaration:
            name = package[1] + '.' + path.stem
            tested = bool(re.search(r'@(?:org\.junit\.[\w.]+\.)?(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate|Nested)\b', code))
            sources[name] = (path, bool(declaration[1]), declaration[2], tested)
    def tested(name, seen):
        require(name not in seen, 'Циклическое наследование теста: ' + name)
        path, abstract, parent, own = sources[name]
        if own or not parent:
            return own
        candidates = [p for p in sources if p == parent or p.rsplit('.', 1)[-1] == parent]
        require(len(candidates) <= 1, 'Неоднозначный родитель теста: ' + parent)
        return bool(candidates) and tested(candidates[0], seen | {name})
    result = []
    for name, (path, abstract, parent, own) in sources.items():
        filename = path.stem
        matches = filename.startswith('Test') or filename.endswith(('Test', 'Tests', 'TestCase'))
        if matches and not abstract:
            if tested(name, set()):
                result.append(name)
            else:
                # Surefire выбирает по имени; незнакомая мета-аннотация не
                # должна тихо превратить новый тест в неназначенный класс.
                require(name == 'ru.partsflow.support.TestImages',
                        'Класс подходит Surefire, но JUnit не распознан: ' + name)
    require(result, 'Тестовые классы не найдены')
    return sorted(result)


def backend_digest(root):
    files = [root / 'pom.xml', root / 'mvnw']
    for path in ('tools/backend-shards.py', 'tools/backend-test-timings.json'):
        if (root / path).is_file():
            files.append(root / path)
    for directory in ('src', 'db/changelog', '.mvn'):
        files += [p for p in (root / directory).rglob('*') if p.is_file()]
    return digest([(str(p.relative_to(root)), hashlib.sha256(p.read_bytes()).hexdigest()) for p in sorted(files)])


def validate_plan(plan, root=None):
    require(plan['version'] == 1, 'Неизвестный формат плана')
    require(plan['mode'] in ('ordinary', 'shifted'), 'Неизвестные часы')
    require(re.fullmatch('[0-9a-f]{40}', plan['revision']), 'Нужен полный SHA')
    require(plan['excluded'] == (S3_EXCLUSIONS if plan['mode'] == 'shifted' else {}), 'Изменены исключения S3')
    assigned = [name for group in plan['shards'] for name in group['classes']]
    require(len(assigned) == len(set(assigned)), 'Повтор назначения класса')
    require(len(plan['classes']) == len(set(plan['classes'])), 'Повтор в инвентаре')
    require(set(assigned) == set(plan['classes']) - set(plan['excluded']), 'Потерян или добавлен класс в назначении')
    require([g['id'] for g in plan['shards']] == list(range(1, len(plan['shards']) + 1)), 'Неверные номера групп')
    require(all(g['classes'] for g in plan['shards']), 'Пустая группа')
    if root is not None:
        require(plan['classes'] == discover(root), 'Исходный набор тестов изменился после plan')
        require(plan['backend_digest'] == backend_digest(root), 'Backend-входы изменились после plan')


def current_revision():
    return subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()


def validate_revision(plan):
    require(plan['revision'] == current_revision(), 'План относится к другому SHA головы')


def make_plan(root, count, mode, revision, weights):
    classes = discover(root)
    excluded = S3_EXCLUSIONS if mode == 'shifted' else {}
    require(set(excluded) <= set(classes), 'Исключённый класс S3 исчез: обновите явную причину')
    selected = set(classes) - set(excluded)
    require(1 <= count <= len(selected), 'Неверное число групп')
    groups = [dict(id=i + 1, classes=[], estimated_seconds=0.0) for i in range(count)]
    for name in sorted(selected, key=lambda n: (-weights.get(n, 5.0), n)):
        group = min(groups, key=lambda g: (g['estimated_seconds'], g['id']))
        group['classes'].append(name)
        group['estimated_seconds'] += weights.get(name, 5.0)
    for group in groups:
        group['classes'].sort()
        group['estimated_seconds'] = round(group['estimated_seconds'], 3)
    plan = dict(version=1, revision=revision, mode=mode, backend_digest=backend_digest(root),
                classes=classes, excluded=excluded, shards=groups)
    validate_plan(plan, root)
    return plan


def inventory(directory):
    suites, cases = [], []
    files = sorted(Path(directory).glob('TEST-*.xml'))
    if not files:
        raise Unchecked('Нет XML: результат неизвестен')
    for path in files:
        suite = ET.parse(path).getroot()
        require(suite.tag == 'testsuite', 'Неверный XML: ' + str(path))
        name = suite.attrib['name']
        require(not any(s['classname'] == name for s in suites), 'Повтор suite: ' + name)
        entries = []
        for case in suite.findall('testcase'):
            status = 'failure' if case.find('failure') is not None else 'error' if case.find('error') is not None else 'skipped' if case.find('skipped') is not None else 'passed'
            entry = [case.attrib['classname'], case.attrib['name'], status]
            entries.append(entry)
        # Нулевая родительская suite допустима при @Nested; её методы
        # находятся в отдельных дочерних XML, закреплённых за тем же классом.
        require(int(suite.attrib['tests']) == len(entries), 'Неполный testcase XML')
        require(int(suite.attrib['skipped']) == sum(e[2] == 'skipped' for e in entries), 'Неполный skipped XML')
        require(int(suite.attrib['failures']) == sum(e[2] == 'failure' for e in entries), 'Неполный failure XML')
        require(int(suite.attrib['errors']) == sum(e[2] == 'error' for e in entries), 'Неполный error XML')
        suites.append(dict(classname=name, seconds=float(suite.attrib['time']), tests=int(suite.attrib['tests']), skipped=int(suite.attrib['skipped'])))
        cases += entries
    return dict(suites=suites, cases=sorted(cases))


def validate_result(plan, result):
    require(result['version'] == 1 and result['plan_digest'] == digest(plan), 'Результат от другого плана/SHA')
    require(type(result['shard']) is int and 0 <= result['shard'] <= len(plan['shards']), 'Неверная группа результата')
    require(result['complete'] is True, 'Группа не завершилась')
    require(type(result['maven_exit']) is int and result['maven_exit'] == 0, 'Maven завершился с отказом')
    inv = result['inventory']
    expected = (set(plan['classes']) - set(plan['excluded']) if result['shard'] == 0 else set(plan['shards'][result['shard'] - 1]['classes']))
    actual = {s['classname'].split('$')[0] for s in inv['suites']}
    require(actual == expected, 'Неполный или чужой набор XML: ' + str(sorted(expected ^ actual)))
    require(inv['cases'], 'Нет исполненных тестов')
    require(all(c[2] in ('passed', 'skipped') for c in inv['cases']), 'Есть падения JUnit')
    require(all(c[0].split('$')[0] in expected for c in inv['cases']), 'Чужой testcase')


def _verify_inventories(plan, results, baseline=None):
    validate_plan(plan)
    require(baseline is not None, 'Обязательный полный baseline receipt отсутствует')
    validate_result(plan, baseline)
    require(baseline['shard'] == 0 and baseline.get('execution_kind') == 'full-baseline', 'Нужен receipt полного нешардированного исполнения')
    ids = [r['shard'] for r in results]
    require(Counter(ids) == Counter(g['id'] for g in plan['shards']), 'Нет результата группы или группа повторена')
    for result in results:
        validate_result(plan, result)
    cases = sorted(c for r in results for c in r['inventory']['cases'])
    expected = sorted(baseline['inventory']['cases'])
    require(cases == expected, 'Executed/skipped inventory отличается от полного baseline')
    return dict(classes=len(plan['classes']) - len(plan['excluded']), suites=sum(len(r['inventory']['suites']) for r in results),
                tests=len(cases), skipped=sum(c[2] == 'skipped' for c in cases), mode=plan['mode'], revision=plan['revision'])


def check_xml_match(receipt, actual):
    require(Counter(map(tuple, actual['cases'])) == Counter(map(tuple, receipt['inventory']['cases'])),
            'XML testcase/status/multiplicity отличается от receipt')
    def counters(inv):
        return Counter((s['classname'], s['tests'], s['skipped']) for s in inv['suites'])
    require(counters(actual) == counters(receipt['inventory']), 'XML suite counters отличаются от receipt')


def compare_xml(plan, receipt, reports):
    actual = inventory(reports)
    validate_result(plan, dict(receipt, inventory=actual))
    check_xml_match(receipt, actual)
    return actual

def verify(plan, results, baseline=None, reports=None, baseline_reports=None):
    require(reports is not None and baseline_reports is not None, 'Обязательные XML baseline и каждой группы отсутствуют')
    validate_plan(plan, ROOT)
    validate_revision(plan)
    require(len(reports) == len(results), 'Нет XML каталога группы')
    compare_xml(plan, baseline, baseline_reports)
    for result, directory in zip(results, reports):
        compare_xml(plan, result, directory)
    return _verify_inventories(plan, results, baseline)


def verify_full(plan, receipt, reports):
    # Это приём полного штатного запуска, не независимый oracle для shards.
    # Fresh output гарантирует producer run; время файлов этого не доказывает.
    validate_plan(plan, ROOT)
    validate_revision(plan)
    validate_result(plan, receipt)
    require(receipt['shard'] == 0 and receipt.get('execution_kind') == 'full-baseline',
            'Нужен receipt полного нешардированного исполнения')
    actual = compare_xml(plan, receipt, reports)
    return dict(revision=plan['revision'], mode=plan['mode'], classes=len(plan['classes']) - len(plan['excluded']),
                suites=len(actual['suites']), tests=len(actual['cases']),
                skipped=sum(c[2] == 'skipped' for c in actual['cases']))


def run(plan, shard, output, prefix, timeout=1800):
    validate_plan(plan, ROOT)
    require(0 <= shard <= len(plan['shards']), 'Неизвестная группа')
    require(1 <= timeout <= 1800, 'Таймаут группы должен быть от 1 до 1800 секунд')
    output = Path(output).resolve()
    output.mkdir(parents=True, exist_ok=False)
    reports = output / 'reports'
    selection = (['-Dtest=' + ','.join('!' + n for n in plan['excluded'])] if plan['mode'] == 'shifted' else []) if shard == 0 else ['-Dtest=' + ','.join(plan['shards'][shard - 1]['classes'])]
    command = prefix + [str(ROOT / 'mvnw'), '-o', '-B', '-ntp', 'test',
                        '-Dbackend.reportsDirectory=' + str(reports)] + selection
    result = dict(execution_kind='full-baseline' if shard == 0 else 'shard', version=1, plan_digest=digest(plan), shard=shard, complete=False, maven_exit=None, inventory=None)
    save(output / 'result.json', result)
    start = time.monotonic()
    try:
        with (output / 'maven.log').open('w') as log:
            process = subprocess.Popen(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
            try:
                process.wait(timeout=timeout)
            except BaseException:
                # Maven запускает JVM-потомка: таймаут обязан остановить всю
                # свою группу, иначе законченный shard оставит живую сборку.
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    pass
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.wait()
                raise
        result['maven_exit'] = process.returncode
        if process.returncode < 0 or process.returncode in (124, 126, 127, 130, 137, 143):
            raise Unchecked('Maven оборван или не запущен: ' + str(process.returncode))
        result['inventory'] = inventory(reports)
        result['complete'] = True
        result['elapsed_seconds'] = round(time.monotonic() - start, 3)
        save(output / 'result.json', result)
        validate_result(plan, result)
    finally:
        result['elapsed_seconds'] = round(time.monotonic() - start, 3)
        save(output / 'result.json', result)
    print(json.dumps(result | {'inventory': None}, ensure_ascii=False))


def main():
    if sys.argv[1:] == ['--selftest']:
        import runpy
        runpy.run_path(str(ROOT / 'tools/backend-shards-selftest.py'), run_name='__main__')
        return 0
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest='action', required=True)
    p = sub.add_parser('plan')
    p.add_argument('--shards', type=int, required=True)
    p.add_argument('--mode', choices=['ordinary', 'shifted'], required=True)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--revision')
    p = sub.add_parser('run', aliases=['run-baseline'])
    p.add_argument('--plan', required=True)
    p.add_argument('--shard', type=int)
    p.add_argument('--output', required=True)
    p.add_argument('--timeout', type=int, default=1800)
    p.add_argument('--java-prefix', default='[]', help='JSON argv только для Maven; календарь проверяет вызывающий')
    p = sub.add_parser('verify')
    p.add_argument('--plan', required=True)
    p.add_argument('--results', nargs='+', required=True)
    p.add_argument('--baseline-receipt', required=True)
    p = sub.add_parser('verify-full')
    p.add_argument('--plan', required=True)
    p.add_argument('--receipt', required=True)
    p.add_argument('--reports', required=True)
    p = sub.add_parser('inventory')
    p.add_argument('--reports', required=True)
    p.add_argument('--output', required=True)
    args = parser.parse_args()
    try:
        if args.action == 'plan':
            revision = args.revision or current_revision()
            require(revision == current_revision(), 'План должен называться текущим SHA головы')
            plan = make_plan(ROOT, args.shards, args.mode, revision, load(WEIGHTS)['seconds'])
            args.output.mkdir(parents=True, exist_ok=False)
            save(args.output / 'plan.json', plan)
            for group in plan['shards']:
                (args.output / ('shard-' + str(group['id']) + '.txt')).write_text('\n'.join(group['classes']) + '\n')
            print(json.dumps({g['id']: g['estimated_seconds'] for g in plan['shards']}))
        elif args.action == 'verify-full':
            print(json.dumps(verify_full(load(args.plan), load(args.receipt), args.reports), ensure_ascii=False))
        elif args.action == 'inventory':
            save(args.output, inventory(args.reports))
        elif args.action == 'verify':
            validate_plan(load(args.plan), ROOT)
            validate_revision(load(args.plan))
            print(json.dumps(verify(load(args.plan), [load(p) for p in args.results], load(args.baseline_receipt), [Path(p).parent / 'reports' for p in args.results], Path(args.baseline_receipt).parent / 'reports'), ensure_ascii=False))
        else:
            prefix = json.loads(args.java_prefix)
            require(isinstance(prefix, list) and all(isinstance(s, str) for s in prefix), 'Префикс должен быть argv')
            plan = load(args.plan)
            validate_revision(plan)
            require(args.action == 'run-baseline' or args.shard is not None, 'Нужен номер группы')
            require(args.action != 'run-baseline' or args.shard is None, 'Baseline не принимает номер группы')
            run(plan, 0 if args.action == 'run-baseline' else args.shard, args.output, prefix, args.timeout)
        return 0
    except (ValueError, KeyError, TypeError, ET.ParseError) as error:
        print('Backend inventory: ' + str(error), file=sys.stderr)
        return 1
    except (OSError, subprocess.SubprocessError, Unchecked, KeyboardInterrupt) as error:
        print('Backend НЕ ПРОВЕРЕН: ' + str(error), file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
