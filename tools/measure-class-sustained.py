"""Sustained class load with EMI/RAPL energy and per-process CPU attribution on Windows.

    python tools/measure-class-sustained.py <fixture-copy> <jar> <jdk> <pg-bin> <output>
        [--students 30] [--idle 60] [--load 300] [--heap-mib 256] [--pool 5] [--jvm "-XX:+UseSerialGC ..."]
        [--jfr] [--config controlled.json]

The fixture is a stopped, disposable copy of the prepared fictitious dossier (see docs/capacidad-local.md).
PostgreSQL runs without statement logging (closer to production than the diagnostic runners); SQL volume is
taken from pg_stat_database. A sampler reads the EMI counters, the CPU time of every process and the
memory of the JVM every ``--sample`` seconds while ``measure-class-sustained.mjs`` drives the class.
Energy attribution per process is a model: the incremental PP0 (cores) energy of the load phase is split in
proportion to each group's incremental CPU time. It is not a per-process energy measurement.
"""

import argparse
import base64
from contextlib import ExitStack, contextmanager
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
from statistics import mean
import subprocess
import threading
from time import monotonic, sleep, time

TOOLS = Path(__file__).resolve().parent
PWH_TO_J = 3.6e-9


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, TOOLS / file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


emi = load("windows_emi", "windows-emi.py")
cpu = load("process_cpu", "windows-process-cpu.py")


def run(args, *command, **options):
    return subprocess.check_output([str(c) for c in command], text=True, encoding="utf-8", errors="replace",
                                   timeout=120, creationflags=subprocess.CREATE_NO_WINDOW, **options).strip()


def psql(args, *extra):
    return run(args, args.pg / "psql.exe", "-h", "127.0.0.1", "-p", args.db_port, "-U", "t12_runtime_local",
               "-d", "chemicallab_t12_runtime_test", "-XqtA", "-v", "ON_ERROR_STOP=1", *extra)


@contextmanager
def cluster(args):
    data = args.fixture / "pgdata"
    flags = f"-h 127.0.0.1 -p {args.db_port} -c max_connections=40 -c shared_buffers=32MB"
    if args.pg_stats:
        flags += " -c shared_preload_libraries=pg_stat_statements -c pg_stat_statements.track=all"
    # pg_ctl must not inherit a pipe: the postmaster would keep it open and block the caller.
    with (args.output / "postgres-start.log").open("w") as startup:
        subprocess.run([str(args.pg / "pg_ctl.exe"), "-D", str(data), "-l", str(args.output / "postgres.log"), "-o", flags,
                        "-w", "start"], stdout=startup, stderr=subprocess.STDOUT, check=True, timeout=60,
                       creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        yield
    finally:
        run(args, args.pg / "pg_ctl.exe", "-D", data, "-m", "fast", "-w", "stop")


def database_counters(args):
    row = psql(args, "-c", "select xact_commit,xact_rollback,tup_returned,tup_fetched,tup_inserted,tup_updated,"
                           "tup_deleted,blks_read,blks_hit from pg_stat_database where datname=current_database()")
    names = ["commits", "rollbacks", "tupReturned", "tupFetched", "tupInserted", "tupUpdated", "tupDeleted",
             "blocksRead", "blocksHit"]
    return dict(zip(names, map(int, row.split("|"))))


class Sampler(threading.Thread):
    def __init__(self, meter, java_pid, pg_root, period):
        super().__init__(daemon=True)
        self.meter, self.java, self.pg_root, self.period = meter, java_pid, pg_root.lower(), period
        self.samples, self.stop = [], threading.Event()

    def take(self):
        energy = self.meter.snapshot() if self.meter else {}
        return {"epochMs": int(time() * 1000), "energy": energy, "cpu": cpu.snapshot(), "javaMemory": cpu.memory(self.java)}

    def run(self):
        start = monotonic()
        while not self.stop.is_set():
            self.samples.append(self.take())
            self.stop.wait(max(0, start + len(self.samples) * self.period - monotonic()))
        self.samples.append(self.take())

    def windows(self, node_pid):
        me = os.getpid()
        groups = {"java": lambda pid, image: pid == self.java,
                  "postgres": lambda pid, image: image.lower().startswith(self.pg_root) and image.lower().endswith("postgres.exe"),
                  "loadClient": lambda pid, image: pid == node_pid,
                  "sampler": lambda pid, image: pid == me}
        out = []
        for before, after in zip(self.samples, self.samples[1:]):
            row = {"startMs": before["epochMs"], "endMs": after["epochMs"],
                   "cpuMs": cpu.delta(before["cpu"], after["cpu"], groups), "javaMemory": after["javaMemory"]}
            if before["energy"]:
                row["counterSeconds"] = (after["energy"]["RAPL_Package0_PKG"]["driverTime100ns"] -
                                         before["energy"]["RAPL_Package0_PKG"]["driverTime100ns"]) / 1e7
                row["energyJ"] = {name: (after["energy"][name]["energyPWh"] - before["energy"][name]["energyPWh"]) * PWH_TO_J
                                  for name in after["energy"]}
            out.append(row)
        return out


def phase_summary(rows, start, end):
    inside = [r for r in rows if r["startMs"] >= start and r["endMs"] <= end]
    if not inside:
        return None
    seconds = sum(r.get("counterSeconds", (r["endMs"] - r["startMs"]) / 1000) for r in inside)
    result = {"windows": len(inside), "seconds": seconds}
    if "energyJ" in inside[0]:
        result["energyJ"] = {d: sum(r["energyJ"][d] for r in inside) for d in inside[0]["energyJ"]}
        result["averageW"] = {d: v / seconds for d, v in result["energyJ"].items()}
    keys = inside[0]["cpuMs"].keys()
    result["cpuMs"] = {k: sum(r["cpuMs"][k] for r in inside) for k in keys}
    result["cpuCoresAverage"] = {k: v / 1000 / seconds for k, v in result["cpuMs"].items() if k != "systemCapacity"}
    memories = [r["javaMemory"] for r in inside if r["javaMemory"]]
    if memories:
        result["javaWorkingSetMiB"] = {"mean": mean(m["workingSet"] for m in memories) / 2**20,
                                       "max": max(m["workingSet"] for m in memories) / 2**20,
                                       "peak": max(m["peakWorkingSet"] for m in memories) / 2**20,
                                       "privateCommitMaxMiB": max(m["privateCommit"] for m in memories) / 2**20}
    return result


def attribution(idle, busy, operations):
    """Split incremental PP0 energy of the load phase by incremental CPU time of each group (model)."""
    if not idle or not busy or "energyJ" not in busy:
        return None
    groups = ["java", "postgres", "loadClient", "sampler", "otherAttributed", "unattributed"]
    incremental_cpu = {g: busy["cpuMs"][g] - idle["cpuMs"][g] * busy["seconds"] / idle["seconds"] for g in groups}
    positive = {g: max(0.0, v) for g, v in incremental_cpu.items()}
    total = sum(positive.values())
    result = {}
    for domain in ("RAPL_Package0_PP0", "RAPL_Package0_PKG"):
        incremental = busy["energyJ"][domain] - idle["averageW"][domain] * busy["seconds"]
        result[domain] = {"incrementalJ": incremental,
                          "incrementalJPerOperation": incremental / operations if operations else None,
                          "byGroupJ": {g: incremental * positive[g] / total if total else None for g in groups}}
    result["incrementalCpuMs"] = incremental_cpu
    result["model"] = ("Energía incremental del dominio repartida según la CPU incremental de cada grupo respecto al "
                       "reposo. Supone igual energía por milisegundo de CPU en todos los procesos.")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("fixture", "jar", "jdk", "pg", "output"):
        parser.add_argument(name, type=lambda value: Path(value).resolve())
    parser.add_argument("--db-port", type=int, default=55581)
    parser.add_argument("--http-port", type=int, default=18581)
    parser.add_argument("--students", type=int, default=30)
    parser.add_argument("--idle", type=int, default=60)
    parser.add_argument("--load", type=int, default=300)
    parser.add_argument("--heap-mib", type=int, default=256)
    parser.add_argument("--pool", type=int, default=5)
    parser.add_argument("--tomcat-threads", type=int, default=0, help="0 keeps the application default")
    parser.add_argument("--jvm", default="-XX:+UseSerialGC -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=64m -Xss512k")
    parser.add_argument("--sample", type=float, default=10)
    parser.add_argument("--no-energy", action="store_true")
    parser.add_argument("--jfr", action="store_true")
    parser.add_argument("--pg-stats", action="store_true", help="pg_stat_statements on the disposable cluster")
    parser.add_argument("--config", type=lambda value: Path(value).resolve())
    args = parser.parse_args()
    if not (args.fixture / "prepared").is_file() or (args.fixture / "pgdata/postmaster.pid").exists():
        parser.error("Use a stopped, disposable copy of the prepared fixture.")
    args.output.mkdir()
    with args.jar.open("rb") as binary:
        jar_sha = hashlib.file_digest(binary, "sha256").hexdigest()
    jvm = [f"-Xms{min(64, args.heap_mib)}m", f"-Xmx{args.heap_mib}m", *args.jvm.split(), "-XX:ActiveProcessorCount=2",
           "-Xlog:gc:file=gc.log:time,uptime"]
    if args.jfr:
        jvm.append("-XX:StartFlightRecording=name=perfil,settings=profile")
    spring = ["--spring.profiles.active=dev", "--server.address=127.0.0.1", f"--server.port={args.http_port}",
              f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:{args.db_port}/chemicallab_t12_runtime_test",
              "--spring.datasource.username=t12_runtime_local", "--spring.datasource.password=fictitious",
              f"--spring.datasource.hikari.maximum-pool-size={args.pool}",
              f"--spring.datasource.hikari.minimum-idle={args.pool}",
              f"--app.jwt.secret={base64.b64encode(secrets.token_bytes(48)).decode('ascii')}",
              "--spring.jpa.hibernate.ddl-auto=validate", "--app.demo.enabled=false",
              "--app.bootstrap.admin.enabled=false", "--app.agreements.enabled=false", "--app.subscriptions.mode=DISABLED"]
    if args.tomcat_threads:
        spring.append(f"--server.tomcat.threads.max={args.tomcat_threads}")
    config = {"jarSha256": jar_sha, "jvm": jvm, "pool": args.pool, "students": args.students, "idleSeconds": args.idle,
              "loadSeconds": args.load, "sampleSeconds": args.sample, "tomcatThreads": args.tomcat_threads or "default",
              "postgres": "max_connections=40, shared_buffers=32MB, sin registro de sentencias",
              "harnessSha256": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in
                                (Path(__file__), TOOLS / "measure-class-sustained.mjs", TOOLS / "windows-process-cpu.py",
                                 TOOLS / "windows-emi.py", TOOLS / "prepare-local-class.sql")},
              "controlledConfigurationSha256": hashlib.sha256(args.config.read_bytes()).hexdigest() if args.config else None}
    (args.output / "config.json").write_text(json.dumps(config, indent=2), encoding="utf-8")
    with ExitStack() as stack:
        meter = None
        if not args.no_energy:
            paths = emi.interface_paths()
            meter = emi.Meter(paths[0])
            stack.callback(meter.close)
        stack.enter_context(cluster(args))
        if int(psql(args, "-c", "select count(*) from user_accounts where username like 'green-roster-%'")) < args.students:
            psql(args, "-f", TOOLS / "prepare-local-class.sql")
        app_log = args.output / "application.log"
        handle = stack.enter_context(app_log.open("w", encoding="utf-8"))
        started = monotonic()
        app = subprocess.Popen([str(args.jdk / "bin/java.exe"), *jvm, "-jar", str(args.jar), *spring], cwd=args.output,
                               stdout=handle, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            while "Started ChemicalLabBackendApplication" not in app_log.read_text(encoding="utf-8", errors="replace"):
                if app.poll() is not None or monotonic() - started > 180:
                    raise RuntimeError("Backend did not start")
                sleep(.25)
            startup = monotonic() - started
            sleep(3)
            if args.pg_stats:
                psql(args, "-c", "create extension if not exists pg_stat_statements")
                psql(args, "-c", "select pg_stat_statements_reset()")
            counters_before = database_counters(args)
            sampler = Sampler(meter, app.pid, str(args.pg), args.sample)
            sampler.start()
            node = subprocess.Popen(["node", str(TOOLS / "measure-class-sustained.mjs"), str(args.pg / "psql.exe"),
                                     str(args.db_port), str(args.http_port), str(args.output), str(args.students),
                                     str(args.idle), str(args.load)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    text=True, creationflags=subprocess.CREATE_NO_WINDOW)
            out, _ = node.communicate(timeout=args.idle + args.load + 900)
            sampler.stop.set()
            sampler.join()
            counters_after = database_counters(args)
            (args.output / "client.log").write_text(out, encoding="utf-8")
            rows = sampler.windows(node.pid)
            if args.pg_stats:
                top = psql(args, "-c", "select coalesce(json_agg(t),'[]') from (select calls,round(total_exec_time::numeric,1) as total_ms,"
                           "rows,shared_blks_hit,left(regexp_replace(query,'[[:space:]]+',' ','g'),300) as query from pg_stat_statements "
                           "where dbid=(select oid from pg_database where datname=current_database()) "
                           "order by total_exec_time desc limit 30) t")
                (args.output / "pg-statements.json").write_text(json.dumps(json.loads(top), indent=1, ensure_ascii=False), encoding="utf-8")
            if args.jfr:
                subprocess.run([str(args.jdk / "bin/jcmd.exe"), str(app.pid), "JFR.dump", "name=perfil",
                                f"filename={args.output / 'profile.jfr'}"], check=False, timeout=120,
                               capture_output=True, creationflags=subprocess.CREATE_NO_WINDOW)
            (args.output / "windows.json").write_text(json.dumps(rows, indent=2), encoding="utf-8")
        finally:
            app.terminate()
            app.wait(timeout=60)
    client = json.loads((args.output / "class.json").read_text(encoding="utf-8"))
    marks = client["marks"]
    idle = phase_summary(rows, marks.get("idleStart", 0), marks.get("idleEnd", 0)) if marks.get("idleEnd") else None
    busy = phase_summary(rows, marks.get("loadStart", 0), marks.get("loadEnd", 0)) if marks.get("loadEnd") else None
    operations = sum(s["ok"] for s in client["stats"].values())
    summary = {"config": config, "startupSeconds": startup, "client": {k: client[k] for k in ("marks", "summary", "stats", "operations")},
               "database": {k: counters_after[k] - counters_before[k] for k in counters_before},
               "idle": idle, "load": busy, "attribution": attribution(idle, busy, operations)}
    (args.output / "resumen.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps({k: summary[k] for k in ("startupSeconds", "client", "database")}, indent=1, ensure_ascii=False)[:6000])


if __name__ == "__main__":
    main()
