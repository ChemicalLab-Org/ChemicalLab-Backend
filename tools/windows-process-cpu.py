"""Per-process CPU time on Windows without third-party packages.

Reads the same kernel accounting that backs the ``\\Process(*)\\% Processor Time`` counters:
GetProcessTimes for each process the current user can open with PROCESS_QUERY_LIMITED_INFORMATION
and GetSystemTimes for the whole machine. Processes that cannot be opened are not lost: their CPU
remains inside the system-wide busy time and is reported as ``unattributed``.

    python tools/windows-process-cpu.py 5      # prints the busiest processes over 5 seconds
"""

import ctypes as ct
import ctypes.wintypes as wt
import json
import os
import sys
from time import monotonic, sleep

kernel = ct.WinDLL("kernel32", use_last_error=True)
psapi = ct.WinDLL("psapi", use_last_error=True)
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000


class FILETIME(ct.Structure):
    _fields_ = [("low", wt.DWORD), ("high", wt.DWORD)]

    def value(self):
        return (self.high << 32) | self.low


def system_times():
    """Return (busy, total) CPU time in 100 ns units summed over all logical processors."""
    idle, kernel_time, user = FILETIME(), FILETIME(), FILETIME()
    if not kernel.GetSystemTimes(ct.byref(idle), ct.byref(kernel_time), ct.byref(user)):
        raise ct.WinError(ct.get_last_error())
    total = kernel_time.value() + user.value()  # kernel time includes idle time
    return total - idle.value(), total


def pids():
    size = 4096
    while True:
        array = (wt.DWORD * size)()
        returned = wt.DWORD()
        if not psapi.EnumProcesses(array, ct.sizeof(array), ct.byref(returned)):
            raise ct.WinError(ct.get_last_error())
        count = returned.value // ct.sizeof(wt.DWORD)
        if count < size:
            return [array[i] for i in range(count) if array[i]]
        size *= 2


def process_times(pid):
    handle = kernel.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return None
    try:
        created, ended, kernel_time, user = FILETIME(), FILETIME(), FILETIME(), FILETIME()
        if not kernel.GetProcessTimes(handle, ct.byref(created), ct.byref(ended), ct.byref(kernel_time), ct.byref(user)):
            return None
        buffer = ct.create_unicode_buffer(1024)
        length = wt.DWORD(len(buffer))
        name = buffer.value if kernel.QueryFullProcessImageNameW(handle, 0, buffer, ct.byref(length)) else ""
        return {"created": created.value(), "cpu": kernel_time.value() + user.value(), "image": name}
    finally:
        kernel.CloseHandle(handle)


class PROCESS_MEMORY_COUNTERS(ct.Structure):
    _fields_ = [("cb", wt.DWORD), ("PageFaultCount", wt.DWORD), ("PeakWorkingSetSize", ct.c_size_t),
                ("WorkingSetSize", ct.c_size_t), ("QuotaPeakPagedPoolUsage", ct.c_size_t),
                ("QuotaPagedPoolUsage", ct.c_size_t), ("QuotaPeakNonPagedPoolUsage", ct.c_size_t),
                ("QuotaNonPagedPoolUsage", ct.c_size_t), ("PagefileUsage", ct.c_size_t),
                ("PeakPagefileUsage", ct.c_size_t)]


def memory(pid):
    """Working set, peak working set and committed private bytes of a process, in bytes."""
    handle = kernel.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return None
    try:
        counters = PROCESS_MEMORY_COUNTERS()
        counters.cb = ct.sizeof(counters)
        if not psapi.GetProcessMemoryInfo(handle, ct.byref(counters), counters.cb):
            return None
        return {"workingSet": counters.WorkingSetSize, "peakWorkingSet": counters.PeakWorkingSetSize,
                "privateCommit": counters.PagefileUsage, "peakPrivateCommit": counters.PeakPagefileUsage}
    finally:
        kernel.CloseHandle(handle)


def snapshot():
    busy, total = system_times()
    processes = {}
    for pid in pids():
        reading = process_times(pid)
        if reading:
            processes[pid] = reading
    return {"busy": busy, "total": total, "processes": processes, "at": monotonic()}


def delta(before, after, groups):
    """CPU milliseconds per group between two snapshots.

    ``groups`` maps a label to a predicate over (pid, image). A process belongs to the first group whose
    predicate matches. A process is compared only with the same pid and creation time; processes that
    start inside the interval count from zero.
    """
    result = {label: 0.0 for label in groups}
    result["otherAttributed"] = 0.0
    for pid, now in after["processes"].items():
        then = before["processes"].get(pid)
        start = then["cpu"] if then and then["created"] == now["created"] else 0
        used = max(0, now["cpu"] - start) / 1e4
        label = next((name for name, test in groups.items() if test(pid, now["image"])), "otherAttributed")
        result[label] += used
    busy = (after["busy"] - before["busy"]) / 1e4
    result["systemBusy"] = busy
    result["unattributed"] = max(0.0, busy - sum(v for k, v in result.items() if k not in ("systemBusy",)))
    result["systemCapacity"] = (after["total"] - before["total"]) / 1e4
    return result


def main():
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 5
    first = snapshot()
    sleep(seconds)
    second = snapshot()
    rows = []
    for pid, now in second["processes"].items():
        then = first["processes"].get(pid)
        if then and then["created"] == now["created"]:
            rows.append((now["cpu"] - then["cpu"]) / 1e4)
            rows[-1] = (rows[-1], os.path.basename(now["image"]), pid)
    rows.sort(reverse=True)
    busy = (second["busy"] - first["busy"]) / 1e4
    print(json.dumps({"seconds": seconds, "systemBusyMs": busy,
                      "top": [{"cpuMs": round(ms, 1), "image": image, "pid": pid} for ms, image, pid in rows[:15]]},
                     indent=2))


if __name__ == "__main__":
    main()
