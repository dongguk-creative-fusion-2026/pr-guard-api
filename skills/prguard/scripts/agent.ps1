param(
    [ValidateSet('doctor', 'projects', 'pulls', 'review', 'result', 'invariant-status')]
    [string]$Action = 'doctor',
    [string[]]$Arguments = @(),
    [string]$ApiUrl = $env:PRGUARD_API_URL,
    [string]$InstallRoot = (Join-Path (Get-Location).Path '.prguard-cli')
)

$ErrorActionPreference = 'Stop'
if ($ApiUrl) {
    $uri = $null
    if (![Uri]::TryCreate($ApiUrl, [UriKind]::Absolute, [ref]$uri) -or
        $uri.UserInfo -or $uri.Query -or $uri.Fragment -or $uri.AbsolutePath -ne '/' -or
        !($uri.Scheme -eq 'https' -or ($uri.Scheme -eq 'http' -and $uri.IsLoopback))) {
        throw 'ApiUrl must be an HTTPS origin or a loopback HTTP origin.'
    }
}

# MSI installs the desktop launcher directly. ZIP bundles verify and reuse their CLI.
$installer = Join-Path $PSScriptRoot 'install.ps1'
if (Test-Path -LiteralPath $installer -PathType Leaf) {
    $launcher = & $installer -InstallRoot $InstallRoot
} else {
    $launcher = Join-Path $env:LOCALAPPDATA 'PRGuard/Desktop/prguard.ps1'
}
if (!$launcher -or !(Test-Path -LiteralPath $launcher -PathType Leaf)) {
    throw 'The bundled installer did not return a CLI launcher.'
}
$cliArgs = @(switch ($Action) {
    'invariant-status' { 'invariant'; 'status' }
    default { $Action }
})
$previousUrl = $env:PRGUARD_API_URL
try {
    if ($ApiUrl) { $env:PRGUARD_API_URL = $ApiUrl.TrimEnd('/') }
    & $launcher @cliArgs @Arguments --json
    $code = $LASTEXITCODE
} finally {
    $env:PRGUARD_API_URL = $previousUrl
}
exit $code
