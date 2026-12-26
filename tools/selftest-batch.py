#!/usr/bin/env python3
"""Ограниченный запуск полных самопроверок подделок.

add <manifest> <script> <label> <expected>: поставить подготовленную копию.
run <manifest> <child-variable>: два процесса, все исходы, отдельные TMPDIR.
Manifest и копии принадлежат вызывающему; runner удаляет только эти копии.
"""
import concurrent.futures
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import threading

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
        if any(text in output for text in job.get('reject', [])):
            return 'окружение копии сломано: ' + output[-3000:]
        if job['expected'] not in output:
            return 'нет ожидаемой причины: ' + job['expected'] + '\n' + output[-3000:]
        if '✓' not in output:
            return 'нет ни одного пройденного случая: окружение копии не подтверждено'
        return None


def main():
    mode, manifest, *args = sys.argv[1:]
    path = Path(manifest)
    if mode == 'add':
        script, label, expected, *reject = args
        with path.open('a') as f:
            f.write(json.dumps(dict(script=script, label=label, expected=expected, reject=reject)) + '\n')
        return 0
    if mode != 'run':
        raise ValueError('неизвестный режим')
    jobs = [json.loads(line) for line in path.read_text().splitlines()]
    if not jobs or len({j['script'] for j in jobs}) != len(jobs):
        raise ValueError('пустой набор или повтор копии')
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    failed = False
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            futures = [pool.submit(probe, job, args[0]) for job in jobs]
            for job, future in zip(jobs, futures):
                try:
                    error = future.result()
                except Exception as exc:
                    error = str(exc)
                failed |= error is not None
                print(('  ✗ ' if error else '  ✓ ') + 'ВОЗВРАТ ДЕФЕКТА, ' + job['label'] +
                      (': ' + error if error else ': ' + job['expected']))
    finally:
        for job in jobs:
            Path(job['script']).unlink(missing_ok=True)
    return 1 if failed or STOP.is_set() else 0


def selftest():
    import time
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
            good = "printf '✓ healthy\\nexpected refusal\\n'; exit 1\n"
            r = run_jobs([job(good), job(good)])
            assert r.returncode == 0, r.stdout + r.stderr
            # Успех подделки, соседняя причина и сломанное окружение — разные отказы.
            r = run_jobs([job("printf '✓ healthy\\nexpected refusal\\n'; exit 0\n"),
                          job("printf '✓ healthy\\nwrong refusal\\n'; exit 1\n"),
                          job(good, reject=['healthy']),
                          dict(script='/nonexistent/batch-proof.sh', label='missing', expected='expected refusal')])
            assert r.returncode == 1 and r.stdout.count('  ✗ ') == 4, r.stdout
            assert 'ПРОШЛА' in r.stdout and 'нет ожидаемой причины' in r.stdout
            assert not any(p.exists() for p in copies)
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
            p.terminate()
            p.communicate(timeout=5)
            assert p.returncode != 0 and not Path(j['script']).exists()
            # Убитый процесс может кратко оставаться zombie до reaping init.
            state = subprocess.run(['ps', '-o', 'stat=', '-p', str(child)],
                                   capture_output=True, text=True).stdout.strip()
            assert not state or state.startswith('Z'), state
            print('✓ batch: все исходы, точные причины, исключение, отмена и cleanup')
        finally:
            for p in copies:
                p.unlink(missing_ok=True)


if __name__ == '__main__':
    sys.exit(selftest() if sys.argv[1:] == ['--selftest'] else main())
