param(
    [string]$BinDir = "$env:LOCALAPPDATA\idea-psi-mcp\bin",
    [switch]$Setup,
    [string]$Clients = "detected",
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"
$RootDir = Split-Path -Parent $MyInvocation.MyCommand.Path

Write-Host "==> Building IDEA-PSI-MCP Rust CLI (release)..."
cargo build --release --manifest-path (Join-Path $RootDir "cli\Cargo.toml")

New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
$Binaries = @(
    "idea-psi-setup.exe",
    "idea-psi-query.exe",
    "idea-psi-shadow.exe",
    "idea-psi-discover.exe",
    "idea-psi-database-discover.exe",
    "idea-psi-binding-plan.exe",
    "idea-psi-probe.exe",
    "idea-psi-regression.exe",
    "idea-psi-prepare-sdk.exe",
    "idea-psi-build-plugin.exe"
)

foreach ($bin in $Binaries) {
    Copy-Item -Force (Join-Path $RootDir "cli\target\release\$bin") (Join-Path $BinDir $bin)
}
Write-Host "==> Installed 10 binaries into $BinDir"

$SetupExe = Join-Path $BinDir "idea-psi-setup.exe"
if ($Setup) {
    Write-Host "==> Wiring MCP endpoints, agent-idea Skill, and Pi Extension (clients=$Clients)..."
    $ArgsList = @(
        "install",
        "--clients", $Clients,
        "--skills-src", (Join-Path $RootDir "skills\agent-idea"),
        "--pi-extension-src", (Join-Path $RootDir "extras\pi-extension")
    )
    if ($DryRun) { $ArgsList += "--dry-run" }
    & $SetupExe @ArgsList
} else {
    Write-Host "Next step: add '$BinDir' to PATH and run '$SetupExe status' or '$SetupExe install --dry-run'"
}
