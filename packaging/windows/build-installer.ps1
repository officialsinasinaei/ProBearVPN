<#
.SYNOPSIS
    Builds the standalone QobearVPN Windows installer (.exe).
.DESCRIPTION
    1. Verifies/builds qobear-daemon.exe + wintun.dll
    2. Runs Gradle :desktopApp:createDistributable (jpackage app-image with bundled JRE)
    3. Compiles packaging/windows/qobear-vpn.iss with Inno Setup 6 (ISCC.exe)
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot",
    [string]$IsccPath = "C:\Users\AMAJ PC\AppData\Local\Programs\Inno Setup 6\ISCC.exe"
)

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path

if (-not (Test-Path (Join-Path $JdkHome "bin\jpackage.exe"))) {
    throw "jpackage.exe not found in $JdkHome. Set -JdkHome to a full JDK 17+ installation."
}
if (-not (Test-Path $IsccPath)) {
    $cmd = Get-Command iscc.exe -ErrorAction SilentlyContinue
    if ($cmd) { $IsccPath = $cmd.Source } else { throw "ISCC.exe not found at $IsccPath" }
}

$env:JAVA_HOME = $JdkHome
$env:Path = "$(Join-Path $JdkHome 'bin');$env:Path"

$DaemonExe = Join-Path $RepoRoot "daemon\build\qobear-daemon.exe"
$WintunDll = Join-Path $RepoRoot "daemon\build\wintun.dll"
if (-not (Test-Path $DaemonExe) -or -not (Test-Path $WintunDll)) {
    throw "Missing daemon artifacts ($DaemonExe or $WintunDll). Build daemon/ first."
}

Write-Host "=== [1/2] Building Compose Desktop distributable via Gradle ==="
Push-Location $RepoRoot
try {
    & .\gradlew :desktopApp:createDistributable -PskipNativeBuild=true --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle :desktopApp:createDistributable failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$AppImageDir = Join-Path $RepoRoot "desktopApp\build\compose\binaries\main\app\QobearVPN"
if (-not (Test-Path (Join-Path $AppImageDir "QobearVPN.exe"))) {
    throw "Expected app image not found at $AppImageDir"
}

Write-Host "=== [2/2] Building Inno Setup installer ==="
& $IsccPath (Join-Path $PSScriptRoot "qobear-vpn.iss")
if ($LASTEXITCODE -ne 0) {
    throw "ISCC.exe failed with exit code $LASTEXITCODE"
}

$InstallerPath = Join-Path $PSScriptRoot "dist\QobearVPN-Setup-1.0.0.exe"
if (-not (Test-Path $InstallerPath)) {
    throw "Expected installer not found at $InstallerPath"
}

$SizeMb = [math]::Round((Get-Item $InstallerPath).Length / 1MB, 2)
Write-Host "SUCCESS: Built $InstallerPath ($SizeMb MB)"
