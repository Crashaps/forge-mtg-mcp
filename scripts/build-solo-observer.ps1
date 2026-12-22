param(
    [string] $Install = $env:FORGE_INSTALL,
    [string] $JavaHome = $env:JAVA_HOME,
    [string] $NeoSource = (Join-Path $PSScriptRoot '..\..\NeoForgeGit')
)

if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Use PowerShell 7 to build the solo observer.' }
. (Join-Path $PSScriptRoot 'env.ps1') -Install $Install -JavaHome $JavaHome
$jarTool = Join-Path (Split-Path $ForgeJavac) 'jar.exe'
if (-not (Test-Path -LiteralPath $jarTool)) { throw 'The selected Java home must contain jar.exe.' }
$neoJar = Join-Path $ForgeInstall 'app\neo.jar'
if (-not (Test-Path -LiteralPath $neoJar -PathType Leaf)) { throw 'This observer build requires a NeoForge app/neo.jar installation.' }
$sourceRoot = Join-Path (Resolve-Path -LiteralPath $NeoSource).Path 'forge-gui-neo\src\main\java\forge\neo\match'
$sources = @(Join-Path $sourceRoot 'HandLog.java') + @(Get-ChildItem -LiteralPath $sourceRoot -Filter 'SoloObserver*.java' | ForEach-Object FullName)
if ($sources.Count -lt 2) { throw 'The NeoForge source must contain the HandLog hook and SoloObserver implementation.' }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::OpenRead($neoJar)
try {
    $entry = $archive.GetEntry('forge/neo/match/HandLog.class')
    if ($null -eq $entry) { throw 'The selected NeoForge has no supported HandLog hook.' }
    $stream = $entry.Open()
    try {
        $digest = [Security.Cryptography.SHA256]::Create()
        try { $baseline = [Convert]::ToHexString($digest.ComputeHash($stream)).ToLowerInvariant() }
        finally { $digest.Dispose() }
    } finally { $stream.Dispose() }
} finally { $archive.Dispose() }
$expected = 'cbc29a6e67a0c617cbf433c9af14c487c29a55eeeac9b2608138b2427cdb07b1'
if ($baseline -ne $expected) { throw 'This installed HandLog differs from the verified baseline. Recheck compatibility before building the observer.' }

$output = Join-Path $ForgeRepo 'build\solo-observer'
New-Item -ItemType Directory -Path $output -Force | Out-Null
$classes = Join-Path $output ('classes-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $classes | Out-Null
& $ForgeJavac --release 17 -g -encoding UTF-8 -cp (Join-Path $ForgeInstall 'app\*') -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "Observer compilation failed ($LASTEXITCODE)." }
$jar = Join-Path $output 'forge-solo-observer.jar'
& $jarTool --create --file $jar -C $classes .
if ($LASTEXITCODE -ne 0) { throw "Observer packaging failed ($LASTEXITCODE)." }
$classFiles = @(Get-ChildItem -LiteralPath $classes -Recurse -File | ForEach-Object {
    $relative = [IO.Path]::GetRelativePath($classes, $_.FullName).Replace('\','/')
    if ($relative -notmatch '^forge/neo/match/(HandLog|SoloObserver[^/]*)\.class$') {
        throw "Unexpected overlay class: $relative"
    }
    [ordered]@{ path = $relative; sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() }
})
$manifest = [ordered]@{
    schema_version = 1
    built_at = [DateTime]::UtcNow.ToString('o')
    install = $ForgeInstall
    installed_neo_sha256 = (Get-FileHash -LiteralPath $neoJar -Algorithm SHA256).Hash.ToLowerInvariant()
    original_handlog_sha256 = $baseline
    jar = $jar
    jar_sha256 = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant()
    classes = $classFiles
    sources = @($sources | ForEach-Object { [ordered]@{ path = $_; sha256 = (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash.ToLowerInvariant() } })
}
$manifest | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $output 'build.json') -Encoding utf8
[Console]::Error.WriteLine("Built passive solo observer against $ForgeInstall")
$manifest | ConvertTo-Json -Depth 8
