param([string]$InstallRoot = (Join-Path $env:LOCALAPPDATA 'PRGuard/bin'))

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$manifest = Get-Content -Raw -LiteralPath (Join-Path $root 'manifest.json') | ConvertFrom-Json
$machineArch = $env:PROCESSOR_ARCHITEW6432
if ([string]::IsNullOrEmpty($machineArch)) { $machineArch = $env:PROCESSOR_ARCHITECTURE }
$arch = switch ($machineArch) {
    'AMD64' { 'amd64' }
    'ARM64' { 'arm64' }
    default { throw "Unsupported Windows architecture: $machineArch" }
}
if ($manifest.target -ne "windows/$arch") { throw "This bundle targets $($manifest.target)" }
if ($manifest.sha256 -notmatch '^[a-f0-9]{64}$') { throw 'Invalid manifest' }
$parent = [IO.Path]::GetFullPath($InstallRoot)
$dir = Join-Path $parent $manifest.sha256
$target = Join-Path $dir 'prguard.ps1'
if (!(Test-Path -LiteralPath $target)) {
    New-Item -ItemType Directory -Path $parent -Force | Out-Null
    $temp = New-Item -ItemType Directory -Path (Join-Path $parent ([Guid]::NewGuid().ToString()))
    try {
        $zip = Join-Path $temp.FullName 'cli.zip'
        if ($manifest.url) { Invoke-WebRequest -Uri $manifest.url -OutFile $zip }
        else { Copy-Item -LiteralPath (Join-Path $root 'assets/cli.zip') -Destination $zip }
        if ((Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash -ne $manifest.sha256) { throw 'Checksum mismatch' }
        $payload = Join-Path $temp.FullName 'payload'
        Expand-Archive -LiteralPath $zip -DestinationPath $payload
        try { [IO.Directory]::Move($payload, $dir) }
        catch { if (!(Test-Path -LiteralPath $target)) { throw } }
    } finally {
        if ([IO.Path]::GetDirectoryName($temp.FullName) -eq $parent) { Remove-Item -LiteralPath $temp.FullName -Recurse -Force }
    }
}
Write-Output $target
