#!/usr/bin/env python3
"""Ограниченное foreground-наблюдение независимых полных SHA через head-green.sh.

python3 tools/ci-watch.py --timeout 60 <SHA> [<SHA> ...]
python3 tools/ci-watch.py --selftest

Перед вызовом обновите phase-state. Только чтение: нет push, rerun или merge.
0 — все зелёные; 1 — есть красная; 2 — неизвестно/таймаут/отмена/нет доступа.
Выводятся только смены состояний и итог по полным SHA, без сырых ответов gh.
Все дочерние процессы прекращаются до возврата, включая отмену оператором.
"""
import argparse
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parent.parent
LABELS = {0: 'зелёная', 1: 'красная', 2: 'ответа нет (идёт/отменён/нет прогонов или доступа)'}


def stop(process):
    # Лидер мог уже выйти: его потомки всё ещё принадлежат нашей группе.
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait()
    # Дать ОС доставить сигнал и собрать осиротевших потомков до возврата.
    until = time.monotonic() + .5
    while time.monotonic() < until:
        try:
            os.killpg(process.pid, 0)
        except ProcessLookupError:
            break
        except PermissionError:
            # Sandbox может запретить проверку группы уже собранного лидера.
            time.sleep(.05)
            break
        time.sleep(.01)


def probe_batch(heads, deadline, command=None, env=None):
    """Одна пачка; группы процессов нужны, чтобы отмена не оставляла gh жить."""
    command = command or ['bash', str(ROOT / 'tools/head-green.sh')]
    processes = {}
    spawned = []
    result = {}
    try:
        for sha in heads:
            if time.monotonic() >= deadline:
                result[sha] = 2
                continue
            try:
                processes[sha] = subprocess.Popen(command + [sha], cwd=ROOT, env=env,
                                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                                  start_new_session=True)
                spawned.append(processes[sha])
            except OSError:
                result[sha] = 2
        while processes and time.monotonic() < deadline:
            for sha, process in list(processes.items()):
                code = process.poll()
                if code is not None:
                    result[sha] = code if code in (0, 1, 2) else 2
                    stop(process)
                    spawned.remove(process)
                    del processes[sha]
            if processes:
                time.sleep(min(.05, max(0, deadline - time.monotonic())))
        result.update({sha: 2 for sha in processes})
        return result
    finally:
        for process in spawned:
            stop(process)


def notify(message):
    print(message, flush=True)


def watch(heads, timeout, interval, probe=probe_batch, emit=notify, clock=time.monotonic, sleep=time.sleep):
    deadline = clock() + timeout
    previous = {}
    delay = interval
    try:
        while True:
            current = probe(heads, deadline)
            for sha in heads:
                code = current.get(sha, 2)
                if previous.get(sha) != code:
                    emit(sha + ' — ' + LABELS[code])
            previous = current
            if all(current.get(sha) in (0, 1) for sha in heads):
                return 1 if any(current[sha] == 1 for sha in heads) else 0
            remaining = deadline - clock()
            if remaining <= 0:
                emit('Наблюдение завершено: таймаут; неизвестные головы остаются без вердикта')
                return 2
            sleep(min(delay, remaining))
            delay = min(delay * 2, 30)
    except KeyboardInterrupt:
        emit('Наблюдение отменено: ответа нет; ожидание завершено')
        return 2


def selftest():
    import tempfile
    a, b = 'a' * 40, 'b' * 40
    with tempfile.TemporaryDirectory() as directory:
        source = Path(directory) / 'runs.tsv'
        env = dict(os.environ, HEAD_GREEN_RUNS=str(source))
        env.pop('HEAD_GREEN_SHA', None)
        for body, expected in (
                ('completed\tCI\tsuccess\taaaaaaa\tgreen\n', 0),
                ('completed\tCI\tfailure\taaaaaaa\tred\n', 1),
                ('completed\tCI\tcancelled\taaaaaaa\tcancelled\n', 2),
                ('completed\tCI\tsuccess\taaaaaaa\tgreen\nin_progress\tCI\t\taaaaaaa\tpending\n', 2),
                ('', 2)):
            source.write_text(body)
            result = probe_batch([a, b], time.monotonic() + 3, env=env)
            assert result == {a: expected, b: 2}, 'классификация head-green подменена'
        assert probe_batch([a], time.monotonic() + 1, command=['/nonexistent']) == {a: 2}
        # Отмена настоящего CLI должна завершить ход кодом неизвестности.
        source.write_text('in_progress\tCI\t\taaaaaaa\tpending\n')
        process = subprocess.Popen([sys.executable, __file__, '--timeout', '20', a],
                                   env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            time.sleep(.2)
            process.terminate()
            output, _ = process.communicate(timeout=3)
            assert process.returncode == 2 and 'отменено' in output, 'отмена CLI не обработана'
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()
        # Завершившийся лидер не освобождает нас от уборки его потомков.
        pidfile = Path(directory) / 'descendant.pid'
        code = ("import subprocess,sys; p=subprocess.Popen([sys.executable,'-c',"
                "'import time; time.sleep(20)']); open(sys.argv[1],'w').write(str(p.pid))")
        pid = None
        try:
            assert probe_batch([a], time.monotonic() + 3,
                               command=[sys.executable, '-c', code, str(pidfile)]) == {a: 0}
            pid = int(pidfile.read_text())
            try:
                os.kill(pid, 0)
                # На Linux orphan может остаться zombie до сборки init;
                # это уже завершённый процесс, который ничего не исполняет.
                stat = Path('/proc') / str(pid) / 'stat'
                dead = stat.exists() and stat.read_text().split(') ', 1)[1].startswith('Z ')
            except ProcessLookupError:
                dead = True
            assert dead, 'потомок завершившегося лидера жив после probe_batch'
        finally:
            if pid is not None:
                try:
                    os.kill(pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
        # Уведомление читается из обычного pipe до остановки наблюдателя.
        import select
        process = subprocess.Popen([sys.executable, __file__, '--timeout', '20', a],
                                   env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            ready, _, _ = select.select([process.stdout], [], [], 2)
            assert ready and process.poll() is None, 'переход CI буферизован в pipe'
            assert a in process.stdout.readline(), 'pipe не получил полный SHA'
        finally:
            process.terminate()
            process.communicate(timeout=3)
        started = time.monotonic()
        assert probe_batch([a], started + .1, command=[sys.executable, '-c', 'import time; time.sleep(20)']) == {a: 2}
        assert time.monotonic() - started < 2, 'таймаут не ограничил дочерний процесс'
    now = [0.]
    calls, messages, delays = [], [], []
    def probe(heads, deadline):
        calls.append(tuple(heads))
        return {a: 0, b: 2 if len(calls) < 4 else 0}
    def sleep(seconds):
        delays.append(seconds)
        now[0] += seconds
    assert watch([a, b], 30, 1, probe, messages.append, lambda: now[0], sleep) == 0
    assert delays == [1, 2, 4] and len(messages) == 3 and all(c == (a, b) for c in calls)
    assert watch([a, b], 0, 1, lambda *_: {a: 1, b: 2}, messages.append) == 2
    assert watch([a, b], 1, 1, lambda *_: {a: 0, b: 1}, messages.append) == 1
    def cancel(*_):
        raise KeyboardInterrupt
    assert watch([a], 1, 1, cancel, messages.append) == 2
    print('ci-watch: самопроверка пройдена (head-green, пачка, backoff, таймаут, отмена)')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selftest', action='store_true')
    parser.add_argument('--timeout', type=float, default=60)
    parser.add_argument('--interval', type=float, default=2)
    parser.add_argument('heads', nargs='*')
    args = parser.parse_args()
    if args.selftest:
        selftest()
        return 0
    if not (0 < args.timeout <= 3600 and 0 < args.interval <= 30):
        parser.error('timeout: (0,3600], interval: (0,30]')
    if not (1 <= len(args.heads) <= 16) or any(not re.fullmatch('[0-9a-f]{40}', s) for s in args.heads):
        parser.error('нужно от 1 до 16 полных SHA, без имён ветвей')
    def cancel(signum, frame):
        raise KeyboardInterrupt
    previous = signal.signal(signal.SIGTERM, cancel)
    try:
        return watch(list(dict.fromkeys(args.heads)), args.timeout, args.interval)
    finally:
        signal.signal(signal.SIGTERM, previous)


if __name__ == '__main__':
    sys.exit(main())
