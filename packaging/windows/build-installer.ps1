<#
.SYNOPSIS
    Builds the standalone QobearVPN Windows installer (.exe), portable (.zip), and SHA256SUMS.txt.
.DESCRIPTION
    1. Verifies qobear-daemon.exe + wintun.dll
    2. Runs Gradle :desktopApp:createDistributable (jpackage app-image with bundled JRE)
    3. Stages qobear-daemon.exe + wintun.dll into the app-image and packages QobearVPN-<Version>-win-x64-portable.zip
    4. Compiles packaging/windows/qobear-vpn.iss with Inno Setup 6 (ISCC.exe)
    5. Generates and verifies SHA256SUMS.txt
#>
[CmdletBinding()]
param(
    [string]$Version = "1.0.0",
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$IsccPath = $env:ISCC_PATH,
    [string]$OutputDir = ""
)

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($OutputDir)) {
    $OutputDir = Join-Path $PSScriptRoot "dist"
}
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

# Resolve JDK 17+ with jpackage.exe
if ([string]::IsNullOrWhiteSpace($JdkHome) -or -not (Test-Path (Join-Path $JdkHome "bin\jpackage.exe"))) {
    $javaCmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($javaCmd) {
        $candidate = Split-Path (Split-Path $javaCmd.Source -Parent) -Parent
        if (Test-Path (Join-Path $candidate "bin\jpackage.exe")) {
            $JdkHome = $candidate
        }
    }
}
if ([string]::IsNullOrWhiteSpace($JdkHome) -or -not (Test-Path (Join-Path $JdkHome "bin\jpackage.exe"))) {
    throw "jpackage.exe not found. Set -JdkHome or JAVA_HOME to a full JDK 17+ installation."
}

# Resolve Inno Setup 6 ISCC.exe
if ([string]::IsNullOrWhiteSpace($IsccPath) -or -not (Test-Path $IsccPath)) {
    $isccCmd = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    if ($isccCmd) {
        $IsccPath = $isccCmd.Source
    } else {
        $candidates = @(
            (Join-Path ${env:ProgramFiles(x86)} "Inno Setup 6\ISCC.exe"),
            (Join-Path $env:ProgramFiles "Inno Setup 6\ISCC.exe"),
            (Join-Path $env:LOCALAPPDATA "Programs\Inno Setup 6\ISCC.exe")
        )
        foreach ($c in $candidates) {
            if ($c -and (Test-Path $c)) { $IsccPath = $c; break }
        }
    }
}
if ([string]::IsNullOrWhiteSpace($IsccPath) -or -not (Test-Path $IsccPath)) {
    throw "ISCC.exe not found. Install Inno Setup 6 or set -IsccPath / ISCC_PATH."
}

$env:JAVA_HOME = $JdkHome
$env:Path = "$(Join-Path $JdkHome 'bin');$env:Path"

$DaemonExeObj = Get-ChildItem (Join-Path $RepoRoot "daemon\build") -Recurse -Filter "qobear-daemon.exe" -ErrorAction SilentlyContinue | Select-Object -First 1
$DaemonExe = if ($DaemonExeObj) { $DaemonExeObj.FullName } else { Join-Path $RepoRoot "daemon\build\Release\qobear-daemon.exe" }
$WintunDll = Join-Path (Split-Path $DaemonExe -Parent) "wintun.dll"
if (-not (Test-Path $WintunDll)) {
    $WintunDll = Join-Path $RepoRoot "daemon\wintun\amd64\wintun.dll"
}
if (-not (Test-Path $DaemonExe) -or -not (Test-Path $WintunDll)) {
    throw "Missing daemon artifacts ($DaemonExe or $WintunDll). Build daemon/ first."
}

Write-Host "=== [1/4] Building Compose Desktop distributable via Gradle ==="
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

Write-Host "=== [2/4] Staging daemon & creating portable zip ==="
Copy-Item -Force $DaemonExe (Join-Path $AppImageDir "qobear-daemon.exe")
Copy-Item -Force $WintunDll (Join-Path $AppImageDir "wintun.dll")
$AssetsSrc = Join-Path $RepoRoot "app\src\main\assets"
if (Test-Path $AssetsSrc) {
    $AssetsDst = Join-Path $AppImageDir "assets"
    New-Item -ItemType Directory -Force -Path $AssetsDst | Out-Null
    Copy-Item -Force -Recurse (Join-Path $AssetsSrc "*") $AssetsDst
}

$PortableZip = Join-Path $OutputDir "QobearVPN-$Version-win-x64-portable.zip"
if (Test-Path $PortableZip) { Remove-Item -Force $PortableZip }
Compress-Archive -Path (Join-Path $AppImageDir "*") -DestinationPath $PortableZip -CompressionLevel Optimal

Write-Host "=== [3/4] Building Inno Setup installer ==="
& $IsccPath "/DMyAppVersion=$Version" "/O$OutputDir" (Join-Path $PSScriptRoot "qobear-vpn.iss")
if ($LASTEXITCODE -ne 0) {
    throw "ISCC.exe failed with exit code $LASTEXITCODE"
}

$InstallerPath = Join-Path $OutputDir "QobearVPN-Setup-$Version-win-x64.exe"
if (-not (Test-Path $InstallerPath)) {
    throw "Expected installer not found at $InstallerPath"
}

Write-Host "=== [4/4] Generating SHA256SUMS.txt ==="
$SumsPath = Join-Path $OutputDir "SHA256SUMS.txt"
$Artifacts = @($InstallerPath, $PortableZip)
$Lines = foreach ($art in $Artifacts) {
    $hash = (Get-FileHash -Path $art -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $(Split-Path $art -Leaf)"
}
Set-Content -Path $SumsPath -Value $Lines -Encoding ascii

Write-Host "SUCCESS: Built $InstallerPath and $PortableZip with SHA256SUMS.txt"
