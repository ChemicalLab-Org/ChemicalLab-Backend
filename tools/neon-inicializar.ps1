# Inicialización única de la base de ChemicalLab en Neon (u otro PostgreSQL vacío) desde el equipo del operador.
# Reproduce el orden del despliegue local vacío verificado:
#   1. arranque de esquema con Hibernate (ddl-auto=update), que se detiene en el punto de migración esperado;
#   2. contratos de seguridad y runtime (tools/neon-aplicar-sql.ps1, con registro y SHA-256);
#   3. catálogo de acuerdos con los documentos privados del operador (opcional, recomendado);
#   4. primer administrador general con contraseña temporal y autoridad de plataforma.
# Después, Render arranca siempre con ddl-auto=validate.
#
# Requisitos: Java 17, psql 16+ y el JAR compilado del mismo commit que se desplegará en Render.
# Antes de ejecutar, en la misma sesión de PowerShell (nada de esto se guarda en archivos):
#   $env:PGHOST = 'ep-xxxx.us-east-2.aws.neon.tech'      # host directo, sin -pooler
#   $env:PGDATABASE = 'chemicallab'; $env:PGUSER = 'chemicallab_owner'; $env:PGSSLMODE = 'require'
#   $env:PGPASSWORD = Read-Host 'Contraseña de Neon' -MaskInput
#   $env:CL_ADMIN_USERNAME = 'AdminGeneral'
#   $env:CL_ADMIN_PASSWORD = Read-Host 'Contraseña TEMPORAL del administrador' -MaskInput
#   pwsh tools/neon-inicializar.ps1 -Jar target/chemical-lab-backend-0.0.1-SNAPSHOT.jar -DocumentosAcuerdos <carpeta>
param(
    [Parameter(Mandatory)][string]$Jar,
    [string]$DocumentosAcuerdos,
    [string]$Java = 'java',
    [string]$Psql = 'psql',
    [int]$PuertoLocal = 18700
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$jarFile = (Resolve-Path -LiteralPath $Jar).Path
foreach ($name in 'PGHOST', 'PGDATABASE', 'PGUSER', 'PGPASSWORD', 'CL_ADMIN_USERNAME', 'CL_ADMIN_PASSWORD') {
    if (-not [Environment]::GetEnvironmentVariable($name)) { throw "Define $name en esta sesión antes de ejecutar (ver DEPLOY.md)." }
}
if ($env:PGHOST -match '-pooler') { throw 'Usa el host directo de Neon (sin -pooler) para la inicialización.' }
if (-not $env:PGSSLMODE) { $env:PGSSLMODE = 'require' }
$port = if ($env:PGPORT) { $env:PGPORT } else { '5432' }
$jdbc = "jdbc:postgresql://$($env:PGHOST):$port/$($env:PGDATABASE)?sslmode=$($env:PGSSLMODE)"
$work = Join-Path ([IO.Path]::GetTempPath()) ("chemicallab-init-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$null = New-Item -ItemType Directory -Path $work
"Registros temporales en $work (sin secretos)."

function Invoke-Psql([string[]]$Arguments) {
    $output = & $Psql -X -w -q -v ON_ERROR_STOP=1 @Arguments 2>&1
    if ($LASTEXITCODE) { throw "psql falló: $(($output | Select-Object -Last 6) -join ' | ')" }
    $output
}

# El java del PATH puede ser un lanzador (javapath de Oracle) que crea la JVM como proceso hijo: se termina el árbol.
function Stop-Tree([System.Diagnostics.Process]$Process) {
    if (-not $Process.HasExited) { $Process.Kill($true); $Process.WaitForExit() }
}

function Start-Backend([string]$Stage, [string]$Ddl, [hashtable]$Extra) {
    $settings = @{
        SPRING_PROFILES_ACTIVE = 'prod'; SERVER_ADDRESS = '127.0.0.1'; PORT = [string]$PuertoLocal
        SPRING_DATASOURCE_URL = $jdbc; SPRING_DATASOURCE_USERNAME = $env:PGUSER; SPRING_DATASOURCE_PASSWORD = $env:PGPASSWORD
        SPRING_JPA_HIBERNATE_DDL_AUTO = $Ddl
        # Clave efímera solo para este proceso local; Render usa la suya.
        APP_JWT_SECRET = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
        APP_DEMO_ENABLED = 'false'
    }
    foreach ($key in $Extra.Keys) { $settings[$key] = $Extra[$key] }
    Start-Process -FilePath $Java -ArgumentList '-Xmx384m', '-jar', ('"' + $jarFile + '"') -Environment $settings -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$work/$Stage.log" -RedirectStandardError "$work/$Stage.err"
}

# 0. La base debe estar vacía o con el esquema a medio inicializar por este mismo script.
$tables = [int](Invoke-Psql @('-At', '-c', "select count(*) from information_schema.tables where table_schema='public'"))
$ledger = [int](Invoke-Psql @('-At', '-c', "select count(*) from pg_namespace where nspname='deploy_ledger'"))
if ($tables -gt 0 -and $ledger -eq 0) { throw "La base ya tiene $tables tablas y no fue preparada por este script. Usa una base vacía." }
# Marca la base como preparada por este script antes de crear nada, para poder reintentar tras una interrupción.
Invoke-Psql @('-c', 'create schema if not exists deploy_ledger') | Out-Null
$contracts = [int](Invoke-Psql @('-At', '-c', "select count(*) from information_schema.tables where table_name in ('audit_schema_version','storage_schema_version')"))

# 1. Esquema base, sin acuerdos ni suscripciones (sus contratos aún no existen). En una base vacía Hibernate crea
#    las tablas y el arranque se detiene al no encontrar los contratos de auditoría y almacenamiento: es el punto de
#    migración esperado.
if ($contracts -eq 0) {
    $schema = Start-Backend 'esquema' 'update' @{}
    if (!$schema.WaitForExit(240000)) { Stop-Tree $schema; throw 'La creación del esquema no terminó en 4 minutos.' }
    if (!(Select-String -LiteralPath "$work/esquema.log" -Pattern 'relation "(audit_schema_version|storage_schema_version)" does not exist' -Quiet)) {
        throw "El esquema inicial no alcanzó el punto de migración esperado. Revisa $work/esquema.log."
    }
    'Esquema base creado.'
}

# 2. Contratos de seguridad y runtime.
& (Join-Path $PSScriptRoot 'neon-aplicar-sql.ps1') -Psql $Psql

# 3. Catálogo de acuerdos (documentos del operador, no versionados en el repositorio).
$published = [int](Invoke-Psql @('-At', '-c', 'select count(*) from agreement_runtime.series'))
if ($DocumentosAcuerdos -and $published -eq 0) {
    & python -I (Join-Path $PSScriptRoot 'publish-local-agreements.py') $DocumentosAcuerdos $Psql
    if ($LASTEXITCODE) { throw 'No se pudo publicar el catálogo de acuerdos.' }
    'Catálogo de acuerdos publicado.'
} elseif ($published -eq 0) {
    Write-Warning 'Sin catálogo de acuerdos: los usuarios no podrán aceptar términos hasta publicarlo (-DocumentosAcuerdos).'
}

# 4. Primer administrador general (contraseña temporal; el bootstrap no sobrescribe administradores existentes).
# Mismas banderas que render.yaml: con acuerdos y suscripciones activos el arranque valida también sus contratos.
$boot = Start-Backend 'administrador' 'validate' @{
    APP_AGREEMENTS_ENABLED = 'true'; APP_SUBSCRIPTIONS_ACCESS_ENABLED = 'true'; APP_SUBSCRIPTIONS_MODE = 'DISABLED'; APP_SUBSCRIPTIONS_PAYMENTS_DISABLED = 'true'
    APP_BOOTSTRAP_ADMIN_ENABLED = 'true'; APP_BOOTSTRAP_ADMIN_USERNAME = $env:CL_ADMIN_USERNAME; APP_BOOTSTRAP_ADMIN_PASSWORD = $env:CL_ADMIN_PASSWORD
}
try {
    $up = $false
    for ($i = 0; $i -lt 180 -and -not $boot.HasExited; $i++) {
        try { if ((Invoke-RestMethod "http://127.0.0.1:$PuertoLocal/api/health" -TimeoutSec 2).status -eq 'UP') { $up = $true; break } } catch {}
        Start-Sleep -Seconds 1
    }
    if (-not $up) { throw "El backend no arrancó con ddl-auto=validate. Revisa $work/administrador.log." }
    $user = $env:CL_ADMIN_USERNAME.Replace("'", "''")
    Invoke-Psql @('-c', "insert into administration_runtime.platform_authority(account_id) select id from user_accounts where username='$user' and role='ADMINISTRADOR' on conflict do nothing") | Out-Null
} finally {
    Stop-Tree $boot
}
$state = Invoke-Psql @('-At', '-c', "select (select count(*) from user_accounts where role='ADMINISTRADOR' and temporary_password),(select count(*) from administration_runtime.platform_authority),(select count(*) from deploy_ledger.applied),(select count(*) from agreement_runtime.series)")
"Estado (administradores temporales | autoridad de plataforma | contratos | series de acuerdos): $state"
'Listo. Retira CL_ADMIN_PASSWORD de la sesión y cambia la contraseña temporal en el primer ingreso.'
Remove-Item Env:CL_ADMIN_PASSWORD -ErrorAction SilentlyContinue
