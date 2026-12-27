# Repeatable helper to refresh bundled pdf.js and epub.js vendor assets from jellyfin-web
$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$androidRoot = Resolve-Path (Join-Path $scriptDir "..")
$webNodeModules = Resolve-Path (Join-Path $androidRoot "..\jellyfin-web\node_modules")
$vendorDir = Join-Path $androidRoot "app\src\main\assets\offline_reader\vendor"

New-Item -ItemType Directory -Force -Path $vendorDir | Out-Null

$filesToCopy = @(
    @{ Src = "pdfjs-dist\build\pdf.min.js"; Dst = "pdf.min.js" },
    @{ Src = "pdfjs-dist\build\pdf.worker.min.js"; Dst = "pdf.worker.min.js" },
    @{ Src = "epubjs\dist\epub.min.js"; Dst = "epub.min.js" }
)

foreach ($item in $filesToCopy) {
    $srcPath = Join-Path $webNodeModules $item.Src
    if (-not (Test-Path $srcPath)) {
        throw "Missing vendor file: $srcPath"
    }
    $dstPath = Join-Path $vendorDir $item.Dst
    Copy-Item -LiteralPath $srcPath -Destination $dstPath -Force
    Write-Host "Copied $($item.Src) -> offline_reader/vendor/$($item.Dst)"
}

Write-Host "Offline reader vendor bundle updated successfully."
