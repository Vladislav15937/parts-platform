#!/usr/bin/env python3
"""Направленные отказы планировщика/агрегатора; python3 tools/backend-shards.py --selftest.

BACKEND_SHARDS_UNDER_TEST=.scratch/имя.py выбирает живую мутацию инструмента.
Фикстуры — только временные данные под .scratch; исполняемые мутации — плоско.
"""
import copy
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
TOOL = Path(os.environ.get('BACKEND_SHARDS_UNDER_TEST', str(ROOT / 'tools/backend-shards.py'))).resolve()
m = runpy.run_path(str(TOOL), run_name='backend_shards')
checks = 0


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def rejected(fn, message):
    global checks
    try:
        fn()
    except (ValueError, KeyError, m['Unchecked']):
        checks += 1
    else:
        raise AssertionError('Не обнаружено: ' + message)


def fixture(root, name, body):
    path = root / 'src/test/java/example' / (name + '.java')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('package example;\n' + body)


def main():
    global checks
    pom = ET.parse(ROOT / 'pom.xml').getroot()
    ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
    require(pom.find('m:properties/m:backend.reportsDirectory', ns).text == '${project.build.directory}/surefire-reports',
            'Обычный Maven потерял прежний каталог отчётов')
    plugin = next(p for p in pom.findall('m:build/m:plugins/m:plugin', ns)
                  if p.find('m:artifactId', ns).text == 'maven-surefire-plugin')
    require(plugin.find('m:configuration/m:reportsDirectory', ns).text == '${backend.reportsDirectory}',
            'Группа Maven не получит новый каталог: параметр не подключён')
    require({e.tag.split('}')[-1] for e in plugin.find('m:configuration', ns)} == {'reportsDirectory'},
            'Вместе с каталогом изменены настройки исполнения тестов')
    checks += 3
    (ROOT / '.scratch').mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='backend-fixtures-', dir=ROOT / '.scratch') as d:
        root = Path(d)
        (root / 'pom.xml').write_text('<project/>')
        (root / 'mvnw').write_text('fixture')
        fixture(root, 'SmallTest', 'class SmallTest { @Test void first() {} }')
        fixture(root, 'LargeTest', 'class LargeTest { @Nested class Group { @Test void nested() {} } }')
        fixture(root, 'Base', 'abstract class Base { @TestFactory void dynamic() {} }')
        fixture(root, 'InheritedTest', 'class InheritedTest extends Base {}')
        fixture(root, 'Images', 'class Images { /* @Test */ String text = "@Test"; }')
        classes = m['discover'](root)
        require(classes == ['example.InheritedTest', 'example.LargeTest', 'example.SmallTest'], 'Неверная discovery Nested/inherited/комментария')
        plan = m['make_plan'](root, 2, 'ordinary', 'a' * 40, {'example.LargeTest': 40, 'example.SmallTest': 1})
        require([len(s['classes']) for s in plan['shards']] == [1, 2], 'Потеря измеренных весов LPT')
        results = []
        for group in plan['shards']:
            suites, cases = [], []
            for name in group['classes']:
                suite = name + '$Group' if name.endswith('LargeTest') else name
                suites.append(dict(classname=suite, seconds=1, tests=1, skipped=0))
                cases.append([suite, 'nested()' if '$' in suite else 'first()', 'passed'])
            results.append(dict(version=1, plan_digest=m['digest'](plan), shard=group['id'], complete=True,
                                maven_exit=0, inventory=dict(suites=suites, cases=cases)))
        baseline = dict(version=1,plan_digest=m['digest'](plan),shard=0,execution_kind='full-baseline',complete=True,maven_exit=0,inventory=dict(suites=[v for r in results for v in r['inventory']['suites']], cases=sorted(c for r in results for c in r['inventory']['cases'])))
        original_verify = m['verify']
        def verify(p, rows, receipt=baseline):
            return original_verify(p, rows, receipt)
        rejected(lambda: original_verify(plan,results), 'отсутствие обязательного receipt')
        for field,value in [('complete',False),('maven_exit',1),('plan_digest','b'*64),('execution_kind','shard')]:
            bad_receipt=copy.deepcopy(baseline)
            bad_receipt[field]=value
            rejected(lambda: original_verify(plan,results,bad_receipt), 'недоказанный baseline '+field)
        partial_receipt=copy.deepcopy(baseline)
        partial_receipt['inventory']['suites'].pop()
        rejected(lambda: original_verify(plan,results,partial_receipt), 'baseline не покрыл класс')
        extra_receipt=copy.deepcopy(baseline)
        extra_receipt['inventory']['suites'].append(dict(classname='example.MissedByDiscoveryTest',tests=1,skipped=0,seconds=0))
        extra_receipt['inventory']['cases'].append(['example.MissedByDiscoveryTest','realMethod()','passed'])
        rejected(lambda: original_verify(plan,results,extra_receipt),'default Surefire нашёл новый класс вне source plan')
        require(verify(plan, results, baseline)['tests'] == 3, 'Живая фикстура не прошла')
        checks += 1
        bad = copy.deepcopy(plan)
        bad['shards'][1]['classes'].append(bad['shards'][0]['classes'][0])
        rejected(lambda: m['validate_plan'](bad), 'двойное назначение')
        bad = copy.deepcopy(plan)
        bad['shards'][1]['classes'].pop()
        rejected(lambda: m['validate_plan'](bad), 'потеря назначения')
        rejected(lambda: verify(plan, results[:1]), 'нет результата shard')
        rejected(lambda: verify(plan, results + results[:1]), 'повтор завершённого shard')
        for field, value, reason in [('complete', False, 'прерванная группа'), ('maven_exit', 1, 'Maven отказал'),
                                     ('plan_digest', 'b' * 64, 'другой SHA/план')]:
            bad = copy.deepcopy(results)
            bad[0][field] = value
            rejected(lambda: verify(plan, bad), reason)
        bad = copy.deepcopy(results)
        bad[0]['inventory']['suites'].pop()
        rejected(lambda: verify(plan, bad), 'пропавший XML класса')
        bad = copy.deepcopy(results)
        bad[0]['inventory']['cases'][0][2] = 'failure'
        rejected(lambda: verify(plan, bad), 'красный JUnit при нулевом Maven')
        bad = copy.deepcopy(results)
        bad[0]['inventory']['cases'][0][2] = 'skipped'
        rejected(lambda: verify(plan, bad, baseline), 'тест превратился в пропуск')
        bad = copy.deepcopy(results)
        bad[0]['inventory']['cases'].append(bad[0]['inventory']['cases'][0])
        rejected(lambda: verify(plan, bad, baseline), 'дублирование testcase')
        bad = copy.deepcopy(results)
        bad[1]['inventory']['cases'][0][1] = 'другой метод'
        rejected(lambda: verify(plan, bad, baseline), 'подмена метода')
        fixture(root, 'NewTest', 'class NewTest { @RepeatedTest(3) void repeated() {} }')
        rejected(lambda: m['validate_plan'](plan, root), 'новый класс после plan')
        fixture(root, 'QualifiedTest', 'class QualifiedTest { @org.junit.jupiter.api.Test void fullName() {} }')
        require('example.QualifiedTest' in m['discover'](root), 'Полное имя JUnit-аннотации потеряно')
        checks += 1
        fresh = m['make_plan'](root, 3, 'ordinary', 'a' * 40, {})
        require('example.NewTest' in fresh['classes'], 'Новый класс не назначен автоматически')
        checks += 1
        fixture(root, 'UnknownTest', 'class UnknownTest { @CompanyTest void custom() {} }')
        rejected(lambda: m['discover'](root), 'неизвестная JUnit мета-аннотация')
        (root / 'src/test/java/example/UnknownTest.java').unlink()
        (root / 'pom.xml').write_text('changed')
        rejected(lambda: m['validate_plan'](fresh, root), 'изменение backend-входов')
        xml = root / 'reports'
        xml.mkdir()
        rejected(lambda: m['inventory'](xml), 'пустой каталог XML')
        (xml / 'TEST-one.xml').write_text('<testsuite name="example.LargeTest$Group" time="1.2" tests="1" failures="0" errors="0" skipped="0"><testcase classname="example.LargeTest$Group" name="nested()"/></testsuite>')
        require(m['inventory'](xml)['cases'] == [['example.LargeTest$Group', 'nested()', 'passed']], 'Nested XML не прочитан')
        checks += 1
        (xml / 'TEST-duplicate.xml').write_bytes((xml / 'TEST-one.xml').read_bytes())
        rejected(lambda: m['inventory'](xml), 'одна suite в двух XML')
        repeated_results=copy.deepcopy(results)
        repeated_results[0]['inventory']['cases'].append(repeated_results[0]['inventory']['cases'][0])
        repeated_receipt=copy.deepcopy(baseline)
        repeated_receipt['inventory']['cases'].append(repeated_results[0]['inventory']['cases'][0])
        require(original_verify(plan,repeated_results,repeated_receipt)['tests']==4, 'Законная кратность repeated потеряна')
        repeated_results[0]['inventory']['cases'].pop(0)
        rejected(lambda: original_verify(plan,repeated_results,repeated_receipt), 'потеря одного одинаково названного repeated/parameterized case')
        checks+=1
        # Проверяем точку вызова CLI: ненулевой исход не теряется в main.
        plan_path = root / 'plan.json'
        cli_plan = m['make_plan'](ROOT, 2, 'ordinary', m['current_revision'](), {})
        shifted = m['make_plan'](ROOT, 3, 'shifted', 'a' * 40, {})
        require(sum(len(g['classes']) for g in shifted['shards']) == len(cli_plan['classes']) - 2,
                'Shifted потерял больше прежних двух S3-классов')
        bad_shifted = copy.deepcopy(shifted)
        bad_shifted['excluded'] = {}
        rejected(lambda: m['validate_plan'](bad_shifted), 'исключения без явной причины')
        checks += 1
        bad_revision = copy.deepcopy(cli_plan)
        bad_revision['revision'] = 'b' * 40
        rejected(lambda: m['validate_revision'](bad_revision), 'тот же backend с другого SHA')
        cli_results = []
        for group in cli_plan['shards']:
            cli_results.append(dict(version=1, plan_digest=m['digest'](cli_plan), shard=group['id'], complete=True,
                maven_exit=0, inventory=dict(suites=[dict(classname=n, tests=1, skipped=0, seconds=1) for n in group['classes']],
                    cases=[[n, 'fixture()', 'passed'] for n in group['classes']])))
        m['save'](plan_path, cli_plan)
        paths = []
        for i, result in enumerate(cli_results):
            p = root / ('result-' + str(i) + '.json')
            m['save'](p, result)
            paths.append(str(p))
        receipt_path = root / 'baseline-receipt.json'
        cli_baseline = dict(version=1,plan_digest=m['digest'](cli_plan),shard=0,execution_kind='full-baseline',complete=True,maven_exit=0,inventory=dict(suites=[v for r in cli_results for v in r['inventory']['suites']],cases=[v for r in cli_results for v in r['inventory']['cases']]))
        m['save'](receipt_path,cli_baseline)
        command = [sys.executable, str(TOOL), 'verify', '--plan', str(plan_path), '--baseline-receipt', str(receipt_path), '--results']
        for mutation in ('loss','duplicate','rename','skip'):
            broken=copy.deepcopy(cli_results)
            cases=broken[0]['inventory']['cases']
            if mutation=='loss': cases.pop(0)
            elif mutation=='duplicate': cases.append(cases[0])
            elif mutation=='rename': cases[0][1]='changed()'
            else: cases[0][2]='skipped'
            bad_path=root/('broken-'+mutation+'.json')
            m['save'](bad_path,broken[0])
            red_inventory=subprocess.run(command+[str(bad_path)]+paths[1:],capture_output=True,text=True)
            require(red_inventory.returncode==1 and 'Executed/skipped' in red_inventory.stderr, 'CLI принял '+mutation)
            checks+=1
        no_receipt=subprocess.run([sys.executable,str(TOOL),'verify','--plan',str(plan_path),'--results']+paths,capture_output=True,text=True)
        require(no_receipt.returncode==2 and '--baseline-receipt' in no_receipt.stderr,'CLI имеет путь без обязательного oracle')
        checks+=1
        green = subprocess.run(command + paths, capture_output=True, text=True)
        require(green.returncode == 0, 'CLI живой фикстуры: ' + green.stderr)
        red = subprocess.run(command + paths[:1], capture_output=True, text=True)
        require(red.returncode == 1 and 'Нет результата группы' in red.stderr, 'CLI скрыл незавершённую группу')
        unknown = subprocess.run(command + [str(root / 'missing.json')], capture_output=True, text=True)
        require(unknown.returncode == 2 and 'НЕ ПРОВЕРЕН' in unknown.stderr, 'Нет файла превратилось в зелёный')
        checks += 3
        for mode,baseline_plan in [('ordinary',cli_plan),('shifted',m['make_plan'](ROOT,2,'shifted',m['current_revision'](),{}))]:
            mode_plan_path=root/(mode+'-baseline-plan.json')
            m['save'](mode_plan_path,baseline_plan)
            argv_path=root/(mode+'-argv.json')
            capture='import json,sys;json.dump(sys.argv[1:],open('+repr(str(argv_path))+',"w"));sys.exit(1)'
            baseline_attempt=subprocess.run([sys.executable,str(TOOL),'run-baseline','--plan',str(mode_plan_path),
                '--output',str(root/(mode+'-baseline-run')),'--java-prefix',json.dumps([sys.executable,'-c',capture])],capture_output=True,text=True)
            require(baseline_attempt.returncode==2,'Отказавший baseline стал зелёным')
            argv=json.loads(argv_path.read_text())
            require(argv[0]==str(ROOT/'mvnw') and argv[1:5]==['-o','-B','-ntp','test'],'Baseline не вызывает обычный Maven test')
            selectors=[a for a in argv if a.startswith('-Dtest=')]
            expected_selectors=[] if mode=='ordinary' else ['-Dtest='+','.join('!'+n for n in m['S3_EXCLUSIONS'])]
            require(selectors==expected_selectors,'Baseline использует shard selector вместо default Surefire')
            checks+=1
        output = root / 'not-executed'
        failed = subprocess.run([sys.executable, str(TOOL), 'run', '--plan', str(plan_path),
            '--shard', '1', '--output', str(output), '--java-prefix', '["/usr/bin/false"]'], capture_output=True, text=True)
        require(failed.returncode == 2 and 'Нет XML' in failed.stderr, 'Неполученный XML не дал неизвестный исход')
        previous = (output / 'result.json').read_bytes()
        require(json.loads(previous)['complete'] is False, 'Незавершённый run назван завершённым')
        stale = subprocess.run([sys.executable, str(TOOL), 'run', '--plan', str(plan_path),
            '--shard', '1', '--output', str(output), '--java-prefix', '["/usr/bin/false"]'], capture_output=True, text=True)
        require(stale.returncode == 2 and (output / 'result.json').read_bytes() == previous,
                'Каталог старого run был повторно использован')
        checks += 2
        timeout_dir = root / 'timed-out'
        timeout = subprocess.run([sys.executable, str(TOOL), 'run', '--plan', str(plan_path),
            '--shard', '1', '--output', str(timeout_dir), '--timeout', '1',
            '--java-prefix', json.dumps([sys.executable, '-c', 'import time; time.sleep(20)'])],
            capture_output=True, text=True, timeout=8)
        require(timeout.returncode == 2 and 'НЕ ПРОВЕРЕН' in timeout.stderr,
                'Реальный таймаут стал завершённым результатом')
        require(json.loads((timeout_dir / 'result.json').read_text())['complete'] is False,
                'Таймаут сохранил завершённый результат')
        checks += 1
    print('Backend shards: ' + str(checks) + ' направленных проверок пройдено')


if __name__ == '__main__':
    main()
