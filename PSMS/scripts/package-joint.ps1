param([Parameter(Mandatory = $true)][string]$Destination)
$ErrorActionPreference = 'Stop'
$target = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Destination)
if (Test-Path -LiteralPath $target) { throw 'Choose a new output path.' }
Push-Location -LiteralPath (Join-Path $PSScriptRoot '..')
try {
    $staging = node scripts/build-joint.mjs
    if ($LASTEXITCODE -or !$staging) { throw 'Build failed.' }
    $template = Get-Content -LiteralPath (Join-Path $staging 'wms-node6.example.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($template.send -or $template.receive) { throw 'Credentials are forbidden in the package.' }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $candidate = Join-Path ([IO.Path]::GetTempPath()) ('psms-' + [guid]::NewGuid().ToString() + '.zip')
    $check = Join-Path ([IO.Path]::GetTempPath()) ('psms-test-' + [guid]::NewGuid().ToString())
    [IO.Compression.ZipFile]::CreateFromDirectory($staging, $candidate, [IO.Compression.CompressionLevel]::Optimal, $false, [Text.Encoding]::UTF8)
    $archive = [IO.Compression.ZipFile]::OpenRead($candidate)
    try {
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -cnotmatch '^(README\.md|server\.mjs|scs\.example\.json|wms-node6\.example\.json|web/index\.html|web/assets/[\w.-]+\.(js|css|png|svg|woff2))$') {
                throw ('Unexpected package file: ' + $entry.FullName)
            }
        }
    } finally {
        $archive.Dispose()
    }
    [IO.Compression.ZipFile]::ExtractToDirectory($candidate, $check)
    node --import ./backend/node_modules/tsx/dist/loader.mjs scripts/check-ehms.mjs $check --browser
    if ($LASTEXITCODE) { throw 'Equipment health contract replay failed.' }
    node --import ./backend/node_modules/tsx/dist/loader.mjs scripts/check-wms-exchange.mjs --browser --bundle $check
    if ($LASTEXITCODE) { throw 'Package replay failed.' }
    node --import ./backend/node_modules/tsx/dist/loader.mjs scripts/check-scs.mjs $check --browser
    if ($LASTEXITCODE) { throw 'Safety contract replay failed.' }
    node --import ./backend/node_modules/tsx/dist/loader.mjs scripts/check-scs.mjs $check --a1-only
    if ($LASTEXITCODE) { throw 'Outdoor-only safety replay failed.' }
    [IO.File]::Copy($candidate, $target, $false)
    Get-FileHash -Algorithm SHA256 -LiteralPath $target
} finally {
    Pop-Location
}
