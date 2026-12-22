param(
    [string] $Install = $env:FORGE_INSTALL,
    [string] $JavaHome = $env:JAVA_HOME,
    [string] $Data = $env:FORGE_DATA,
    [string] $Decks = $env:FORGE_DECKS,
    [string] $Profile = $env:FORGE_PROFILE,
    [string] $LogPath = ''
)

if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Use PowerShell 7 to preserve the MCP stdio streams.' }
. (Join-Path $PSScriptRoot 'env.ps1') -Install $Install -JavaHome $JavaHome
if ([string]::IsNullOrWhiteSpace($Profile)) { $Profile = Join-Path $ForgeRepo 'build\profile' }
$arguments = @('-Djava.awt.headless=true', '-Dfile.encoding=UTF-8', "-Dforge.mcp.install=$ForgeInstall", "-Dforge.mcp.profile=$Profile")
if (-not [string]::IsNullOrWhiteSpace($Data)) { $arguments += "-Dforge.mcp.data=$Data" }
if (-not [string]::IsNullOrWhiteSpace($Decks)) { $arguments += "-Dforge.mcp.decks=$Decks" }
$arguments += @('-Xmx2g', '-cp', $ForgeClasspath, 'mtgmcp.McpServer')
$start = [Diagnostics.ProcessStartInfo]::new($ForgeJava)
$start.UseShellExecute = $false
$start.CreateNoWindow = $true
$start.RedirectStandardInput = $true
$start.RedirectStandardOutput = $true
$start.RedirectStandardError = $true
foreach ($argument in $arguments) { $start.ArgumentList.Add($argument) }
$process = [Diagnostics.Process]::new()
$process.StartInfo = $start
$errorOutput = if ($LogPath) { [IO.File]::Open($LogPath, [IO.FileMode]::Append, [IO.FileAccess]::Write, [IO.FileShare]::ReadWrite) } else { [Console]::OpenStandardError() }
try {
    [void] $process.Start()
    $inputCopy = [Console]::OpenStandardInput().CopyToAsync($process.StandardInput.BaseStream)
    $outputCopy = $process.StandardOutput.BaseStream.CopyToAsync([Console]::OpenStandardOutput())
    $errorCopy = $process.StandardError.BaseStream.CopyToAsync($errorOutput)
    $exited = $process.WaitForExitAsync()
    [void] [Threading.Tasks.Task]::WaitAny(@($inputCopy, $exited))
    if ($inputCopy.IsCompleted) { $process.StandardInput.Close() }
    $exited.GetAwaiter().GetResult()
    $outputCopy.GetAwaiter().GetResult()
    $errorCopy.GetAwaiter().GetResult()
    exit $process.ExitCode
} finally {
    if ($process.Id -and -not $process.HasExited) { $process.Kill($true); $process.WaitForExit() }
    $process.Dispose()
    if ($LogPath) { $errorOutput.Dispose() }
}
