"""Inicios de sesión simultáneos en un contenedor con la cuota de CPU de Render (0,1 CPU, 512 MB).

    python tools/measure-login-slow.py <jar> <fixture.dump> <output> --label <nombre> [--cpus 0.1]
        [--env CLAVE=valor ...] [--rounds 5] [--groups 2,3] [--settle 30]

Reutiliza measure-render-limits.py: el mismo contenedor ``eclipse-temurin:17-jre`` con ``--memory=512m
--memory-swap=512m --cpus=N`` y un PostgreSQL 18 sin límite que restaura el fixture ficticio y hace de Neon. Se
mide con la JVM ya arrancada: se espera a /api/health y luego ``--settle`` segundos antes de la primera petición.
Las variables son las de render.yaml (perfil prod); lo que se pasa con --env sustituye o añade. Para cada tamaño de
grupo se hacen ``--rounds`` rondas de inicios de sesión simultáneos seguidos del uso de la pizarra compartida
(measure-login-concurrent.mjs). Se guarda además cuánta CPU consumió el contenedor y cuántas veces el kernel la
estranguló (cpu.stat), y los avisos del backend sobre la auditoría y los contadores.

Quedan fuera de la medición: la latencia de red hacia Neon, el arranque en frío de su cómputo suspendido, el
reparto real de CPU de Render (no documenta si admite ráfagas) y cualquier otro inquilino de la máquina.
"""
import argparse
import base64
import importlib.util
import json
import re
import secrets
import subprocess
from pathlib import Path
from time import monotonic, sleep

TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("harness", TOOLS / "measure-render-limits.py")
harness = importlib.util.module_from_spec(spec)
spec.loader.exec_module(harness)
docker, API, DB, NETWORK = harness.docker, harness.API, harness.DB, harness.NETWORK

# render.yaml (variante «ligero-c1»); JAVA_TOOL_OPTIONS lo fija la tarea: la JVM de la medición pide 300 MB de montón.
RENDER_ENV = {
    "SPRING_PROFILES_ACTIVE": "prod",
    "JAVA_TOOL_OPTIONS": "-Xmx300m -XX:+UseSerialGC -XX:TieredStopAtLevel=1",
    "DB_POOL_MAX": "5", "DB_POOL_MIN_IDLE": "0", "DB_POOL_IDLE_TIMEOUT_MS": "120000",
    "HTTP_MAX_THREADS": "32", "API_DOCS_ENABLED": "false", "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate",
    "SPRING_JPA_SHOW_SQL": "false", "APP_DEMO_ENABLED": "false",
    # El fixture ficticio no publica acuerdos ni suscripciones: igual que en el arnés de las mediciones verdes.
    "APP_AGREEMENTS_ENABLED": "false", "APP_SUBSCRIPTIONS_MODE": "DISABLED",
    # El manejador genérico no registra la excepción de un 500: este registrador sí la nombra.
    "LOGGING_LEVEL_ORG_SPRINGFRAMEWORK_WEB_SERVLET_MVC_METHOD_ANNOTATION_EXCEPTIONHANDLEREXCEPTIONRESOLVER": "DEBUG",
}


def cpu_stat():
    values = {}
    for line in harness.cgroup("cpu.stat").splitlines():
        key, _, value = line.partition(" ")
        if value.isdigit():
            values[key] = int(value)
    return values


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("jar", type=lambda v: Path(v).resolve())
    parser.add_argument("dump", type=lambda v: Path(v).resolve())
    parser.add_argument("output", type=lambda v: Path(v).resolve())
    parser.add_argument("--label", required=True)
    parser.add_argument("--cpus", default="0.1")
    parser.add_argument("--env", action="append", default=[], metavar="CLAVE=valor")
    parser.add_argument("--rounds", type=int, default=5)
    parser.add_argument("--groups", default="2,3")
    parser.add_argument("--settle", type=int, default=30)
    parser.add_argument("--pause", type=int, default=5)
    parser.add_argument("--start-timeout", type=int, default=900)
    parser.add_argument("--pg", type=lambda v: Path(v).resolve(), default=Path("C:/Program Files/PostgreSQL/18/bin"))
    args = parser.parse_args()
    out = args.output / args.label
    out.mkdir(parents=True, exist_ok=True)
    env = dict(RENDER_ENV)
    for item in args.env:
        key, _, value = item.partition("=")
        env[key] = value

    docker("network", "create", NETWORK, check=False)
    address = harness.reset_database(args.dump)
    env["SPRING_DATASOURCE_URL"] = f"jdbc:postgresql://{DB}:5432/chemicallab_t12_runtime_test"
    env["SPRING_DATASOURCE_USERNAME"] = "t12_runtime_local"
    env["SPRING_DATASOURCE_PASSWORD"] = "fictitious"
    env["APP_JWT_SECRET"] = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    docker("rm", "-f", API, check=False)
    command = ["create", "--name", API, "--network", NETWORK, "-p", f"127.0.0.1:{harness.API_PORT}:8080",
               "--memory=512m", "--memory-swap=512m", f"--cpus={args.cpus}", "-v", f"{args.jar}:/app/app.jar:ro"]
    for key, value in env.items():
        command += ["-e", f"{key}={value}"]
    command += ["eclipse-temurin:17-jre", "java", "-jar", "/app/app.jar", "--server.port=8080"]
    docker(*command)
    result = {"label": args.label, "cpus": args.cpus, "memory": "512m (swap 0)", "jar": args.jar.name,
              "env": {k: v for k, v in env.items() if k not in ("APP_JWT_SECRET", "SPRING_DATASOURCE_PASSWORD")}}
    started = monotonic()
    docker("start", API)
    ready = None
    while monotonic() - started < args.start_timeout:
        if harness.health() == 200:
            ready = monotonic() - started
            break
        if docker("inspect", "-f", "{{.State.Running}}", API, check=False) != "true":
            break
        sleep(.5)
    result["coldStartSeconds"] = ready
    if ready is None:
        result["error"] = "El backend no llegó a responder /api/health"
        (out / "resultado.json").write_text(json.dumps(result, indent=1), encoding="utf-8")
        (out / "api.log").write_text(docker("logs", API, check=False), encoding="utf-8")
        docker("rm", "-f", API, DB, check=False)
        raise SystemExit(result["error"])
    result["cpuSecondsToReady"] = harness.cpu_usec() / 1e6
    sleep(args.settle)
    result["cpuSecondsAfterSettle"] = harness.cpu_usec() / 1e6
    before = cpu_stat()
    node = subprocess.run(["node", str(TOOLS / "measure-login-concurrent.mjs"), str(args.pg / "psql.exe"), "55600",
                           str(harness.API_PORT), str(out), str(args.rounds), args.groups, str(args.pause)],
                          capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=3600)
    after = cpu_stat()
    result["measuredPhase"] = {key: after.get(key, 0) - before.get(key, 0)
                               for key in ("usage_usec", "nr_periods", "nr_throttled", "throttled_usec")}
    (out / "cliente.log").write_text(node.stdout + node.stderr, encoding="utf-8")
    try:
        result["client"] = json.loads((out / "login-concurrente.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        result["client"] = {"error": (node.stdout + node.stderr)[-600:]}
    log = docker("logs", API, check=False)
    (out / "api.log").write_text(log, encoding="utf-8")
    result["backendLog"] = {
        "evidenceNotPersisted": len(re.findall(r"Required audit evidence not persisted", log)),
        "evidenceSamples": sorted(set(re.findall(r"exception=\S+ root=\S+ sqlState=\S+", log)))[:8],
        "limitsUnavailable": len(re.findall(r"Authentication limits unavailable", log)),
        "limitsUnavailableCauses": sorted(set(re.findall(r"Authentication limits unavailable \(([^)]*)\)", log))),
        "http500Resolver": len(re.findall(r"Resolved \[", log)),
        "resolvedSamples": sorted(set(re.findall(r"Resolved \[([^\]:]+)", log)))[:8],
        "auditSignal": len(re.findall(r"SECURITY_AUDIT_EVIDENCE_UNAVAILABLE", log)),
    }
    state = json.loads(docker("inspect", "-f", "{{json .State}}", API))
    result["oomKilled"], result["running"] = state.get("OOMKilled"), state.get("Running")
    (out / "resultado.json").write_text(json.dumps(result, indent=1), encoding="utf-8")
    docker("rm", "-f", API, DB, check=False)
    print(node.stdout.strip())
    print(json.dumps({k: v for k, v in result.items() if k not in ("client", "env")}))


if __name__ == "__main__":
    main()
