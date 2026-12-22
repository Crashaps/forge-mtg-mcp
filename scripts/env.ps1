param(
    [string] $Install = $env:FORGE_INSTALL,
    [string] $JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = 'Stop'
$ForgeRepo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
if ([string]::IsNullOrWhiteSpace($Install)) { $Install = Join-Path $ForgeRepo '.tools\forge' }
$ForgeInstall = (Resolve-Path -LiteralPath $Install).Path
if (-not (Test-Path -LiteralPath (Join-Path $ForgeInstall 'res') -PathType Container)) {
    throw 'Set FORGE_INSTALL or pass -Install to a Forge or NeoForge installation containing res.'
}
if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    $localJdk = Join-Path $ForgeRepo '.tools\jdk'
    if (Test-Path -LiteralPath (Join-Path $localJdk 'bin\java.exe')) { $JavaHome = $localJdk }
}
if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    $ForgeJava = (Get-Command java.exe -ErrorAction Stop).Source
    $ForgeJavac = (Get-Command javac.exe -ErrorAction Stop).Source
} else {
    $ForgeJava = (Resolve-Path -LiteralPath (Join-Path $JavaHome 'bin\java.exe')).Path
    $ForgeJavac = (Resolve-Path -LiteralPath (Join-Path $JavaHome 'bin\javac.exe')).Path
}
$ForgeClasses = Join-Path $ForgeRepo 'build\classes'
if (Test-Path -LiteralPath (Join-Path $ForgeInstall 'app') -PathType Container) {
    $ForgeClasspath = (Join-Path $ForgeInstall 'app\*') + ';' + $ForgeClasses
} else {
    $fatJar = Get-ChildItem -LiteralPath $ForgeInstall -Filter 'forge-gui-desktop-*-jar-with-dependencies.jar' | Select-Object -First 1
    if ($null -eq $fatJar) { throw 'No Forge runtime jars found in the selected installation.' }
    $ForgeClasspath = $fatJar.FullName + ';' + (Join-Path $ForgeRepo '.tools\lib\*') + ';' + $ForgeClasses
}
