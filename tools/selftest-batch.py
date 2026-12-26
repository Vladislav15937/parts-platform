#!/usr/bin/env python3
"""Ограниченный запуск полных самопроверок подделок.

add <manifest> <script> <label> <expected>: поставить подготовленную копию.
run <manifest> <child-variable>: два процесса, все исходы, отдельные TMPDIR.
verify <manifest>: отдельный gate полного пакета, одноразовое свидетельство.
check-parent <script>: обязательность исполняемых run и verify в родителе.
cleanup <manifest>: удалить только копии, перечисленные вызывающим.
Manifest и копии принадлежат вызывающему; runner удаляет только эти копии.
"""
import concurrent.futures
import json
import hashlib
import os
import re
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import threading
import time

ACTIVE = set()
LOCK = threading.Lock()
STOP = threading.Event()


def stop(signum, frame):
    STOP.set()
    with LOCK:
        for p in ACTIVE:
            try:
                os.killpg(p.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass


def probe(job, variable):
    with tempfile.TemporaryDirectory(prefix='selftest-child-') as tmp:
        env = dict(os.environ, TMPDIR=tmp)
        env[variable] = 'yes'
        with open(Path(tmp) / 'output.log', 'w+') as log:
            with LOCK:
                if STOP.is_set():
                    return 'отмена'
                p = subprocess.Popen(['bash', job['script'], '--selftest'],
                                     env=env, stdout=log, stderr=log,
                                     start_new_session=True)
                ACTIVE.add(p)
            try:
                try:
                    rc = p.wait(timeout=600)
                except subprocess.TimeoutExpired:
                    return 'таймаут 600 с: результат не получен'
            finally:
                # Потомок, переживший shell, не должен пережить самопроверку.
                with LOCK:
                    ACTIVE.discard(p)
                    try:
                        os.killpg(p.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                p.wait()
            log.seek(0)
            output = log.read()
        if STOP.is_set() or rc < 0:
            return 'процесс отменён или завершён сигналом'
        if rc == 0:
            return 'подделка ПРОШЛА самопроверку'
        if rc != 1:
            return 'неполный исход дочерней самопроверки: код ' + str(rc)
        if any(text in output for text in job.get('reject', [])):
            return 'окружение копии сломано: ' + output[-3000:]
        if job['expected'] not in output:
            return 'нет ожидаемой причины: ' + job['expected'] + '\n' + output[-3000:]
        if job.get('completion') and job['completion'] not in output:
            return 'дочерний набор не дошёл до полного итога'
        if '✓' not in output:
            return 'нет ни одного пройденного случая: окружение копии не подтверждено'
        return None


def execute(job, variable):
    # Идентификатор возвращает завершившийся worker, а не ожидающий список.
    try:
        error = probe(job, variable)
    except Exception as exc:
        error = str(exc)
    return dict(script=job['script'], label=job['label'], expected=job['expected'], error=error)


def main():
    mode, manifest, *args = sys.argv[1:]
    path = Path(manifest)
    if mode == 'check-parent':
        source = path.read_text()
        for action in ['run', 'verify']:
            if not re.search(r'^ +(if )?python3 tools/selftest-batch\.py ' + action + r' ', source, re.M):
                print('  ✗ ПОЛНЫЙ ПАКЕТ: обязательный вызов ' + action + ' отсутствует', file=sys.stderr)
                return 1
        return 0
    if mode == 'add':
        script, label, expected, *reject = args
        with path.open('a') as f:
            f.write(json.dumps(dict(script=script, label=label, expected=expected, reject=reject,
                                    completion='Самопроверка не прошла')) + '\n')
        return 0
    if mode == 'cleanup':
        if path.exists():
            for line in path.read_text().splitlines():
                Path(json.loads(line)['script']).unlink(missing_ok=True)
        return 0
    raw = path.read_bytes()
    jobs = [json.loads(line) for line in raw.splitlines()]
    receipt = path.with_suffix('.complete.json')
    digest = hashlib.sha256(raw).hexdigest()
    if mode == 'verify':
        try:
            if not jobs or len({j['script'] for j in jobs}) != len(jobs):
                raise ValueError('пустой пакет или повтор идентичности')
            if args and len(jobs) != int(args[0]):
                raise ValueError('неполный обязательный состав пакета')
            evidence = json.loads(receipt.read_text())
            expected = dict(digest=digest, completed=[j['script'] for j in jobs])
            if evidence != expected or any(Path(j['script']).exists() for j in jobs):
                raise ValueError('не все дочерние самопроверки завершены')
            return 0
        except (OSError, ValueError) as exc:
            print('  ✗ ПОЛНЫЙ ПАКЕТ НЕ ВЫПОЛНЕН: ' + str(exc), file=sys.stderr)
            return 1
        finally:
            for job in jobs:
                Path(job['script']).unlink(missing_ok=True)
            receipt.unlink(missing_ok=True)
    if mode != 'run':
        raise ValueError('неизвестный режим')
    receipt.unlink(missing_ok=True)
    if not jobs or len({j['script'] for j in jobs}) != len(jobs):
        raise ValueError('пустой набор или повтор копии')
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    parent = os.getppid()
    finished = threading.Event()
    def watch_parent():
        while not finished.wait(.05):
            if os.getppid() != parent:
                stop(None, None)
                return
    watcher = threading.Thread(target=watch_parent, daemon=True)
    watcher.start()
    failed = False
    completed = []
    observed = []
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            futures = [pool.submit(execute, job, args[0]) for job in jobs]
            for future in futures:
                try:
                    result = future.result()
                except Exception as exc:
                    failed = True
                    print('  ✗ worker не вернул результат: ' + str(exc))
                    continue
                observed.append(result['script'])
                error = result['error']
                failed |= error is not None
                if error is None:
                    completed.append(result['script'])
                print(('  ✗ ' if error else '  ✓ ') + 'ВОЗВРАТ ДЕФЕКТА, ' + result['label'] +
                      (': ' + error if error else ': ' + result['expected']))
        if sorted(completed) != sorted(j['script'] for j in jobs):
            failed = True
            print('  ✗ ПОЛНЫЙ ПАКЕТ: фактический состав завершённых workers не совпал с манифестом')
        if not failed and not STOP.is_set():
            pending = receipt.with_suffix('.pending')
            pending.write_text(json.dumps(dict(digest=digest, completed=completed)))
            pending.replace(receipt)
    finally:
        finished.set()
        watcher.join()
        for script in set([job['script'] for job in jobs] + observed):
            Path(script).unlink(missing_ok=True)
    return 1 if failed or STOP.is_set() else 0


def selftest():
    import uuid
    scratch = Path(__file__).resolve().parents[1] / '.scratch'
    scratch.mkdir(exist_ok=True)
    prefix = 'batch-proof-' + uuid.uuid4().hex
    copies = []
    with tempfile.TemporaryDirectory() as tmp:
        manifest = Path(tmp) / 'jobs.jsonl'
        def script(body):
            p = scratch / (prefix + '-' + str(len(copies)) + '.sh')
            p.write_text(body)
            copies.append(p)
            return str(p)
        def run_jobs(jobs):
            manifest.write_text(''.join(json.dumps(j) + '\n' for j in jobs))
            return subprocess.run([sys.executable, __file__, 'run', str(manifest),
                                   'BATCH_SELFTEST_CHILD'], capture_output=True, text=True)
        def job(body, expected='expected refusal', reject=()):
            return dict(script=script(body), label=str(len(copies)), expected=expected,
                        reject=list(reject))
        try:
            # Отдельный сторож родительских gate: снять run и verify вместе нельзя.
            root = Path(__file__).resolve().parents[1]
            for source in ['ops/deploy.sh', 'tools/mirror-images.sh']:
                text = (root / source).read_text()
                for removed in [(), ('run',), ('verify',), ('run', 'verify')]:
                    mutant = text
                    for action in removed:
                        mutant = re.sub(r'^ +(if )?python3 tools/selftest-batch\.py ' + action + r' .*$',
                                        '        : # removed', mutant, flags=re.M)
                    candidate = Path(script(mutant))
                    r = subprocess.run([sys.executable, __file__, 'check-parent', str(candidate)],
                                       capture_output=True, text=True)
                    assert r.returncode == (1 if removed else 0), (source, removed, r.stderr)
                    candidate.unlink()
            good = "printf '✓ healthy\\nexpected refusal\\n'; exit 1\n"
            r = run_jobs([job(good), job(good)])
            assert r.returncode == 0, r.stdout + r.stderr
            def verify():
                return subprocess.run([sys.executable, __file__, 'verify', str(manifest)],
                                      capture_output=True, text=True)
            assert verify().returncode == 0
            assert verify().returncode == 1, 'повтор старого свидетельства принят'
            skipped = [job(good)]
            manifest.write_text(json.dumps(skipped[0]) + '\n')
            assert verify().returncode == 1, 'пропущенный run принят'
            assert not Path(skipped[0]['script']).exists()
            partial = job(good)
            partial['completion'] = 'Самопроверка не прошла'
            r = run_jobs([partial])
            assert r.returncode == 1 and 'не дошёл до полного итога' in r.stdout
            full = job(good.replace('exit 1', "printf 'Самопроверка не прошла\\n'; exit 1"))
            full['completion'] = 'Самопроверка не прошла'
            assert run_jobs([full]).returncode == 0
            assert verify().returncode == 0
            reserved = [job("printf '✓ healthy\\nexpected refusal\\n'; exit " + str(rc) + "\n")
                        for rc in [124, 125, 126, 127, 130, 137, 143]]
            r = run_jobs(reserved)
            assert r.returncode == 1 and r.stdout.count('  ✗ ВОЗВРАТ ДЕФЕКТА, ') == len(reserved), r.stdout
            r = run_jobs([job("printf '✓ healthy\\nexpected refusal\\n'; bash -c 'kill -TERM $$'\n")])
            assert r.returncode == 1 and verify().returncode == 1

            # Успех подделки, соседняя причина и сломанное окружение — разные отказы.
            r = run_jobs([job("printf '✓ healthy\\nexpected refusal\\n'; exit 0\n"),
                          job("printf '✓ healthy\\nwrong refusal\\n'; exit 1\n"),
                          job(good, reject=['healthy']),
                          dict(script='/nonexistent/batch-proof.sh', label='missing', expected='expected refusal')])
            assert r.returncode == 1 and r.stdout.count('  ✗ ВОЗВРАТ ДЕФЕКТА, ') == 4, r.stdout
            assert 'ПРОШЛА' in r.stdout and 'нет ожидаемой причины' in r.stdout
            assert not any(p.exists() for p in copies)
            # При неизменном манифесте портим только выдачу заданий workers.
            # Счётчик done живёт в настоящих scripts, receipt обязан согласиться с ним.
            original = Path(__file__).read_text()
            submission = 'futures = [pool.submit(execute, job, args[0]) for job in jobs]'
            assert submission in original
            fixture_log = Path(tmp) / 'actual-done'
            for variant in ['live', 'missing', 'duplicate', 'extra', 'failed', 'exception']:
                fixture_log.write_text('')
                body = "printf 'done\\n' >> " + __import__('shlex').quote(str(fixture_log)) + "; " + good
                fixtures = [job(body), job(body)]
                extra = script(body)
                manifest.write_text(''.join(json.dumps(j) + '\n' for j in fixtures))
                program = original
                if variant == 'missing':
                    program = program.replace(submission, submission.replace('in jobs]', 'in jobs[:1]]'), 1)
                elif variant == 'duplicate':
                    program = program.replace(submission, submission.replace('in jobs]', 'in jobs + jobs[:1]]'), 1)
                elif variant == 'extra':
                    program = program.replace(submission, submission.replace('in jobs]',
                        'in jobs + [dict(jobs[0], script=' + repr(extra) + ')]]'), 1)
                elif variant == 'failed':
                    program = program.replace('error = probe(job, variable)',
                        "error = probe(dict(job, expected='missing cause'), variable)", 1)
                elif variant == 'exception':
                    program = program.replace('error = probe(job, variable)',
                        "raise RuntimeError('worker failed')", 1)
                runner = Path(script(program))
                result = subprocess.run([sys.executable, str(runner), 'run', str(manifest),
                                         'BATCH_SELFTEST_CHILD'], capture_output=True, text=True)
                checked = subprocess.run([sys.executable, __file__, 'verify', str(manifest)],
                                         capture_output=True, text=True)
                expected_done = dict(live=2, missing=1, duplicate=3, extra=3, failed=2, exception=0)[variant]
                assert len(fixture_log.read_text().splitlines()) == expected_done, variant
                assert result.returncode == checked.returncode == (0 if variant == 'live' else 1), (
                    variant, result.stdout, result.stderr, checked.stderr)
                if variant != 'live':
                    reason = {'failed': 'missing cause', 'exception': 'worker failed'}.get(
                        variant, 'фактический состав завершённых workers')
                    assert reason in result.stdout, (variant, result.stdout, result.stderr)
                assert not any(Path(j['script']).exists() for j in fixtures)
                if variant == 'extra':
                    assert not Path(extra).exists(), 'лишний реально выполненный job не убран'
                runner.unlink()
                Path(extra).unlink(missing_ok=True)
            # Исполняется настоящий runtime-финал родителей, не его regex-модель.
            for source, count, marker in [
                    ('ops/deploy.sh', 21, '    # Зелёный итог достижим'),
                    ('tools/mirror-images.sh', 4, '    # Последний код selftest')]:
                text = (root / source).read_text()
                start = text.index('        python3 tools/selftest-batch.py run ', text.index('selftest() {'))
                end = text.index('        batch_pid=""', start) + len('        batch_pid=""')
                launch = text[start:end]
                start = text.index(marker, end)
                final = text[start:text.index('\n}\n', start)]
                verify_start = final.index('        if python3 tools/selftest-batch.py verify ')
                verify_end = final.index('\n        fi', verify_start) + len('\n        fi')
                verify_block = final[verify_start:verify_end]
                outer_start = final.index('    if [ -n ' )
                outer_end = final.index('\n    fi', verify_end) + len('\n    fi')
                whole_block = final[outer_start:outer_end]
                if source.startswith('ops/'):
                    cleanup_start = text.index('    dir=$(mktemp -d)', text.index('selftest() {'))
                    cleanup_start = text.index('\n', cleanup_start) + 1
                    cleanup_end = text.index('    trap deploy_selftest_cleanup ', cleanup_start)
                    cleanup_end = text.index('\n', cleanup_end)
                else:
                    cleanup_start = text.index('    FAKES=""', text.index('selftest() {'))
                    cleanup_end = text.index('    trap mirror_selftest_cleanup EXIT', cleanup_start)
                    cleanup_end += len('    trap mirror_selftest_cleanup EXIT')
                cleanup = text[cleanup_start:cleanup_end]
                for variant in ['live', 'false-run', 'false-verify', 'false-whole-batch']:
                    batchdir = Path(tmp) / ('runtime-' + str(len(copies)))
                    batchdir.mkdir()
                    fixtures = [job(good) for _ in range(count)]
                    (batchdir / 'mutants.jsonl').write_text(''.join(json.dumps(j) + '\n' for j in fixtures))
                    launch_case = launch
                    final_case = final
                    if variant in ['false-run', 'false-whole-batch']:
                        launch_case = 'if false; then\n' + launch_case + '\nfi'
                    if variant == 'false-verify':
                        final_case = final_case.replace(verify_block, 'if false; then\n' + verify_block + '\nfi', 1)
                    if variant == 'false-whole-batch':
                        final_case = final_case.replace(whole_block, 'if false; then\n' + whole_block + '\nfi', 1)
                    import shlex
                    body = ('unset DEPLOY_SELFTEST_FAKE MIRROR_SELFTEST_CHILD\n'
                            'dir=' + shlex.quote(str(batchdir)) + '\ntmp="$dir"\n'
                            'green() { :; }\nred() { :; }\n'
                            'finish() {\nlocal bad=0 batch_status=1 batch_pid=""\n' +
                            cleanup + '\n' + launch_case + '\n' + final_case + '\n}\nfinish\n')
                    gate = Path(script(body))
                    result = subprocess.run(['bash', str(gate)], capture_output=True, text=True)
                    assert result.returncode == (0 if variant == 'live' else 1), (
                        source, variant, result.stdout, result.stderr)
                    assert not batchdir.exists(), (source, variant, 'родительский TMPDIR остался')
                    assert not any(Path(j['script']).exists() for j in fixtures), (source, variant, 'копии остались')
                    gate.unlink()
            pidfile = Path(tmp) / 'pid'
            j = job('sleep 60 &\necho $! > "' + str(pidfile) + '"\nwait\n')
            manifest.write_text(json.dumps(j) + '\n')
            p = subprocess.Popen([sys.executable, __file__, 'run', str(manifest),
                                  'BATCH_SELFTEST_CHILD'], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            deadline = time.monotonic() + 5
            while not pidfile.exists() and time.monotonic() < deadline:
                time.sleep(.01)
            assert pidfile.exists(), 'дочерний процесс не стартовал'
            child = int(pidfile.read_text())
            p.send_signal(signal.SIGINT)
            p.communicate(timeout=5)
            assert p.returncode != 0 and not Path(j['script']).exists()
            # Убитый процесс может кратко оставаться zombie до reaping init.
            state = subprocess.run(['ps', '-o', 'stat=', '-p', str(child)],
                                   capture_output=True, text=True).stdout.strip()
            assert not state or state.startswith('Z'), state
            # Отдельный случай: сигнал получает Bash-родитель, а не runner.
            pidfile.unlink()
            runnerpid = Path(tmp) / 'runner-pid'
            j = job('sleep 60 &\necho $! > "' + str(pidfile) + '"\nwait\n')
            manifest.write_text(json.dumps(j) + '\n')
            parent = subprocess.Popen(['bash', '-c',
                '"$1" "$2" run "$3" BATCH_SELFTEST_CHILD &\necho $! > "$4"\nwait',
                'parent-proof', sys.executable, str(Path(__file__).resolve()),
                str(manifest), str(runnerpid)], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            deadline = time.monotonic() + 5
            while not pidfile.exists() and time.monotonic() < deadline:
                time.sleep(.01)
            assert pidfile.exists(), 'дочерний процесс родителя не стартовал'
            child = int(pidfile.read_text())
            parent.terminate()
            parent.communicate(timeout=5)
            assert parent.returncode != 0 and not Path(j['script']).exists()
            for pid in [child, int(runnerpid.read_text())]:
                state = subprocess.run(['ps', '-o', 'stat=', '-p', str(pid)],
                                       capture_output=True, text=True).stdout.strip()
                assert not state or state.startswith('Z'), 'осиротевший процесс: ' + state
            print('✓ batch: strict rc1, полный итог, обязательные gates, receipt, отмена parent/runner и cleanup')
        finally:
            for p in copies:
                p.unlink(missing_ok=True)


if __name__ == '__main__':
    sys.exit(selftest() if sys.argv[1:] == ['--selftest'] else main())
