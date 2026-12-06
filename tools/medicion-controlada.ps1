# Configuración controlada para mediciones energéticas locales (criterio 20 de software verde).
#
#   pwsh tools/medicion-controlada.ps1 -Accion Registrar -Salida <archivo.json>
#   pwsh tools/medicion-controlada.ps1 -Accion Aplicar   -Salida <archivo.json> [-Brillo 30]
#   pwsh tools/medicion-controlada.ps1 -Accion Restaurar -Salida <archivo.json>
#
# Aplicar fija lo que un usuario estándar puede fijar sin privilegios y de forma reversible:
#   - plan de energía activo (se conserva el GUID registrado; no se cambia de plan entre campañas),
#   - brillo del panel interno a un valor fijo,
#   - radio Bluetooth apagada (Windows.Devices.Radios, sin administrador).
# Comprueba además alimentación por red eléctrica sin carga de batería y registra radios, adaptadores,
# periféricos presentes, estado de la GPU discreta y procesos con más CPU en una muestra de 5 s.
# No desactiva controladores ni adaptadores (exigiría administrador) ni apaga el Wi-Fi: la sesión que
# controla la medición lo usa. Su tráfico se registra por campaña para poder descartarlo.
# Restaurar devuelve brillo y Bluetooth al estado anterior guardado en el mismo JSON.
param(
    [Parameter(Mandatory)][ValidateSet('Registrar', 'Aplicar', 'Restaurar')][string]$Accion,
    [Parameter(Mandatory)][string]$Salida,
    [ValidateRange(0, 100)][int]$Brillo = 30
)
$ErrorActionPreference = 'Stop'

function Get-Radios {
    # Windows.Devices.Radios solo está proyectado en Windows PowerShell 5.1; se invoca como proceso hijo.
    $script = @'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$m = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function W($op, [Type]$t) { $k = $m.MakeGenericMethod($t).Invoke($null, @($op)); $k.Wait(-1) | Out-Null; $k.Result }
[Windows.Devices.Radios.Radio,Windows.System.Devices,ContentType=WindowsRuntime] | Out-Null
$access = W ([Windows.Devices.Radios.Radio]::RequestAccessAsync()) ([Windows.Devices.Radios.RadioAccessStatus])
$radios = W ([Windows.Devices.Radios.Radio]::GetRadiosAsync()) ([System.Collections.Generic.IReadOnlyList[Windows.Devices.Radios.Radio]])
$target = $env:CL_RADIO_TARGET
foreach ($r in $radios) {
    if ($target -and $r.Kind.ToString() -eq 'Bluetooth' -and $r.State.ToString() -ne $target) {
        $null = W ($r.SetStateAsync([Windows.Devices.Radios.RadioState]::$target)) ([Windows.Devices.Radios.RadioAccessStatus])
    }
}
$radios = W ([Windows.Devices.Radios.Radio]::GetRadiosAsync()) ([System.Collections.Generic.IReadOnlyList[Windows.Devices.Radios.Radio]])
ConvertTo-Json -Compress @{ access = "$access"; radios = @($radios | ForEach-Object { @{ kind = "$($_.Kind)"; state = "$($_.State)" } }) }
'@
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($script))
    (& powershell.exe -NoProfile -NonInteractive -EncodedCommand $encoded) | ConvertFrom-Json
}

function Set-Bluetooth([string]$State) {
    $env:CL_RADIO_TARGET = $State
    try { Get-Radios } finally { Remove-Item Env:CL_RADIO_TARGET -ErrorAction SilentlyContinue }
}

function Get-Brightness {
    $b = Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightness -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($b) { [int]$b.CurrentBrightness } else { $null }
}

function Set-Brightness([int]$Value) {
    $m = Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightnessMethods | Select-Object -First 1
    $null = Invoke-CimMethod -InputObject $m -MethodName WmiSetBrightness -Arguments @{ Timeout = [uint32]0; Brightness = [byte]$Value }
}

function Get-Gpu {
    $smi = Get-Command nvidia-smi.exe -ErrorAction SilentlyContinue
    if (!$smi) { return $null }
    $line = (& $smi.Source --query-gpu=name,pstate,power.draw,display_active --format=csv,noheader,nounits) | Select-Object -First 1
    $apps = @(& $smi.Source --query-compute-apps=pid,process_name --format=csv,noheader 2>$null | Where-Object { $_ })
    $f = $line.Split(',').Trim()
    @{ name = $f[0]; pstate = $f[1]; powerDrawW = $f[2]; displayActive = $f[3]; computeApps = $apps
       note = 'Lectura de nvidia-smi. La consulta puede despertar la GPU; no forma parte de los dominios RAPL medidos.' }
}

function Get-TopProcesses {
    $first = @{}
    Get-Process | ForEach-Object { try { $first[$_.Id] = $_.TotalProcessorTime.TotalMilliseconds } catch {} }
    Start-Sleep -Seconds 5
    $rows = foreach ($p in Get-Process) {
        try {
            if ($first.ContainsKey($p.Id)) {
                [pscustomobject]@{ name = $p.ProcessName; cpuMsIn5s = [math]::Round($p.TotalProcessorTime.TotalMilliseconds - $first[$p.Id], 1) }
            }
        } catch {}
    }
    $grouped = $rows | Group-Object name | ForEach-Object { [pscustomobject]@{ name = $_.Name; cpuMsIn5s = ($_.Group | Measure-Object cpuMsIn5s -Sum).Sum } }
    @{ totalCpuMsIn5s = [math]::Round(($grouped | Measure-Object cpuMsIn5s -Sum).Sum, 1)
       top = @($grouped | Sort-Object cpuMsIn5s -Descending | Select-Object -First 12) }
}

function Get-State {
    $scheme = (powercfg /getactivescheme) -join ' '
    $guid = [regex]::Match($scheme, '[0-9a-f]{8}-[0-9a-f-]{27}').Value
    $battery = Get-CimInstance -Namespace root/wmi -ClassName BatteryStatus -ErrorAction SilentlyContinue | Select-Object -First 1
    $charge = (Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue | Select-Object -First 1).EstimatedChargeRemaining
    @{
        capturedAt = (Get-Date).ToString('o')
        powerPlan = @{ guid = $guid; text = $scheme.Trim() }
        power = @{ acOnline = [bool]$battery.PowerOnline; charging = [bool]$battery.Charging; discharging = [bool]$battery.Discharging; chargePercent = $charge }
        brightnessPercent = Get-Brightness
        radios = Get-Radios
        adapters = @(Get-NetAdapter | ForEach-Object { @{ name = $_.Name; description = $_.InterfaceDescription; status = "$($_.Status)" } })
        wifiBytes = @(Get-NetAdapterStatistics -ErrorAction SilentlyContinue | Where-Object Name -eq 'Wi-Fi' | ForEach-Object { @{ received = $_.ReceivedBytes; sent = $_.SentBytes } })
        peripherals = @(Get-PnpDevice -PresentOnly -Class Camera, Image, AudioEndpoint, Bluetooth -ErrorAction SilentlyContinue |
            Where-Object Status -eq 'OK' | ForEach-Object { @{ class = $_.Class; name = $_.FriendlyName } })
        externalDisplays = @(Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorConnectionParams -ErrorAction SilentlyContinue |
            Where-Object { $_.VideoOutputTechnology -ne 0x80000000 -and $_.Active } | ForEach-Object { @{ instance = $_.InstanceName; technology = $_.VideoOutputTechnology } })
        gpu = Get-Gpu
        background = Get-TopProcesses
    }
}

$path = [IO.Path]::GetFullPath($Salida)
switch ($Accion) {
    'Registrar' {
        @{ action = 'Registrar'; state = Get-State } | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $path -Encoding utf8NoBOM
    }
    'Aplicar' {
        $before = Get-State
        if (!$before.power.acOnline) { throw 'La medición controlada exige alimentación por red eléctrica.' }
        if ($before.power.charging) { Write-Warning 'La batería está cargando: se registra y la campaña debe tratarlo como desviación.' }
        $null = powercfg /setactive $before.powerPlan.guid
        if ($null -ne $before.brightnessPercent) { Set-Brightness $Brillo }
        $null = Set-Bluetooth 'Off'
        $after = Get-State
        @{ action = 'Aplicar'
           policy = @{
               powerPlanGuid = $before.powerPlan.guid; brightnessPercent = $Brillo; bluetooth = 'Off'
               acOnlineRequired = $true; chargingAllowed = $false
               wifi = 'Encendido: la sesión que controla la medición lo usa. Se registra su tráfico por campaña.'
               dGpu = 'Sin carga asignada; se registra su estado. Fuera de los dominios RAPL.'
               background = 'Sin procesos propios ajenos a la medición; los del usuario se registran y la CPU ajena por ventana se mide.'
           }
           before = $before; after = $after } | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $path -Encoding utf8NoBOM
        "Aplicada: plan $($after.powerPlan.guid), brillo $($after.brightnessPercent) %, Bluetooth $((@($after.radios.radios) | Where-Object kind -eq 'Bluetooth').state)"
    }
    'Restaurar' {
        $saved = Get-Content -LiteralPath $path -Raw | ConvertFrom-Json
        if ($saved.action -ne 'Aplicar') { throw 'El archivo no contiene un estado aplicado.' }
        if ($null -ne $saved.before.brightnessPercent) { Set-Brightness ([int]$saved.before.brightnessPercent) }
        $bt = (@($saved.before.radios.radios) | Where-Object kind -eq 'Bluetooth').state
        if ($bt) { $null = Set-Bluetooth $bt }
        $restored = Get-State
        $saved | Add-Member -NotePropertyName restored -NotePropertyValue $restored -Force
        $saved | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $path -Encoding utf8NoBOM
        "Restaurado: brillo $($restored.brightnessPercent) %"
    }
}
