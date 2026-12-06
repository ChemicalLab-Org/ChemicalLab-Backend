"""Cold start, memory and class load of the backend inside a Render-like container limit.

    python tools/measure-render-limits.py <jar> <fixture.dump> <output> --variants ligero,minimo [--cpus 1 0.1]
        [--class-load 120] [--students 30]

Render's free web service offers 0.1 CPU and 512 MB RAM (https://render.com/docs/free). This harness
reproduces the limit with Docker (cgroup v2): the backend container runs ``eclipse-temurin:17-jre`` (same base
as the Dockerfile) with ``--memory=512m --memory-swap=512m`` and the requested ``--cpus``. A second container
with PostgreSQL 18 (no limit, it stands in for Neon) restores a disposable fictitious fixture for every run.
Measured per run: time from ``docker start`` to the first HTTP 200 of /api/health, container CPU time to that
point (cgroup cpu.stat), memory.current samples and memory.peak, OOM kills, and optionally the sustained class
load of ``measure-class-sustained.mjs``. Image pulls, Render scheduling and network latency are outside the
measurement. Ports are bound to 127.0.0.1 only.
"""

import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import subprocess
import threading
from time import monotonic, sleep, time

TOOLS = Path(__file__).resolve().parent
NETWORK = "cl-render-test"
DB = "cl-render-db"
API = "cl-render-api"
DB_PORT, API_PORT = 55600, 18600

COMMON = "-Xss512k -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:+UseSerialGC"
VARIANTS = {
    # JVM ergonomics only: in a 512 MB container the default maximum heap is 25 % (128 MB).
    "defecto": {"java": "", "spring": []},
    "ligero": {"java": f"{COMMON} -XX:MaxRAMPercentage=50",
               "spring": ["--spring.datasource.hikari.maximum-pool-size=5", "--spring.datasource.hikari.minimum-idle=0",
                          "--spring.datasource.hikari.idle-timeout=120000", "--server.tomcat.threads.max=32",
                          "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"]},
    "ligero-c1": {"java": f"{COMMON} -XX:MaxRAMPercentage=50 -XX:TieredStopAtLevel=1",
                  "spring": ["--spring.datasource.hikari.maximum-pool-size=5", "--spring.datasource.hikari.minimum-idle=0",
                             "--spring.datasource.hikari.idle-timeout=120000", "--server.tomcat.threads.max=32",
                             "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"]},
    "minimo": {"java": f"{COMMON} -Xmx96m",
               "spring": ["--spring.datasource.hikari.maximum-pool-size=4", "--spring.datasource.hikari.minimum-idle=0",
                          "--spring.datasource.hikari.idle-timeout=120000", "--server.tomcat.threads.max=24",
                          "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"]},
    "minimo-c1": {"java": f"{COMMON} -Xmx96m -XX:TieredStopAtLevel=1",
                  "spring": ["--spring.datasource.hikari.maximum-pool-size=4", "--spring.datasource.hikari.minimum-idle=0",
                             "--spring.datasource.hikari.idle-timeout=120000", "--server.tomcat.threads.max=24",
                             "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"]},
    "minimo-64": {"java": f"{COMMON} -Xmx64m",
                  "spring": ["--spring.datasource.hikari.maximum-pool-size=4", "--spring.datasource.hikari.minimum-idle=0",
                             "--spring.datasource.hikari.idle-timeout=120000", "--server.tomcat.threads.max=24",
                             "--springdoc.api-docs.enabled=false", "--springdoc.swagger-ui.enabled=false"]},
}


def docker(*args, check=True, timeout=600):
    result = subprocess.run(["docker", *map(str, args)], capture_output=True, text=True, encoding="utf-8",
                            errors="replace", timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"docker {' '.join(map(str, args[:3]))}: {result.stderr.strip()[:400]}")
    return result.stdout.strip()


def cgroup(name):
    value = docker("exec", API, "cat", f"/sys/fs/cgroup/{name}", check=False)
    return value


def cpu_usec():
    for line in cgroup("cpu.stat").splitlines():
        if line.startswith("usage_usec"):
            return int(line.split()[1])
    return None


def health():
    conn = http.client.HTTPConnection("127.0.0.1", API_PORT, timeout=2)
    try:
        conn.request("GET", "/api/health")
        return conn.getresponse().status
    except OSError:
        return 0
    finally:
        conn.close()


def login_probe(count, timeout=120):
    """Inicios de sesión secuenciales de alumnos ficticios distintos (el límite por identificador es 10 cada 15 min)."""
    results = []
    for index in range(1, count + 1):
        body = json.dumps({"usernameOrEmail": f"green-roster-{index}", "password": "FictitiousRuntime-2026!"})
        conn = http.client.HTTPConnection("127.0.0.1", API_PORT, timeout=timeout)
        started = monotonic()
        try:
            conn.request("POST", "/api/auth/login", body, {"Content-Type": "application/json"})
            response = conn.getresponse()
            payload = response.read()
            code = None
            try:
                code = json.loads(payload).get("code")
            except ValueError:
                pass
            results.append({"status": response.status, "code": code, "seconds": round(monotonic() - started, 3)})
        except OSError as error:
            results.append({"status": 0, "code": type(error).__name__, "seconds": round(monotonic() - started, 3)})
        finally:
            conn.close()
    return results


def reset_database(dump):
    docker("rm", "-f", DB, check=False)
    docker("run", "-d", "--name", DB, "--network", NETWORK, "-p", f"127.0.0.1:{DB_PORT}:5432",
           "-e", "POSTGRES_USER=t12_runtime_local", "-e", "POSTGRES_DB=chemicallab_t12_runtime_test",
           "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "postgres:18", "-c", "max_connections=40", "-c", "shared_buffers=32MB")
    for _ in range(120):
        if docker("exec", DB, "pg_isready", "-U", "t12_runtime_local", check=False).endswith("accepting connections"):
            break
        sleep(.5)
    sleep(2)
    docker("cp", dump, f"{DB}:/tmp/fixture.dump")
    docker("exec", DB, "pg_restore", "-U", "t12_runtime_local", "-d", "chemicallab_t12_runtime_test", "--no-owner",
           "--exit-on-error", "/tmp/fixture.dump", timeout=600)
    # Connections published to the host reach PostgreSQL on its address in the Docker network.
    return docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", DB)


class MemorySampler(threading.Thread):
    def __init__(self):
        super().__init__(daemon=True)
        self.samples, self.stop = [], threading.Event()

    def run(self):
        while not self.stop.is_set():
            value = cgroup("memory.current")
            if value.isdigit():
                self.samples.append((int(time() * 1000), int(value)))
            self.stop.wait(2)


def run_variant(args, name, cpus, out):
    spec = VARIANTS[name]
    address = reset_database(args.dump)
    secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    docker("rm", "-f", API, check=False)
    command = ["create", "--name", API, "--network", NETWORK, "-p", f"127.0.0.1:{API_PORT}:8080",
               "--memory=512m", "--memory-swap=512m", f"--cpus={cpus}",
               "-v", f"{args.jar}:/app/app.jar:ro", "-e", f"JAVA_TOOL_OPTIONS={spec['java']}",
               "eclipse-temurin:17-jre", "java", "-jar", "/app/app.jar", "--spring.profiles.active=dev",
               "--server.port=8080", f"--spring.datasource.url=jdbc:postgresql://{DB}:5432/chemicallab_t12_runtime_test",
               "--spring.datasource.username=t12_runtime_local", "--spring.datasource.password=fictitious",
               f"--app.jwt.secret={secret}", "--spring.jpa.hibernate.ddl-auto=validate", "--app.demo.enabled=false",
               "--app.bootstrap.admin.enabled=false", "--app.agreements.enabled=false", "--app.subscriptions.mode=DISABLED",
               # El manejador genérico de la API no registra la excepción de un 500: este registrador sí la nombra.
               "--logging.level.org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver=DEBUG",
               *spec["spring"]]
    docker(*command)
    result = {"variant": name, "cpus": cpus, "memoryLimit": "512m (swap 0)", "javaToolOptions": spec["java"],
              "spring": spec["spring"]}
    started = monotonic()
    docker("start", API)
    sampler = MemorySampler()
    sampler.start()
    ready = None
    while monotonic() - started < args.start_timeout:
        if health() == 200:
            ready = monotonic() - started
            break
        if docker("inspect", "-f", "{{.State.Running}}", API, check=False) != "true":
            break
        sleep(.5)
    result["coldStartSeconds"] = ready
    result["cpuSecondsToReady"] = (cpu_usec() or 0) / 1e6 if ready else None
    result["memoryAtReadyMiB"] = int(cgroup("memory.current") or 0) / 2**20 if ready else None
    if ready and args.login_probe:
        cpu_before = cpu_usec()
        result["loginProbe"] = login_probe(args.login_probe)
        result["loginProbeCpuSeconds"] = ((cpu_usec() or 0) - (cpu_before or 0)) / 1e6
    if ready and args.class_load:
        sleep(3)
        env = dict(os.environ, CL_EXPECTED_DB_ADDR=address)
        client_dir = out / f"{name}-cpu{cpus}"
        client_dir.mkdir(exist_ok=True)
        cpu_before = cpu_usec()
        node = subprocess.run(["node", str(TOOLS / "measure-class-sustained.mjs"), str(args.pg / "psql.exe"), str(DB_PORT),
                               str(API_PORT), str(client_dir), str(args.students), str(args.class_idle), str(args.class_load)],
                              capture_output=True, text=True, env=env, timeout=args.class_idle + args.class_load + 1200)
        cpu_after = cpu_usec()
        (client_dir / "client.log").write_text(node.stdout + node.stderr, encoding="utf-8")
        try:
            client = json.loads((client_dir / "class.json").read_text(encoding="utf-8"))
            result["classLoad"] = {"summary": client["summary"], "stats": client["stats"], "operations": client["operations"],
                                   "marks": client["marks"]}
        except (OSError, ValueError):
            result["classLoad"] = {"error": (node.stdout + node.stderr)[-600:]}
        result["classCpuSeconds"] = ((cpu_after or 0) - (cpu_before or 0)) / 1e6
    sampler.stop.set()
    sampler.join()
    result["memoryPeakMiB"] = int(cgroup("memory.peak") or 0) / 2**20 if docker("inspect", "-f", "{{.State.Running}}", API, check=False) == "true" else None
    result["memoryMaxSampledMiB"] = max((v for _, v in sampler.samples), default=0) / 2**20
    events = cgroup("memory.events")
    result["memoryEvents"] = dict(line.split() for line in events.splitlines() if line) if events else None
    state = json.loads(docker("inspect", "-f", "{{json .State}}", API))
    result["oomKilled"] = state.get("OOMKilled")
    result["running"] = state.get("Running")
    result["exitCode"] = state.get("ExitCode")
    (out / f"{name}-cpu{cpus}.log").write_text(docker("logs", API, check=False), encoding="utf-8")
    result["memorySamples"] = sampler.samples
    docker("rm", "-f", API, check=False)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=lambda v: Path(v).resolve())
    parser.add_argument("dump", type=lambda v: Path(v).resolve())
    parser.add_argument("output", type=lambda v: Path(v).resolve())
    parser.add_argument("--variants", default="defecto,ligero,ligero-c1,minimo")
    parser.add_argument("--cpus", nargs="+", default=["1"])
    parser.add_argument("--class-load", type=int, default=0, help="seconds of class load after start (0 = none)")
    parser.add_argument("--class-idle", type=int, default=20)
    parser.add_argument("--students", type=int, default=30)
    parser.add_argument("--start-timeout", type=int, default=900)
    parser.add_argument("--login-probe", type=int, default=0, help="inicios de sesión secuenciales tras el arranque")
    parser.add_argument("--pg", type=lambda v: Path(v).resolve(), default=Path("C:/Program Files/PostgreSQL/18/bin"))
    args = parser.parse_args()
    args.output.mkdir(exist_ok=True)
    with args.jar.open("rb") as binary:
        jar_sha = hashlib.file_digest(binary, "sha256").hexdigest()
    docker("network", "create", NETWORK, check=False)
    results = []
    summary_path = args.output / "resultados.json"
    if summary_path.exists():
        results = json.loads(summary_path.read_text(encoding="utf-8"))["runs"]
    try:
        for cpus in args.cpus:
            for name in args.variants.split(","):
                print("run", name, "cpus", cpus, flush=True)
                row = run_variant(args, name, cpus, args.output)
                results.append(row)
                print({k: v for k, v in row.items() if k not in ("memorySamples", "classLoad", "spring")}, flush=True)
                if "classLoad" in row and "stats" in row["classLoad"]:
                    print({k: (v["count"], v["ok"], round(v["p95Ms"] or 0), round(v["maxMs"] or 0)) for k, v in row["classLoad"]["stats"].items()}, flush=True)
                summary_path.write_text(json.dumps({"jarSha256": jar_sha, "harnessSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                                                    "runs": results}, indent=1), encoding="utf-8")
    finally:
        docker("rm", "-f", API, DB, check=False)


if __name__ == "__main__":
    main()
