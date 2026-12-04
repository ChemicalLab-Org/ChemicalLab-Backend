"""Publish the supplied local documents without copying their text into the repository."""
import argparse
import csv
import io
import re
import subprocess
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("documents", type=Path)
parser.add_argument("psql", type=Path)
parser.add_argument("--version", type=int, default=1)
parser.add_argument("--terms-renewal", type=int, default=1)
options = parser.parse_args()

document_specs = (
    ("terminos-de-uso", "TERMS", options.terms_renewal),
    ("aviso-de-privacidad", "NOTICE", 1),
    ("informacion-y-autorizaciones-familiares", "NOTICE", 1),
    ("condiciones-institucionales", "INSTITUTIONAL", 1),
)
data = io.StringIO(newline="")
writer = csv.writer(data, lineterminator="\n")
for slug, kind, renewal in document_specs:
    source = (options.documents / f"{slug}.md").read_text(encoding="utf8")
    title, separator, content = source.partition("\n")
    content = content.strip()
    if not separator or not title.startswith("# ") or len(content) < 250 or re.search(
        r"(?im)^\s*[*#_]*\s*(borrador|pendientes? de publicaci[oó]n)|\{\{[A-Z_]+\}\}|aviso de ensayo|t[eé]rminos de ensayo",
        source,
    ):
        parser.error(f"Completa el contenido de {slug} antes de publicar.")
    writer.writerow((slug, kind, options.version, renewal, title[2:], content))

statement = """BEGIN;
SET LOCAL client_encoding='UTF8';
CREATE TEMP TABLE local_text(code text, kind text, version integer, renewal integer, title text, body text);
COPY local_text FROM STDIN WITH (FORMAT CSV);
""" + data.getvalue() + """\\.
LOCK TABLE agreement_runtime.series, agreement_runtime.school_contract_template IN SHARE ROW EXCLUSIVE MODE;
DO $$ BEGIN
  IF EXISTS (
    SELECT 1 FROM local_text p JOIN agreement_runtime.series s ON s.code=p.code AND s.institution_id IS NULL
    JOIN agreement_runtime.versions v ON v.series_id=s.id AND v.version=p.version
    WHERE (v.title,v.body,v.renewal) IS DISTINCT FROM (p.title,p.body,p.renewal)
  ) OR EXISTS (
    SELECT 1 FROM local_text p JOIN agreement_runtime.school_contract_template c ON c.version=p.version
    WHERE p.kind='INSTITUTIONAL' AND c.body<>p.body
  ) THEN
    RAISE EXCEPTION 'La versión ya está publicada con otros datos';
  END IF;
END $$;
INSERT INTO agreement_runtime.series(code,kind,authority,required,public_read)
SELECT code,kind,'SELF',kind='TERMS',true FROM local_text WHERE kind<>'INSTITUTIONAL'
ON CONFLICT DO NOTHING;
INSERT INTO agreement_runtime.versions(series_id,version,renewal,title,body,change_summary)
SELECT s.id,p.version,p.renewal,p.title,p.body,'Publicación del catálogo local'
FROM local_text p JOIN agreement_runtime.series s ON s.code=p.code AND s.institution_id IS NULL
WHERE NOT EXISTS (SELECT 1 FROM agreement_runtime.versions v WHERE v.series_id=s.id AND v.version=p.version);
INSERT INTO agreement_runtime.school_contract_template(version,body,body_sha256)
SELECT version,body,encode(sha256(convert_to(body,'UTF8')),'hex') FROM local_text WHERE kind='INSTITUTIONAL'
ON CONFLICT DO NOTHING;
COMMIT;
"""
result = subprocess.run(
    [str(options.psql), "-X", "-q", "-v", "ON_ERROR_STOP=1"],
    input=statement.encode("utf8"), capture_output=True, check=False,
)
if result.returncode:
    raise SystemExit("PostgreSQL rechazó la publicación. Comprueba la conexión, la migración y la secuencia de versiones.")
print(f"Catálogo local publicado o ya vigente. Versión {options.version}.")
