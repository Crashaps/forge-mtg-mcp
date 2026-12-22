param(
    [string] $Install = $env:FORGE_INSTALL,
    [string] $Bundle = (Join-Path $PSScriptRoot '..\build\solo-observer\build.json'),
    [string] $ObserverDir,
    [string] $BackupRoot = (Join-Path $PSScriptRoot '..\..\porting-plans\solo-observer-backups'),
    [switch] $Uninstall
)

$ErrorActionPreference = 'Stop'
if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Use PowerShell 7 to install the solo observer.' }
if ([string]::IsNullOrWhiteSpace($Install)) { throw 'Pass -Install or set FORGE_INSTALL.' }
$selected = (Resolve-Path -LiteralPath $Install).Path
$app = Join-Path $selected 'app'
$cfg = Join-Path $app 'NeoForge.cfg'
$neoJar = Join-Path $app 'neo.jar'
if (-not (Test-Path -LiteralPath $cfg -PathType Leaf) -or -not (Test-Path -LiteralPath $neoJar -PathType Leaf)) {
    throw 'Expected a NeoForge app/NeoForge.cfg and app/neo.jar installation.'
}
$text = [IO.File]::ReadAllText($cfg)
$managedClasspath = '(?m)^app\.classpath=\$APPDIR[\\/]forge-solo-observer-[a-f0-9]{12}\.jar\r?\n'
$managedProperty = '(?m)^java-options=-Dneo\.liveObserverDir=[^\r\n]*\r?\n'
if ([regex]::Matches($text,'(?m)^\[Application\]\r?$').Count -ne 1 -or
    [regex]::Matches($text,'(?m)^\[JavaOptions\]\r?$').Count -ne 1) {
    throw 'Unexpected NeoForge launcher configuration sections.'
}
$clean = [regex]::Replace([regex]::Replace($text, $managedClasspath, ''), $managedProperty, '')
$originalNeoHash = (Get-FileHash -LiteralPath $neoJar -Algorithm SHA256).Hash.ToLowerInvariant()
$jarTarget = $null
$bundleInfo = $null
if ($Uninstall) {
    $updated = $clean
} else {
    $bundlePath = (Resolve-Path -LiteralPath $Bundle).Path
    $bundleInfo = Get-Content -LiteralPath $bundlePath -Raw | ConvertFrom-Json
    if ($bundleInfo.schema_version -ne 1 -or $bundleInfo.installed_neo_sha256 -ne $originalNeoHash) {
        throw 'Observer bundle was not built against this exact installed neo.jar.'
    }
    $jarSource = (Resolve-Path -LiteralPath $bundleInfo.jar).Path
    if ((Get-FileHash -LiteralPath $jarSource -Algorithm SHA256).Hash.ToLowerInvariant() -ne $bundleInfo.jar_sha256) {
        throw 'Observer bundle hash changed after build.'
    }
    $jarName = 'forge-solo-observer-' + $bundleInfo.jar_sha256.Substring(0,12) + '.jar'
    $jarTarget = Join-Path $app $jarName
    if ([string]::IsNullOrWhiteSpace($ObserverDir)) { $ObserverDir = Join-Path $selected 'datos\live-observer' }
    $ObserverDir = [IO.Path]::GetFullPath($ObserverDir)
    if ($ObserverDir.IndexOfAny([char[]]"`r`n") -ge 0) { throw 'The observer directory must be a single configuration line.' }
    $lineEnding = if ($clean.Contains("`r`n")) { "`r`n" } else { "`n" }
    $updated = [regex]::Replace($clean, '(?m)^\[Application\]\r?\n', {
        param($match) '[Application]' + $lineEnding + 'app.classpath=$APPDIR\' + $jarName + $lineEnding
    })
    $updated = [regex]::Replace($updated, '(?m)^\[JavaOptions\]\r?\n', {
        param($match) '[JavaOptions]' + $lineEnding + 'java-options=-Dneo.liveObserverDir=' + $ObserverDir + $lineEnding
    })
}
$stamp = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfff') + '-' + [Guid]::NewGuid().ToString('N').Substring(0,8)
$backup = Join-Path ([IO.Path]::GetFullPath($BackupRoot)) $stamp
New-Item -ItemType Directory -Path $backup -Force | Out-Null
Copy-Item -LiteralPath $cfg -Destination (Join-Path $backup 'NeoForge.cfg')
$beforeCfgHash = (Get-FileHash -LiteralPath $cfg -Algorithm SHA256).Hash.ToLowerInvariant()
if (-not $Uninstall) {
    if (Test-Path -LiteralPath $jarTarget) {
        if ((Get-FileHash -LiteralPath $jarTarget -Algorithm SHA256).Hash.ToLowerInvariant() -ne $bundleInfo.jar_sha256) {
            throw 'An existing observer bundle has conflicting bytes.'
        }
    } else {
        # The versioned filename permits an update without touching a bundle a running game has loaded.
        Copy-Item -LiteralPath $jarSource -Destination $jarTarget
    }
}
if ($updated -ne $text) {
    $temporary = Join-Path $app ('NeoForge.cfg.' + [Guid]::NewGuid().ToString('N') + '.tmp')
    try {
        [IO.File]::WriteAllText($temporary, $updated, [Text.UTF8Encoding]::new($false))
        [IO.File]::Replace($temporary, $cfg, [NullString]::Value)
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
    }
}
if ((Get-FileHash -LiteralPath $neoJar -Algorithm SHA256).Hash.ToLowerInvariant() -ne $originalNeoHash) {
    throw 'The original neo.jar changed unexpectedly.'
}
$receipt = [ordered]@{
    schema_version = 1
    installed_at = [DateTime]::UtcNow.ToString('o')
    action = $(if ($Uninstall) { 'uninstall' } else { 'install' })
    install = $selected
    backup = $backup
    original_neo_sha256 = $originalNeoHash
    before_cfg_sha256 = $beforeCfgHash
    after_cfg_sha256 = (Get-FileHash -LiteralPath $cfg -Algorithm SHA256).Hash.ToLowerInvariant()
    overlay = $jarTarget
    observer_directory = $ObserverDir
    config_changed = ($updated -ne $text)
    restart_required = ($updated -ne $text)
}
$receipt | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $backup 'receipt.json') -Encoding utf8
$receipt | ConvertTo-Json -Depth 5
