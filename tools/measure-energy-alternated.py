"""Alternated EMI/RAPL campaign: many idle/load window pairs per fresh JVM, ABBA order.

Reuses the closed-board fixture and helpers of ``measure-local-capacity.py``. Each phase starts a new
JVM with the reference (A) or change (B) JAR, logs in four fictitious teachers, warms the route and then
runs ``--blocks`` consecutive blocks. A block is an idle window followed by a paced load window of the
same nominal length. For every window the script stores the EMI counters of each RAPL domain and the CPU
time of Java, the PostgreSQL processes of the cluster, this runner and every other process (background
control). The incremental energy of a block subtracts the idle energy scaled by the counter's own time.

    python tools/measure-energy-alternated.py <fixture-copy> <reference.jar> <change.jar> <jdk> <pg-bin> <output>
        [--order A B B A A B B A] [--blocks 8] [--seconds 10] [--actors 4] [--pool 8] [--config controlled.json]
"""

import argparse
import base64
import hashlib
import importlib.util
import json
import math
from pathlib import Path
import re
import secrets
from statistics import mean, median, stdev
import subprocess
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import os
from time import monotonic, sleep

TOOLS = Path(__file__).resolve().parent


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, TOOLS / file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


capacity = load("capacity", "measure-local-capacity.py")
emi = capacity.emi
cpu = load("process_cpu", "windows-process-cpu.py")
PWH_TO_J = 3.6e-9
DOMAINS = ["RAPL_Package0_PKG", "RAPL_Package0_PP0", "RAPL_Package0_PP1", "RAPL_Package0_DRAM"]


def groups(args, java_pid):
    pg_root = str(args.pg).lower()
    me = os.getpid()
    return {
        "java": lambda pid, image: pid == java_pid,
        "postgres": lambda pid, image: image.lower().startswith(pg_root) and image.lower().endswith("postgres.exe"),
        "runner": lambda pid, image: pid == me,
    }


def metered(meter, sampler_groups, work):
    cpu_before = cpu.snapshot()
    before = meter.snapshot()
    start = monotonic()
    result = work(start)
    elapsed = monotonic() - start
    after = meter.snapshot()
    cpu_after = cpu.snapshot()
    energy = {}
    for name in DOMAINS:
        if name in after:
            energy[name] = (after[name]["energyPWh"] - before[name]["energyPWh"]) * PWH_TO_J
    seconds = (after["RAPL_Package0_PKG"]["driverTime100ns"] - before["RAPL_Package0_PKG"]["driverTime100ns"]) / 1e7
    return {"wallSeconds": elapsed, "counterSeconds": seconds, "energyJ": energy,
            "cpuMs": cpu.delta(cpu_before, cpu_after, sampler_groups), "result": result}


def warm_read(port, path, token=None, login=None):
    conn = capacity.http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    headers = {"Connection": "close"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if login:
        headers["Content-Type"] = "application/json"
    try:
        conn.request("POST" if login else "GET", path, json.dumps(login) if login else None, headers)
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


def paced_reads(args, path, tokens, expected):
    def run(start):
        readings = []

        def read(token):
            began = monotonic()
            try:
                status, body, ms = capacity.request(args.http_port, path, token)
                return status, body == expected, ms
            except (OSError, capacity.http.client.HTTPException):
                return 0, False, 1000 * (monotonic() - began)

        steps = int(args.seconds * 3)
        with ThreadPoolExecutor(max_workers=len(tokens)) as threads:
            for step in range(steps):
                sleep(max(0, start + step / 3 - monotonic()))
                readings.extend(threads.map(read, tokens))
        sleep(max(0, start + args.seconds - monotonic()))
        latencies = sorted(ms for _, _, ms in readings)
        return {"planned": steps * len(tokens), "completed": len(readings),
                "ok": sum(status == 200 and same for status, same, _ in readings),
                "medianMs": median(latencies), "p95Ms": latencies[math.ceil(.95 * len(latencies)) - 1],
                "maxMs": latencies[-1]}
    return run


def idle(args):
    def run(start):
        sleep(max(0, start + args.seconds - monotonic()))
        return None
    return run


def phase(args, label, version, jar, path, ready, secret, meter, log):
    java = args.java / "bin" / "java.exe"
    flags = ["-Xms128m", "-Xmx512m", "-XX:+UseG1GC", "-XX:ActiveProcessorCount=2"]
    spring = ["--spring.profiles.active=dev", "--server.address=127.0.0.1", f"--server.port={args.http_port}",
              f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:{args.db_port}/chemicallab_t12_runtime_test",
              "--spring.datasource.username=t12_runtime_local", "--spring.datasource.password=fictitious",
              f"--spring.datasource.hikari.minimum-idle={args.pool}", f"--spring.datasource.hikari.maximum-pool-size={args.pool}",
              "--spring.jpa.hibernate.ddl-auto=validate", "--app.demo.enabled=false",
              "--app.bootstrap.admin.enabled=false", "--app.agreements.enabled=false", "--app.subscriptions.mode=DISABLED",
              f"--app.jwt.secret={secret}"]
    java_log = args.output / f"{label}.java.log"
    result = {"phase": label, "version": version, "jvm": flags, "pool": args.pool, "blocks": []}
    with java_log.open("w", encoding="utf-8") as handle:
        app = subprocess.Popen([java, *flags, "-jar", jar, *spring], stdout=handle, stderr=subprocess.STDOUT,
                               creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            deadline = monotonic() + 120
            while "Started ChemicalLabBackendApplication" not in java_log.read_bytes().decode("utf-8", "replace"):
                if app.poll() is not None or monotonic() >= deadline:
                    raise RuntimeError(f"Startup failed: {label}")
                sleep(.5)
            tokens = []
            for name in [ready["teacherA"], *(f"green-load-teacher-{i}" for i in range(1, 4))]:
                status, response = warm_read(args.http_port, "/api/auth/login",
                                             login={"usernameOrEmail": name, "password": ready["password"]})
                assert status == 200, f"login {status}"
                tokens.append(json.loads(response)["token"])
            tokens = tokens[:args.actors]
            expected = None
            # Warm-up outside the windows: the first cold read may exceed the 2 s client timeout used later.
            # Twelve rounds keep each account below the REST quota of 120 requests per minute.
            for _ in range(12):
                for token in tokens:
                    status, body = warm_read(args.http_port, path, token)
                    assert status == 200, f"warm-up read {status}: {body[:300]!r}"
                    expected = expected or body
                    assert body == expected, "Fixture response changed"
            result["bodySha256"] = hashlib.sha256(expected).hexdigest()
            sleep(args.settle)
            sampler_groups = groups(args, app.pid)
            for block in range(args.blocks):
                quiet = metered(meter, sampler_groups, idle(args))
                offset = log.stat().st_size
                busy = metered(meter, sampler_groups, paced_reads(args, path, tokens, expected))
                with log.open("rb") as stream:
                    stream.seek(offset)
                    busy["sqlExecutions"] = len(re.findall(rb"duration: [\d.]+ ms\s+(?:execute [^:]*|statement): ",
                                                           stream.read()))
                row = {"block": block, "idle": quiet, "load": busy}
                ok = busy["result"]["ok"]
                row["incrementalJ"] = {name: busy["energyJ"][name] - quiet["energyJ"][name] *
                                       busy["counterSeconds"] / quiet["counterSeconds"] for name in busy["energyJ"]}
                row["incrementalJPerResponse"] = {name: value / ok for name, value in row["incrementalJ"].items()} if ok else None
                result["blocks"].append(row)
                print(label, version, "block", block, "ok", ok, "pkg idle/load J",
                      round(quiet["energyJ"]["RAPL_Package0_PKG"], 2), round(busy["energyJ"]["RAPL_Package0_PKG"], 2),
                      "other CPU ms", round(busy["cpuMs"]["otherAttributed"] + busy["cpuMs"]["unattributed"]), flush=True)
                (args.output / f"{label}.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
                if ok != busy["result"]["planned"]:
                    raise RuntimeError(f"Errors in {label} block {block}")
        finally:
            app.terminate()
            app.wait(timeout=30)
    return result


def summarize(phases, threshold):
    def per_version(version, keep):
        values = [b["incrementalJPerResponse"]["RAPL_Package0_PKG"] for p in phases if p["version"] == version
                  for b in p["blocks"] if keep(b)]
        return values

    def background(block):
        return block["load"]["cpuMs"]["otherAttributed"] + block["load"]["cpuMs"]["unattributed"]

    def stats(values):
        if len(values) < 2:
            return {"n": len(values)}
        s = stdev(values)
        return {"n": len(values), "mean": mean(values), "median": median(values), "stdev": s,
                "ci95HalfWidth": 1.96 * s / math.sqrt(len(values))}

    out = {}
    for name, keep in {"allBlocks": lambda b: True,
                       f"backgroundBelow{threshold}ms": lambda b: background(b) < threshold}.items():
        a, b = stats(per_version("A", keep)), stats(per_version("B", keep))
        entry = {"A": a, "B": b}
        if a.get("n", 0) >= 2 and b.get("n", 0) >= 2:
            diff = b["mean"] - a["mean"]
            half = 1.96 * math.sqrt(a["stdev"] ** 2 / a["n"] + b["stdev"] ** 2 / b["n"])
            entry["differenceBminusA"] = {"mean": diff, "ci95": [diff - half, diff + half],
                                          "relative": diff / a["mean"] if a["mean"] else None,
                                          "conclusive": (diff - half) * (diff + half) > 0}
        out[name] = entry
    pairs = []
    for i in range(len(phases) - 1):
        first, second = phases[i], phases[i + 1]
        if {first["version"], second["version"]} == {"A", "B"} and not any(first in p for p in pairs):
            a, b = (first, second) if first["version"] == "A" else (second, first)
            ma = median(x["incrementalJPerResponse"]["RAPL_Package0_PKG"] for x in a["blocks"])
            mb = median(x["incrementalJPerResponse"]["RAPL_Package0_PKG"] for x in b["blocks"])
            pairs.append((first, second, {"phases": [first["phase"], second["phase"]], "medianA": ma, "medianB": mb,
                                          "differenceBminusA": mb - ma}))
    out["adjacentPairs"] = [p[2] for p in pairs]
    out["signs"] = [("−" if p["differenceBminusA"] < 0 else "+") for p in out["adjacentPairs"]]
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("fixture", "reference", "change", "java", "pg", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--db-port", type=int, default=55529)
    parser.add_argument("--http-port", type=int, default=18529)
    parser.add_argument("--pool", type=int, default=8)
    parser.add_argument("--order", nargs="+", choices=["A", "B"], default=list("ABBAABBA"))
    parser.add_argument("--blocks", type=int, default=8)
    parser.add_argument("--seconds", type=float, default=10)
    parser.add_argument("--settle", type=float, default=5)
    parser.add_argument("--actors", type=int, choices=[1, 2, 3, 4], default=4)
    parser.add_argument("--background-threshold-ms", type=float, default=2000)
    parser.add_argument("--config", type=Path)
    args = parser.parse_args()
    for name in ("fixture", "reference", "change", "java", "pg", "output"):
        setattr(args, name, getattr(args, name).resolve())
    ready = json.loads((args.fixture / "browser" / "ready.json").read_text())
    assert (args.fixture / "prepared").is_file() and not (args.fixture / "pgdata" / "postmaster.pid").exists()
    args.output.mkdir()
    jars = {}
    for version, jar in (("A", args.reference), ("B", args.change)):
        with jar.open("rb") as binary:
            jars[version] = hashlib.file_digest(binary, "sha256").hexdigest()
    config = {"order": args.order, "blocks": args.blocks, "secondsPerWindow": args.seconds, "actors": args.actors,
              "requestsPerSecondPerActor": 3, "pool": args.pool, "jarSha256": jars,
              "harnessSha256": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in
                                (Path(__file__), TOOLS / "measure-local-capacity.py", TOOLS / "windows-emi.py",
                                 TOOLS / "windows-process-cpu.py")},
              "controlledConfiguration": str(args.config) if args.config else None,
              "controlledConfigurationSha256": hashlib.sha256(args.config.read_bytes()).hexdigest() if args.config else None}
    (args.output / "config.json").write_text(json.dumps(config, indent=2), encoding="utf-8")
    log = args.output / "postgres.log"
    phases = []
    with ExitStack() as stack:
        paths = emi.interface_paths()
        if len(paths) != 1:
            raise RuntimeError("Expected one enabled EMI interface")
        meter = emi.Meter(paths[0])
        stack.callback(meter.close)
        stack.enter_context(capacity.cluster(args, log))
        path = capacity.prepare(args)
        secret = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        counters = {}
        for version in args.order:
            counters[version] = counters.get(version, 0) + 1
            label = f"{version}{counters[version]}"
            jar = args.reference if version == "A" else args.change
            phases.append(phase(args, label, version, jar, path, ready, secret, meter, log))
    bodies = {p["bodySha256"] for p in phases}
    summary = {"config": config, "identicalResponses": len(bodies) == 1, "statistics": summarize(phases, args.background_threshold_ms)}
    (args.output / "resumen.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps(summary["statistics"], indent=2))


if __name__ == "__main__":
    main()
