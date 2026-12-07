# Aplica, en orden y una sola vez, los contratos SQL de ChemicalLab en una base PostgreSQL vacía o parcialmente
# preparada (Neon u otra). Lo invoca tools/neon-inicializar.ps1; también se puede ejecutar solo para añadir un
# contrato nuevo después de una actualización.
#
#   $env:PGHOST = 'ep-xxxx.us-east-2.aws.neon.tech'   # host DIRECTO (sin -pooler) para DDL
#   $env:PGDATABASE = 'chemicallab'; $env:PGUSER = 'chemicallab_owner'; $env:PGSSLMODE = 'require'
#   $env:PGPASSWORD = (Read-Host 'Contraseña de Neon' -MaskInput)
#   pwsh tools/neon-aplicar-sql.ps1 [-Psql 'C:/Program Files/PostgreSQL/18/bin/psql.exe'] [-Comprobar]
#
# Registra cada archivo con su SHA-256 en deploy_ledger.applied. Un archivo ya aplicado se omite; si su contenido
# cambió desde que se aplicó, se detiene: los contratos publicados no se reescriben. No guarda ni imprime secretos.
param(
    [string]$Psql = 'psql',
    [switch]$Comprobar
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
foreach ($name in 'PGHOST', 'PGDATABASE', 'PGUSER') {
    if (-not [Environment]::GetEnvironmentVariable($name)) { throw "Define $name antes de ejecutar (ver DEPLOY.md)." }
}
if (-not $env:PGPASSWORD -and -not $env:PGPASSFILE) { throw 'Define PGPASSWORD en esta sesión (Read-Host -MaskInput) o PGPASSFILE.' }
if ($env:PGHOST -match '-pooler') { throw 'Usa el host directo de Neon (sin -pooler) para aplicar contratos: PgBouncer en modo transacción no es apto para DDL.' }
if (-not $env:PGSSLMODE) { $env:PGSSLMODE = 'require' }

# Mismo orden que el despliegue local verificado (laboratorio vacío).
$security = @('security/t07b-storage.sql', 'security/t08-audit.sql')
$runtime = 'evaluation-v1', 'content-v1', 'board-v1', 'administration-v1', 'administration-v2', 'agreements-v1', 'agreements-v2',
    'subscriptions-v1', 'subscriptions-v2', 'administration-v3', 'administration-v4', 'administration-v5', 'closures-v1',
    'traces-v1', 'subscriptions-v3', 'attempts-v1' | ForEach-Object { "db/runtime/$_.sql" }

function Invoke-Psql([string[]]$Arguments) {
    $output = & $Psql -X -w -q -v ON_ERROR_STOP=1 @Arguments 2>&1
    if ($LASTEXITCODE) { throw "psql falló: $(($output | Select-Object -Last 6) -join ' | ')" }
    $output
}

Invoke-Psql @('-c', 'create schema if not exists deploy_ledger; create table if not exists deploy_ledger.applied(file text primary key, sha256 text not null, applied_at timestamptz not null default clock_timestamp())') | Out-Null
$applied = @{}
foreach ($line in (Invoke-Psql @('-At', '-F', '|', '-c', 'select file, sha256 from deploy_ledger.applied'))) {
    if ($line) { $f, $h = $line.Split('|'); $applied[$f] = $h }
}

$pending = @()
foreach ($relative in @($security + $runtime)) {
    $file = Join-Path $repo "src/main/resources/$relative"
    $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($applied.ContainsKey($relative)) {
        if ($applied[$relative] -ne $hash) { throw "$relative cambió después de aplicarse ($($applied[$relative]) → $hash). Revisa antes de continuar." }
        "Ya aplicado: $relative"
        continue
    }
    $pending += , @($relative, $file, $hash)
}
if ($Comprobar) { "Pendientes: $($pending.Count)"; $pending | ForEach-Object { "  $($_[0])" }; return }

foreach ($item in $pending) {
    $relative, $file, $hash = $item
    $arguments = if ($relative -like 'security/*') { @('--single-transaction', '-c', 'set search_path to public', '-f', $file) } else { @('-f', $file) }
    Invoke-Psql $arguments | Out-Null
    Invoke-Psql @('-c', "insert into deploy_ledger.applied(file, sha256) values ('$relative', '$hash')") | Out-Null
    "Aplicado: $relative"
}
"Contratos al día: $(@($security + $runtime).Count) archivos."
