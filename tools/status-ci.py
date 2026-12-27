#!/usr/bin/env python3
"""Строгий короткий CI служебных отметок; политика — docs/status-ci-policy.md.

--route: GitHub event → outputs mode/ancestor; ошибки git дают полный путь.
--check: проверка обвязки workflow. --selftest: реальные git-истории и CI fixtures.
Доказательство базы: 0 успех, 1 отказ, 2 неизвестно; сеть только read-only gh api.
"""
import argparse
import copy
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

import yaml

ROOT = Path(__file__).resolve().parent.parent
CI = '.github/workflows/ci.yml'
FULL_ONLY = {'changelog', 'migration-compat', 'endpoints', 'test-output-filter',
             'test-schemas', 'date-mines', 'md-headings', 'recovery-point',
             'ci-plan', 'clock-frontend', 'clock-selfchecks', 'backend-full', 'clock-shift', 'migrations', 'rollback', 'mirror', 'backend', 'frontend', 'deployment'}
SHORT = {'status-ci', 'fakes', 'agent-contracts', 'worktrees'}
MODE_IF = "needs.status-ci.outputs.mode != 'status'"
PUSH_IF = "github.event_name == 'push'"
NONVERDICT = {'cancelled', 'skipped', 'timed_out', 'stale', 'neutral', 'action_required', '', None}


def git(repo, *args):
    return subprocess.check_output(['git', '-C', str(repo), *args], stderr=subprocess.DEVNULL)


def skeleton(data):
    """Сохраняем побайтно всё, кроме трёх простых скалярных строк заголовка.

    YAML anchors/aliases и сложные формы не разрешаем: изменение одной строки
    через alias могло бы изменить смысл другого поля при неизменных байтах.
    """
    text = data.decode('utf-8', errors='strict')
    if not text.startswith('---\n'):
        raise ValueError('нет простого frontmatter')
    header, body = text[4:].split('\n---\n', 1)
    if any(c in header for c in ('\r', '\x85', '\u2028', '\u2029')):
        raise ValueError('необычный разделитель строк')
    lines = header.splitlines(keepends=True)
    keys = []
    out = []
    for line in lines:
        match = re.fullmatch(r'([a-z]+): ([^\r\n]*)(\n?)', line)
        if not match or re.search(r'[&*!|>{}\[\]]', match[2]):
            raise ValueError('сложный frontmatter')
        key = match[1]
        if key in keys:
            raise ValueError('повтор поля')
        keys.append(key)
        if key in {'status', 'pr', 'assignee'}:
            value = yaml.safe_load('value: ' + match[2])['value']
            if value is not None and type(value) not in (str, int):
                raise ValueError('не скаляр')
            out.append(key + ': <service>' + match[3])
        else:
            out.append(line)
    if not {'id', 'title', 'source', 'status', 'pr', 'assignee'} <= set(keys):
        raise ValueError('неполный frontmatter')
    return ''.join(out) + '\n---\n' + body


def status_edge(repo, base, head):
    rows = git(repo, 'diff', '--raw', '--no-abbrev', '--no-renames', '-z', base, head).split(b'\0')
    if rows == [b'']:
        return False
    if rows[-1] != b'' or len(rows) % 2 != 1:
        raise ValueError('неизвестный diff')
    for i in range(0, len(rows) - 1, 2):
        meta = rows[i].decode('ascii').split()
        path = rows[i + 1].decode('utf-8')
        if len(meta) != 5:
            raise ValueError('неизвестная запись diff')
        old, new, _oldsha, _newsha, kind = meta
        if (kind != 'M' or old != ':' + new or new not in {'100644', '100755'}
                or not re.fullmatch(r'tasks/[0-9]{4}-[^/]+\.md', path)):
            return False
        before = git(repo, 'show', base + ':' + path)
        after = git(repo, 'show', head + ':' + path)
        if skeleton(before) != skeleton(after):
            return False
    return True


def classify(repo, event, ref, before, head):
    if event != 'push' or ref != 'refs/heads/main':
        return {'mode': 'full', 'reason': 'только push main'}
    try:
        if not re.fullmatch('[0-9a-f]{40}', before or '') or not re.fullmatch('[0-9a-f]{40}', head or ''):
            raise ValueError('неполные SHA')
        git(repo, 'merge-base', '--is-ancestor', before, head)
        cursor = head
        crossed_before = False
        for _ in range(1000):
            parents = git(repo, 'rev-list', '--parents', '-n', '1', cursor).decode().split()[1:]
            if len(parents) != 1:
                break
            if not status_edge(repo, parents[0], cursor):
                break
            cursor = parents[0]
            crossed_before |= cursor == before
        else:
            raise ValueError('цепочка слишком длинная')
        if cursor != head and crossed_before:
            return {'mode': 'status', 'ancestor': cursor, 'reason': 'только служебные поля'}
        return {'mode': 'full', 'reason': 'изменение вне служебных полей'}
    except (subprocess.SubprocessError, OSError, ValueError, UnicodeError, yaml.YAMLError):
        return {'mode': 'full', 'reason': 'область не доказана'}


def api(endpoint):
    raw = subprocess.check_output(['gh', 'api', '--paginate', '--slurp', endpoint],
                                  stderr=subprocess.DEVNULL, timeout=60)
    pages = json.loads(raw)
    if not isinstance(pages, list) or not pages:
        raise ValueError('нет страниц API')
    return pages


def items(pages, key):
    counts = {page['total_count'] for page in pages}
    if len(counts) != 1 or any(type(c) is not int or c < 0 for c in counts):
        raise ValueError('нет согласованного total_count')
    if any(not isinstance(page[key], list) for page in pages):
        raise ValueError('неполный список API')
    result = [value for page in pages for value in page[key]]
    if len(result) != next(iter(counts)):
        raise ValueError('получены не все страницы API')
    return result


def required_job_names(workflow):
    """GitHub возвращает уже развёрнутые имена статической матрицы."""
    import itertools
    result = set()
    for key, job in workflow['jobs'].items():
        if key in {'publish', 'image-cleanup'}:
            continue
        name = job.get('name', key)
        matrix = job.get('strategy', {}).get('matrix', {})
        if not isinstance(matrix, dict) or set(matrix) & {'include','exclude'}:
            raise ValueError('динамическая матрица не доказана')
        if any(not isinstance(values, list) or not values for values in matrix.values()):
            raise ValueError('пустая или динамическая ось')
        for values in itertools.product(*matrix.values()):
            expanded = name
            for axis, value in zip(matrix, values):
                expanded = re.sub(r'\$\{\{\s*matrix\.' + re.escape(axis) + r'\s*\}\}',
                                  lambda _match: str(value), expanded)
            if '${{' in expanded or expanded in result:
                raise ValueError('неразрешённое или повторное имя job')
            result.add(expanded)
    return result


def proof(sha, workflow, runs, jobs_by_run):
    """Проверяем все CI прогоны головы и наличие полного push main.

    Успех workflow сам по себе недостаточен: на служебной голове тяжёлые
    jobs пропущены, поэтому полный прогон доказывается поимённо.
    """
    try:
        required = required_job_names(workflow)
        if not {'Бэкенд', 'Фронтенд', 'Развёртывание'} <= required:
            return 2
        matching = [r for r in runs if r['head_sha'] == sha and r['path'] == CI]
        if not matching:
            return 2
        if any(r['status'] == 'completed' and r['conclusion'] not in NONVERDICT | {'success'}
               for r in matching):
            return 1
        if any(r['status'] != 'completed' or r['conclusion'] != 'success' for r in matching):
            return 2
        full = False
        for run in matching:
            if run['event'] != 'push' or run['head_branch'] != 'main':
                continue
            jobs = jobs_by_run[run['id']]
            named = {j['name']: j for j in jobs}
            if len(named) != len(jobs):
                return 2
            if required <= set(named) and all(named[n]['status'] == 'completed'
                                              and named[n]['conclusion'] == 'success' for n in required):
                full = True
        return 0 if full else 2
    except (KeyError, TypeError, ValueError, AttributeError):
        return 2


def prove_live(repo, sha, repository):
    try:
        if not re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', repository):
            return 2
        workflow = yaml.safe_load(git(repo, 'show', sha + ':' + CI))
        pages = api(f'repos/{repository}/actions/workflows/ci.yml/runs?head_sha={sha}&per_page=100')
        runs = items(pages, 'workflow_runs')
        if proof(sha, workflow, runs, {}) == 1:
            return 1
        jobs = {}
        for run in runs:
            if not isinstance(run, dict):
                return 2
            if run.get('head_sha') == sha and run.get('path') == CI:
                pages = api(f'repos/{repository}/actions/runs/{run["id"]}/jobs?per_page=100')
                jobs[run['id']] = items(pages, 'jobs')
        return proof(sha, workflow, runs, jobs)
    except (subprocess.SubprocessError, OSError, ValueError, KeyError, TypeError, AttributeError, yaml.YAMLError):
        return 2


def route(repo, event, env, output_path):
    result = classify(repo, env.get('GITHUB_EVENT_NAME'), env.get('GITHUB_REF'),
                      event.get('before'), env.get('GITHUB_SHA'))
    if result['mode'] == 'status':
        outcome = prove_live(repo, result['ancestor'], env.get('GITHUB_REPOSITORY', ''))
        if outcome:
            print(f'Полный CI кодового предка {result["ancestor"]}: ' + ('отказ' if outcome == 1 else 'неизвестно'))
            return outcome
    print(json.dumps(result, ensure_ascii=False))
    with open(output_path, 'a') as output:
        output.write('mode=' + result['mode'] + '\n')
    return 0


def needs(job):
    value = job.get('needs', [])
    return [value] if isinstance(value, str) else value


def check_workflow(workflow):
    jobs = workflow.get('jobs', {})
    errors = []
    unknown = set(jobs) - FULL_ONLY - SHORT - {'publish', 'image-cleanup'}
    if unknown:
        errors.append('задачи без политики пути: ' + ', '.join(sorted(unknown)))
    route = jobs.get('status-ci', {})
    if route.get('if') or route.get('needs'):
        errors.append('status-ci должен запускаться без условия и зависимостей')
    commands = [s.get('run', '') for s in route.get('steps', []) if not s.get('if') and not s.get('continue-on-error')]
    for command in ('python3 tools/status-ci.py --selftest', 'python3 tools/status-ci.py --check',
                    'python3 tools/status-ci.py --route'):
        if command not in commands:
            errors.append('нет обязательного шага ' + command)
    if route.get('continue-on-error'):
        errors.append('status-ci не может игнорировать отказ')
    if route.get('outputs') != {'mode': '${{ steps.route.outputs.mode }}'}:
        errors.append('нет выхода mode классификатора')
    for key in FULL_ONLY:
        job = jobs.get(key, {})
        expected = [n for n in needs(job) if n != 'status-ci']
        if 'status-ci' not in needs(job) or job.get('if') != MODE_IF or job.get('continue-on-error'):
            errors.append(key + ': полный путь обязан зависеть от status-ci и mode')
        graph_needs = {'migrations':['mirror'], 'rollback':['mirror'],
                       'deployment':['mirror'], 'recovery-point':['mirror'],
                       'clock-selfchecks':['ci-plan'],
                       'backend-full':['mirror','ci-plan'],
                       'backend':['ci-plan','backend-full'],
                       'clock-shift':['ci-plan','clock-frontend','clock-selfchecks','backend']}
        if expected != graph_needs.get(key, []):
            errors.append(key + ': изменён точный набор needs полного пути')
    for key in SHORT - {'status-ci'}:
        if key not in jobs or jobs[key].get('if') or jobs[key].get('needs') or jobs[key].get('continue-on-error'):
            errors.append(key + ': короткий путь обязан выполнять проверку')
    publish = jobs.get('publish', {})
    if 'status-ci' not in needs(publish) or publish.get('if') != PUSH_IF + ' && ' + MODE_IF:
        errors.append('publish: status-ci обязателен в needs и условии')
    cleanup = jobs.get('image-cleanup', {})
    if 'status-ci' not in needs(cleanup) or cleanup.get('if') != 'always() && ' + MODE_IF:
        errors.append('image-cleanup: короткий путь не меняет образы/копии')
    return errors


def selftest():
    with tempfile.TemporaryDirectory(prefix='status-ci-', dir=ROOT / '.scratch') as directory:
        repo = Path(directory)
        def g(*args):
            return git(repo, *args).decode().strip()
        g('init', '-q')
        g('config', 'user.email', 'selftest@example.invalid')
        g('config', 'user.name', 'Selftest')
        (repo / 'tasks').mkdir()
        task = repo / 'tasks/0001-test.md'
        original = '---\nid: 0001\ntitle: Проверка\nstatus: новая\nassignee: coder\nsource: поручение\npr: null\n---\n\nТело\n'
        task.write_text(original)
        def commit():
            g('add', '-A')
            g('commit', '-qm', 'fixture')
            return g('rev-parse', 'HEAD')
        wf = {'jobs': {key: {'name': name} for key, name in
                       [('backend', 'Бэкенд'), ('frontend', 'Фронтенд'), ('deployment', 'Развёртывание')]}}
        (repo / CI).parent.mkdir(parents=True)
        (repo / CI).write_text(yaml.safe_dump(wf, allow_unicode=True))
        base = commit()
        task.write_text(original.replace('status: новая', 'status: слита'))
        status = commit()
        def mode(before, head, event='push', ref='refs/heads/main'):
            return classify(repo, event, ref, before, head)['mode']
        assert mode(base, status) == 'status', 'обычный статус отвергнут'
        task.write_text(task.read_text().replace('pr: null', 'pr: 42'))
        chain = commit()
        status_chain = chain
        assert mode(status, chain) == 'status', 'цепочка статусов отвергнута'
        assert classify(repo, 'push', 'refs/heads/main', status, chain)['ancestor'] == base
        task.write_text(task.read_text().replace('assignee: coder', 'assignee: conductor'))
        assignee = commit()
        assert mode(chain, assignee) == 'status', 'assignee отвергнут'
        status_chain = assignee
        assert mode(base, chain, 'pull_request') == 'full', 'PR сокращён'
        assert mode(base, chain, ref='refs/heads/feature') == 'full', 'push ветки сокращён'
        assert mode('0' * 40, chain) == 'full', 'нулевая база сокращена'
        assert mode('f' * 40, chain) == 'full', 'ошибка git разрешила skip'
        task.write_text(original + 'Скрытая правка\n')
        body = commit()
        task.write_text(original.replace('status: новая', 'status: готово'))
        undo = commit()
        assert mode(chain, undo) == 'full', 'правка тела, отменённая следующим коммитом, скрыта'
        for field in ('id', 'title', 'source'):
            task.write_text(original.replace(field + ': ', field + ': changed '))
            head = commit()
            assert mode(chain, head) == 'full', field + ' сокращён'
            task.write_text(original)
            chain = commit()
        for path in ('tasks/0002-new.md', 'tasks/README.md', 'tasks/AGENTS.md',
                     'src/code.java', 'src/test.java', 'db/schema.sql', CI):
            target = repo / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(original)
            old = g('rev-parse', 'HEAD')
            head = commit()
            assert mode(old, head) == 'full', path + ' сокращён'
        old = g('rev-parse', 'HEAD')
        task.unlink()
        head = commit()
        assert mode(old, head) == 'full', 'удаление сокращено'
        task.write_text(original)
        old = commit()
        task.chmod(0o755)
        head = commit()
        assert mode(old, head) == 'full', 'смена режима сокращена'
        task.unlink()
        task.symlink_to('0002-new.md')
        old = head
        head = commit()
        assert mode(old, head) == 'full', 'symlink сокращён'
        old = head
        g('mv', 'tasks/0002-new.md', 'tasks/0003-renamed.md')
        head = commit()
        assert mode(old, head) == 'full', 'rename сокращён'
        for invalid in (original.replace('pr: null', 'pr: &shared 42'),
                        original.replace('pr: null', 'pr: 1\npr: 2')):
            try:
                skeleton(invalid.encode())
                raise AssertionError('сложный YAML разрешён')
            except ValueError:
                pass
        run = dict(id=1, head_sha=base, path=CI, status='completed', conclusion='success',
                   event='push', head_branch='main')
        full = {1: [dict(name=j['name'], status='completed', conclusion='success') for j in wf['jobs'].values()]}
        assert proof(base, wf, [run], full) == 0, 'полный зелёный предок не принят'
        assert proof(base, wf, [], {}) == 2, 'нет CI принято за зелень'
        for conclusion, expected in [('failure', 1), ('cancelled', 2), ('timed_out', 2), ('', 2)]:
            assert proof(base, wf, [dict(run, conclusion=conclusion)], full) == expected, 'tri-state потерян'
        assert proof(base, wf, [dict(run, status='in_progress')], full) == 2
        assert proof(base, wf, [run, dict(run, id=2, conclusion='failure')], full) == 1
        assert proof(base, wf, [dict(run, head_sha=status)], full) == 2, 'соседний SHA принят'
        assert proof(base, wf, [dict(run, event='pull_request')], full) == 2, 'нет полного push main'
        shortened = copy.deepcopy(full)
        shortened[1][0]['conclusion'] = 'skipped'
        assert proof(base, wf, [run], shortened) == 2, 'служебный CI принят за полный'
        assert proof(base, wf, [run], {}) == 2, 'нет jobs принято за полный CI'
        # Настоящий gh-процесс с файловым источником API: транспортные ошибки,
        # JSON и запись outputs проверяются тем же путём, что на раннере.
        from unittest.mock import patch
        bindir = repo / 'bin'
        bindir.mkdir()
        stub = bindir / 'gh'
        stub.write_text("#!/usr/bin/env python3\nimport json, os, sys\n"
                        "fixture = json.load(open(os.environ['STATUS_CI_FIXTURE']))\n"
                        "if fixture.get('error'): sys.exit(1)\n"
                        "if 'raw' in fixture: print(fixture['raw']); sys.exit(0)\n"
                        "if '/jobs?' in sys.argv[-1]: value = fixture.get('job_pages', [{'jobs': fixture.get('jobs', [])}])\n"
                        "else: value = fixture.get('run_pages', [{'workflow_runs': fixture.get('runs', [])}])\n"
                        "key = 'jobs' if '/jobs?' in sys.argv[-1] else 'workflow_runs'\n"
                        "if not fixture.get('omit_count'):\n"
                        "    for page in value: page.setdefault('total_count', sum(len(p[key]) for p in value))\n"
                        "print(json.dumps(value))\n")
        stub.chmod(0o755)
        fixture = repo / 'ci-fixture.json'
        output = repo / 'outputs'
        env = dict(GITHUB_EVENT_NAME='push', GITHUB_REF='refs/heads/main',
                   GITHUB_SHA=status, GITHUB_REPOSITORY='fixture/repo')
        with patch.dict(os.environ, {'PATH': str(bindir) + os.pathsep + os.environ['PATH'],
                                     'STATUS_CI_FIXTURE': str(fixture)}):
            for label, data, expected in (
                ('зелёный полный предок', {'runs': [run], 'jobs': full[1]}, 0),
                ('красный предок', {'runs': [dict(run, conclusion='failure')], 'jobs': []}, 1),
                ('неизвестный предок', {'runs': [], 'jobs': []}, 2),
                ('предок идёт', {'runs': [dict(run, status='in_progress')], 'jobs': []}, 2),
                ('пропущен backend', {'runs': [run], 'jobs': shortened[1]}, 2),
                ('сеть не ответила', {'error': True}, 2),
                ('повреждён JSON', {'raw': '{'}, 2),
                ('нет total_count', {'runs': [run], 'jobs': full[1], 'omit_count': True}, 2),
                ('недостающая страница', {'run_pages': [{'workflow_runs': [run], 'total_count': 2}], 'jobs': full[1]}, 2),
                ('красная вторая страница', {'run_pages': [{'workflow_runs': [run]},
                  {'workflow_runs': [dict(run, id=2, conclusion='failure')]}], 'jobs': full[1]}, 1),
                ('jobs на двух страницах', {'runs': [run], 'job_pages': [{'jobs': full[1][:1]},
                  {'jobs': full[1][1:]}]}, 0)):
                fixture.write_text(json.dumps(data))
                output.write_text('')
                rc = route(repo, {'before': base}, env, output)
                assert rc == expected, label + ': неверный exit'
                assert output.read_text() == ('mode=status\n' if expected == 0 else ''), label + ': опасный output'
                output.write_text('')
                assert route(repo, {'before': status}, dict(env, GITHUB_SHA=status_chain), output) == expected, label + ': цепочка скрыла исход'
                assert output.read_text() == ('mode=status\n' if expected == 0 else ''), label + ': цепочка выдала опасный output'
            fixture.write_text(json.dumps({'error': True}))
            output.write_text('')
            assert route(repo, {}, dict(env, GITHUB_EVENT_NAME='pull_request'), output) == 0
            assert output.read_text() == 'mode=full\n', 'PR сокращён при отказе API'
            event_path = repo / 'event.json'
            for text in ('{', '[]'):
                event_path.write_text(text)
                output.write_text('')
                child_env = dict(os.environ, **env, GITHUB_EVENT_PATH=str(event_path), GITHUB_OUTPUT=str(output))
                result = subprocess.run([sys.executable, str(Path(__file__).resolve()), '--route'],
                                        env=child_env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                assert result.returncode == 0 and output.read_text() == 'mode=full\n', 'ошибка event разрешила skip'
    actual = yaml.safe_load((ROOT / CI).read_text())
    assert not check_workflow(actual), check_workflow(actual)
    matrix_workflow = {'jobs': {
        'backend': {'name':'Бэкенд'}, 'frontend': {'name':'Фронтенд'},
        'deployment': {'name':'Развёртывание'},
        'shards': {'name':'Группа ${{ matrix.mode }} ${{ matrix.shard }}',
                   'strategy':{'matrix':{'mode':['ordinary','shifted'], 'shard':[1,2,3]}}}}}
    matrix_names = required_job_names(matrix_workflow)
    assert len(matrix_names) == 9
    matrix_run = {'id':99, 'head_sha':'a'*40, 'path':CI, 'status':'completed',
                  'conclusion':'success', 'event':'push', 'head_branch':'main'}
    matrix_jobs = [{'name':name, 'status':'completed', 'conclusion':'success'} for name in sorted(matrix_names)]
    assert proof('a'*40, matrix_workflow, [matrix_run], {99:matrix_jobs}) == 0
    assert proof('a'*40, matrix_workflow, [matrix_run], {99:matrix_jobs[:-1]}) == 2
    assert proof('a'*40, matrix_workflow, [matrix_run], {99:matrix_jobs+[matrix_jobs[0]]}) == 2
    for state in ('failure','skipped','cancelled',None):
        forged_jobs = copy.deepcopy(matrix_jobs)
        forged_jobs[0]['conclusion'] = state
        assert proof('a'*40, matrix_workflow, [matrix_run], {99:forged_jobs}) != 0
    actual_jobs = [{'name':name,'status':'completed','conclusion':'success'}
                   for name in sorted(required_job_names(actual))]
    assert proof('a'*40, actual, [matrix_run], {99:actual_jobs}) == 0
    for mode in ('ordinary','shifted'):
        name = 'Полный бэкенд — ' + mode
        assert name in {job['name'] for job in actual_jobs}
        incomplete = [job for job in actual_jobs if job['name'] != name]
        assert proof('a'*40, actual, [matrix_run], {99:incomplete}) == 2, 'потерян full baseline ' + mode
    for key in FULL_ONLY:
        forged = copy.deepcopy(actual)
        del forged['jobs'][key]['if']
        assert check_workflow(forged), 'снято условие ' + key
    for key in ('deployment', 'recovery-point'):
        forged = copy.deepcopy(actual)
        forged['jobs'][key]['needs'].remove('mirror')
        assert check_workflow(forged), 'потребитель не дождался зеркала: ' + key
    for command in ('--selftest', '--check', '--route'):
        forged = copy.deepcopy(actual)
        forged['jobs']['status-ci']['steps'] = [s for s in forged['jobs']['status-ci']['steps']
                                               if s.get('run') != 'python3 tools/status-ci.py ' + command]
        assert check_workflow(forged), 'сторож тихо снят: ' + command
    forged = copy.deepcopy(actual)
    forged['jobs']['publish']['needs'].remove('status-ci')
    assert check_workflow(forged), 'новый сторож снят с needs publish'
    print('status-ci: git-истории, CI fixtures, tri-state и обвязка проверены')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selftest', action='store_true')
    parser.add_argument('--check', action='store_true')
    parser.add_argument('--workflow', type=Path, default=ROOT / CI)
    parser.add_argument('--route', action='store_true')
    args = parser.parse_args()
    if args.selftest:
        (ROOT / '.scratch').mkdir(exist_ok=True)
        selftest()
        return 0
    if args.check:
        errors = check_workflow(yaml.safe_load(args.workflow.read_text()))
        print('\n'.join(errors) if errors else 'status-ci: обвязка цела')
        return 1 if errors else 0
    if args.route:
        try:
            event = json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_text())
            if not isinstance(event, dict):
                event = {}
        except (OSError, ValueError, KeyError):
            event = {}
        return route(ROOT, event, os.environ, os.environ['GITHUB_OUTPUT'])
    parser.error('нужен --selftest, --check или --route')


if __name__ == '__main__':
    sys.exit(main())
