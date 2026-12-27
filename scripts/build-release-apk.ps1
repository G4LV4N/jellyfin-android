# Repeatable signed Release APK builder for MyJellyfin (proprietary flavor)
# Reads signing secrets strictly from outside all Git repos: ..\MyJellyfin-Keys\signing.properties
# Auto-increments a local build counter so every Release APK has a strictly higher versionCode
# (required by Android / Samsung Package Installer to update cleanly without losing offline data).
param(
    [string]$BaseVersion = "2.7.3",
    [int]$BuildNumber = 0
)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$androidRoot = Resolve-Path (Join-Path $scriptDir "..")
$workspaceRoot = Resolve-Path (Join-Path $androidRoot "..")
$keysDir = Join-Path (Split-Path -Parent $workspaceRoot) "MyJellyfin-Keys"
$propsFile = Join-Path $keysDir "signing.properties"
$buildNumFile = Join-Path $keysDir "build-number.txt"

if (-not (Test-Path $propsFile)) {
    throw "Missing signing properties file: $propsFile"
}

$props = @{}
foreach ($line in Get-Content $propsFile) {
    $trimmed = $line.Trim()
    if (-not $trimmed -or $trimmed.StartsWith("#")) { continue }
    $eq = $trimmed.IndexOf("=")
    if ($eq -le 0) { continue }
    $k = $trimmed.Substring(0, $eq).Trim()
    $v = $trimmed.Substring($eq + 1).Trim().Replace("\\", "\")
    $props[$k] = $v
}

foreach ($required in @("keystore.file", "keystore.password", "signing.key.alias", "signing.key.password")) {
    if (-not $props.ContainsKey($required) -or -not $props[$required]) {
        throw "Missing required key '$required' in $propsFile"
    }
}

if (-not (Test-Path $props["keystore.file"])) {
    throw "Keystore file not found: $($props['keystore.file'])"
}

# Resolve strictly increasing build number (1..98 per patch version per VersionUtils.kt)
if ($BuildNumber -le 0) {
    if (Test-Path $buildNumFile) {
        $prev = [int](Get-Content $buildNumFile -Raw).Trim()
        $BuildNumber = $prev + 1
    } else {
        $BuildNumber = 2
    }
}
if ($BuildNumber -gt 98) {
    throw "BuildNumber ($BuildNumber) exceeds VersionUtils.kt pre-release range (1..98). Bump -BaseVersion instead."
}

$fullVersion = "$BaseVersion-myjellyfin.$BuildNumber"
Write-Host "Building MyJellyfin Release version: $fullVersion"

# Pass signing values and version to Gradle via process environment variables (never printed or saved in Git)
$env:KEYSTORE_FILE = $props["keystore.file"]
$env:KEYSTORE_PASSWORD = $props["keystore.password"]
$env:SIGNING_KEY_ALIAS = $props["signing.key.alias"]
$env:SIGNING_KEY_PASSWORD = $props["signing.key.password"]
$env:JELLYFIN_VERSION = $fullVersion

try {
    Push-Location $androidRoot
    & .\gradlew.bat assembleProprietaryRelease --no-daemon
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle assembleProprietaryRelease failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
    Remove-Item Env:KEYSTORE_FILE -ErrorAction SilentlyContinue
    Remove-Item Env:KEYSTORE_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SIGNING_KEY_ALIAS -ErrorAction SilentlyContinue
    Remove-Item Env:SIGNING_KEY_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:JELLYFIN_VERSION -ErrorAction SilentlyContinue
}

# Persist the successful build number so the next build always increments
Set-Content -Path $buildNumFile -Value $BuildNumber -Encoding ASCII

$apkDir = Join-Path $androidRoot "app\build\outputs\apk\proprietary\release"
$apk = Get-ChildItem $apkDir -Filter "*.apk" |
    Where-Object { $_.Name -like "*$fullVersion*" -and $_.Name -notlike "*unsigned*" } |
    Select-Object -First 1
if (-not $apk) {
    $apk = Get-ChildItem $apkDir -Filter "*.apk" |
        Where-Object { $_.Name -notlike "*unsigned*" } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
}
if (-not $apk) {
    throw "No signed release APK found in $apkDir"
}

$outDir = Join-Path $workspaceRoot "releases"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$dest = Join-Path $outDir "MyJellyfin-proprietary-release.apk"
Copy-Item -LiteralPath $apk.FullName -Destination $dest -Force

$sizeMb = [math]::Round((Get-Item $dest).Length / 1MB, 2)
Write-Host "Signed Release APK ready:"
Write-Host "  Version: $fullVersion"
Write-Host "  Source:  $($apk.FullName)"
Write-Host "  Copied:  $dest"
Write-Host "  Size:    $sizeMb MB"
