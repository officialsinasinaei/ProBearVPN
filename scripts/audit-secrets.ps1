<#
.SYNOPSIS
    Audits tracked repository files for secrets, credentials, keystores, and personal machine paths.
.DESCRIPTION
    Exits 0 if clean, 1 if any forbidden file, inline VPN credential, private key, or personal path is found.
#>
[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Push-Location $RepoRoot

$Failures = @()

try {
    $TrackedFiles = git ls-files
    if ($LASTEXITCODE -ne 0) {
        throw "git ls-files failed"
    }

    # 1. Forbidden tracked filenames
    $ForbiddenFilePatterns = @(
        '(^|/)\.env($|\.)',
        '\.(keystore|jks|pem|p12|pfx|key)$',
        '^local\.properties$',
        '^packaging/windows/dist/'
    )
    foreach ($file in $TrackedFiles) {
        foreach ($pattern in $ForbiddenFilePatterns) {
            if ($file -match $pattern) {
                $Failures += "Forbidden tracked file: $file (matched $pattern)"
            }
        }
    }

    # 2. Inline VPN credentials in bundled .ovpn files
    $OvpnMatches = git grep -n -E '(<cert>|<key>|auth-user-pass\s+\S+)' -- '*.ovpn' 2>$null
    if ($LASTEXITCODE -eq 0 -and $OvpnMatches) {
        foreach ($line in $OvpnMatches) {
            $Failures += "Inline .ovpn credential/cert: $line"
        }
    }

    # 3. Private key headers in tracked files (excluding this audit script)
    $KeyMatches = git grep -n -E 'BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY' -- ':!scripts/audit-secrets.ps1' 2>$null
    if ($LASTEXITCODE -eq 0 -and $KeyMatches) {
        foreach ($line in $KeyMatches) {
            $Failures += "Private key material: $line"
        }
    }

    # 4. Hardcoded secret assignments (excluding env/CI variable references)
    $SecretMatches = git grep -n -i -E '(password|passwd|api_key|secret|token)\s*=\s*["\x27][^"\x27${}]{6,}["\x27]' -- ':!scripts/audit-secrets.ps1' ':!*.lock' ':!gradle*' ':!*Test.kt' ':!*tests.cpp' 2>$null
    if ($LASTEXITCODE -eq 0 -and $SecretMatches) {
        foreach ($line in $SecretMatches) {
            $Failures += "Potential hardcoded secret: $line"
        }
    }

    # 5. Personal machine paths
    $PathMatches = git grep -n -i -E 'C:\\Users\\AMAJ PC' -- ':!scripts/audit-secrets.ps1' ':!.professor/' 2>$null
    if ($LASTEXITCODE -eq 0 -and $PathMatches) {
        foreach ($line in $PathMatches) {
            $Failures += "Personal machine path: $line"
        }
    }

    if ($Failures.Count -gt 0) {
        Write-Host "SECRET_AUDIT_FAIL: $($Failures.Count) issue(s) found:" -ForegroundColor Red
        foreach ($f in $Failures) {
            Write-Host "  - $f" -ForegroundColor Red
        }
        exit 1
    }

    Write-Host "SECRET_AUDIT_PASS: All $($TrackedFiles.Count) tracked files are clean." -ForegroundColor Green
    exit 0
} finally {
    Pop-Location
}
