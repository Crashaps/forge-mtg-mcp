param([string] $Install = $env:FORGE_INSTALL, [string] $JavaHome = $env:JAVA_HOME)

. (Join-Path $PSScriptRoot 'env.ps1') -Install $Install -JavaHome $JavaHome
New-Item -ItemType Directory -Path $ForgeClasses -Force | Out-Null
$sources = Get-ChildItem -LiteralPath (Join-Path $ForgeRepo 'bridge\src\mtgmcp') -Filter '*.java' | ForEach-Object FullName
& $ForgeJavac --release 17 -encoding UTF-8 -cp $ForgeClasspath -d $ForgeClasses @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
[Console]::Error.WriteLine("Built against $ForgeInstall")
