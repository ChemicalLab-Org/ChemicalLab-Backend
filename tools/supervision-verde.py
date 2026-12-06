"""Supervisión periódica y ligera del ChemicalLab desplegado (software verde, criterios 32 y 44).

Una ejecución hace, como máximo, 1 + N peticiones públicas a /api/health y termina; no deja procesos ni
tareas en segundo plano. Sirve también para despertar el servicio gratuito de Render antes de una clase.

    python tools/supervision-verde.py https://chemicallab-api.onrender.com --registro supervision.jsonl
    python tools/supervision-verde.py https://chemicallab-api.onrender.com --solo-despertar

Registra en JSON Lines: fecha, si el servicio estaba dormido (primera respuesta > 10 s), segundos hasta la
primera respuesta 200, latencias en caliente y bytes. /api/health es una sonda de vida pública: no consulta la base,
por lo que despertar el backend no reactiva Neon. Con --sci-config agrega la intensidad
de carbono por clase de docs/sci-chemicallab.md recalculada con los parámetros vigentes y marcada como
ESTIMACIÓN. Solo usa la biblioteca estándar de Python 3.10+.
"""

import argparse
import json
import statistics
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path


def get(url, timeout):
    request = urllib.request.Request(url, headers={"User-Agent": "chemicallab-supervision/1", "Accept": "application/json"})
    started = time.monotonic()
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            body = response.read()
            return response.status, body, time.monotonic() - started
    except urllib.error.HTTPError as error:
        return error.code, error.read(), time.monotonic() - started
    except (urllib.error.URLError, TimeoutError, OSError):
        return 0, b"", time.monotonic() - started


def wake(base, limit):
    """Una petición con plazo largo; si falla rápido (502/503 durante el arranque), reintenta cada 5 s."""
    started = time.monotonic()
    attempts = 0
    while time.monotonic() - started < limit:
        attempts += 1
        status, body, _ = get(f"{base}/api/health", timeout=max(5, limit - (time.monotonic() - started)))
        if status == 200:
            return time.monotonic() - started, attempts, body
        time.sleep(5)
    return None, attempts, b""


def sci(config_path, record):
    config = json.loads(Path(config_path).read_text(encoding="utf-8"))
    energy = sum(config["energiaKWhPorClase"].values())
    intensity = config["intensidadGCO2ePorKWh"]
    embodied = config.get("incorporadasGCO2ePorClase", 0.0)
    return {"tipo": "ESTIMACIÓN (ver docs/sci-chemicallab.md)", "unidadFuncional": config["unidadFuncional"],
            "energiaKWhPorClase": energy, "intensidadGCO2ePorKWh": intensity,
            "sciGCO2ePorClase": energy * intensity + embodied, "variablesFaltantes": config.get("variablesFaltantes", [])}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("base", help="Origen https del backend, sin /api")
    parser.add_argument("--registro", type=Path, help="Archivo JSON Lines al que se agrega una línea")
    parser.add_argument("--muestras", type=int, default=5, help="Lecturas en caliente tras despertar (0–10)")
    parser.add_argument("--limite", type=int, default=240, help="Segundos máximos para despertar")
    parser.add_argument("--solo-despertar", action="store_true")
    parser.add_argument("--sci-config", type=Path)
    args = parser.parse_args()
    base = args.base.rstrip("/")
    if not base.startswith(("https://", "http://127.0.0.1", "http://localhost")):
        parser.error("Usa el origen https del servicio.")
    samples = max(0, min(10, args.muestras))
    first, attempts, body = wake(base, args.limite)
    if args.solo_despertar:
        print("Servicio despierto en %.1f s" % first if first is not None else "El servicio no respondió a tiempo")
        return 0 if first is not None else 1
    record = {"fecha": datetime.now(timezone.utc).isoformat(timespec="seconds"), "servicio": base,
              "primeraRespuestaS": first, "intentos": attempts, "estabaDormido": first is not None and first > 10}
    if first is not None:
        record["estado"] = json.loads(body or b"{}").get("status")
        latencies, sizes = [], []
        for _ in range(samples):
            time.sleep(1)
            status, payload, seconds = get(f"{base}/api/health", timeout=10)
            if status == 200:
                latencies.append(seconds * 1000)
                sizes.append(len(payload))
        if latencies:
            record.update({"lecturas": len(latencies), "medianaMs": statistics.median(latencies),
                           "maximoMs": max(latencies), "bytesRespuesta": statistics.median(sizes)})
    if args.sci_config:
        record["sci"] = sci(args.sci_config, record)
    line = json.dumps(record, ensure_ascii=False)
    print(line)
    if args.registro:
        with args.registro.open("a", encoding="utf-8") as handle:
            handle.write(line + "\n")
    return 0 if first is not None else 1


if __name__ == "__main__":
    sys.exit(main())
