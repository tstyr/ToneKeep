"""Measure fresh-process first paint and idle resource use in an isolated empty profile.

The OS file cache is deliberately not cleared; this is not a reboot/cold-cache claim.
No UI automation or system settings changes. --quit targets only this temporary profile.
"""
import argparse
import ctypes
from ctypes import wintypes
import json
import os
import pathlib
import statistics
import subprocess
import tempfile
import time

kernel = ctypes.WinDLL('kernel32', use_last_error=True)
psapi = ctypes.WinDLL('psapi', use_last_error=True)


class Memory(ctypes.Structure):
    _fields_ = [('cb', wintypes.DWORD), ('PageFaultCount', wintypes.DWORD)] + [(name, ctypes.c_size_t) for name in
               ('PeakWorkingSetSize', 'WorkingSetSize', 'QuotaPeakPagedPoolUsage', 'QuotaPagedPoolUsage',
                'QuotaPeakNonPagedPoolUsage', 'QuotaNonPagedPoolUsage', 'PagefileUsage', 'PeakPagefileUsage', 'PrivateUsage')]


kernel.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
psapi.GetProcessMemoryInfo.argtypes = [wintypes.HANDLE, ctypes.POINTER(Memory), wintypes.DWORD]


def cpu(handle):
    times = [wintypes.FILETIME() for _ in range(4)]
    if not kernel.GetProcessTimes(handle, *[ctypes.byref(t) for t in times]):
        raise ctypes.WinError(ctypes.get_last_error())
    return sum((t.dwHighDateTime << 32) | t.dwLowDateTime for t in times[2:]) / 10_000_000


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--exe', required=True, type=pathlib.Path)
    parser.add_argument('--samples', type=int, default=5)
    parser.add_argument('--report', type=pathlib.Path, default=pathlib.Path('windows/out/performance.json'))
    parser.add_argument('--tools', type=pathlib.Path, default=pathlib.Path('windows/runtime'))
    args = parser.parse_args()
    executable = args.exe.resolve()
    rows = []
    for index in range(args.samples):
        with tempfile.TemporaryDirectory(prefix='ToneKeep-perf-') as temporary:
            directory = pathlib.Path(temporary)
            env = os.environ.copy()
            env.update(TONEKEEP_DATA_DIR=str(directory / 'profile'), TONEKEEP_STARTUP_REPORT=str(directory / 'first-paint.json'), TONEKEEP_TOOLS=str(args.tools.resolve()))
            startup = subprocess.STARTUPINFO()
            startup.dwFlags |= subprocess.STARTF_USESHOWWINDOW
            startup.wShowWindow = 4  # SW_SHOWNOACTIVATE: visible first paint, no focus stealing.
            start = time.perf_counter()
            process = subprocess.Popen([str(executable)], env=env, startupinfo=startup)
            try:
                report = directory / 'first-paint.json'
                while not report.exists():
                    if process.poll() is not None:
                        raise RuntimeError('Application exited before first paint')
                    if time.perf_counter() - start > 15:
                        raise RuntimeError('First paint timed out')
                    time.sleep(.005)
                first_paint_ms = (time.perf_counter() - start) * 1000
                detail = json.loads(report.read_text())
                time.sleep(2)
                before = cpu(process._handle)
                idle_start = time.perf_counter()
                time.sleep(3)
                wall = time.perf_counter() - idle_start
                idle_cpu = (cpu(process._handle) - before) / wall * 100
                memory = Memory()
                memory.cb = ctypes.sizeof(memory)
                if not psapi.GetProcessMemoryInfo(process._handle, ctypes.byref(memory), memory.cb):
                    raise ctypes.WinError(ctypes.get_last_error())
                row = dict(first_paint_ms=round(first_paint_ms, 2), idle_cpu_one_core_percent=round(idle_cpu, 4),
                           idle_cpu_total_percent=round(idle_cpu / os.cpu_count(), 4),
                           working_set_mb=round(memory.WorkingSetSize / 2**20, 2), private_commit_mb=round(memory.PrivateUsage / 2**20, 2), **detail)
                rows.append(row)
                print(f'Sample {index + 1}: {row}', flush=True)
            finally:
                subprocess.run([str(executable), '--quit'], env=env, timeout=10, check=True)
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.terminate()
                    process.wait(timeout=5)
                    raise
    output = dict(condition='Fresh process, isolated empty profile, OS cache not cleared, no UI automation attached',
                  logical_cpus=os.cpu_count(), samples=rows, median_first_paint_ms=statistics.median(r['first_paint_ms'] for r in rows),
                  executable_bytes=executable.stat().st_size)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(output, indent=2) + '\n')


if __name__ == '__main__':
    main()
