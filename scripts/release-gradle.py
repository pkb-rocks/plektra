#!/usr/bin/env python3
"""Run one release Gradle invocation under the local coordinator, if installed."""
import fcntl
import os
from pathlib import Path
import subprocess
import sys
import time


def parallel_capacity():
    """Conservative headroom for R8, in-process Kotlin and a test fork."""
    try:
        info = Path('/proc/meminfo').read_text().split('MemAvailable:')[1].split()
        # A warm daemon already holds part of its heap. Reserving both heaps
        # again at every step serializes the whole run even with zero pressure.
        lane = Path(os.environ['PLEKTRA_RELEASE_ADMISSION']).with_suffix('.' + os.environ['PLEKTRA_RELEASE_SLOT'])
        warm = lane.exists() and time.time() - lane.stat().st_mtime < 600
        if int(info[0]) < (6 if warm else 15) * 1024**2:
            return False
        # A nonzero swap allocation alone is harmless. Check actual swap traffic.
        def swap_io():
            return [int(line.split()[1]) for line in Path('/proc/vmstat').read_text().splitlines()
                    if line.startswith(('pswpin ', 'pswpout '))]
        before = swap_io()
        pressure = Path('/proc/pressure/memory').read_text().splitlines()
        if any(float(line.split()[1].split('=')[1]) >= 0.5 for line in pressure):
            return False
        hierarchy = Path('/proc/self/cgroup').read_text().strip()
        if not hierarchy.startswith('0::/'):
            return False
        group = Path('/sys/fs/cgroup') / hierarchy[4:]
        while group != Path('/sys/fs/cgroup'):
            maximum = (group / 'memory.max').read_text().strip()
            if maximum != 'max':
                stats = dict(line.split() for line in (group / 'memory.stat').read_text().splitlines())
                occupied = sum(int(stats[k]) for k in ('anon', 'shmem', 'kernel'))
                if int(maximum) < 18 * 1024**3 or int(maximum) - occupied < (5 if warm else 13) * 1024**3:
                    return False
            group = group.parent
        time.sleep(0.1)
        return before == swap_io()
    except (OSError, ValueError, KeyError, IndexError):
        return False


def main():
    coordinator = os.environ.get('PLEKTRA_GRADLE_COORDINATOR')
    slot = os.environ['PLEKTRA_RELEASE_SLOT']
    args = [arg for arg in sys.argv[1:] if not arg.startswith('--max-workers=')]
    if coordinator:
        # Private admission lock shared by the two lanes, distinct from both slot locks.
        admission = os.open(os.environ['PLEKTRA_RELEASE_ADMISSION'], os.O_RDWR | os.O_CREAT, 0o600)
        # Reassess transient pressure instead of waiting out a whole test suite.
        while not parallel_capacity():
            try:
                fcntl.flock(admission, fcntl.LOCK_EX | fcntl.LOCK_NB)
                break
            except BlockingIOError:
                time.sleep(3)
        else:
            fcntl.flock(admission, fcntl.LOCK_SH)
        command = [coordinator, '--slot', slot]
    else:
        command = ['./gradlew', '--max-workers=2']
    heap = 6 if slot == '1' else 4
    command += [f'-Dorg.gradle.jvmargs=-Xmx{heap}g -Dfile.encoding=UTF-8 -XX:+ExitOnOutOfMemoryError',
                '-Pkotlin.compiler.execution.strategy=in-process', *args]
    if os.environ.get('PLEKTRA_REBUILD') == 'true':
        command.append('--no-build-cache')
    status = subprocess.call(command)
    if not status and coordinator:
        Path(os.environ['PLEKTRA_RELEASE_ADMISSION']).with_suffix('.' + slot).touch()
    sys.exit(status)


if __name__ == '__main__':
    main()
