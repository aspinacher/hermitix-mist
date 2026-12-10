<#
.SYNOPSIS
    客户端构建/测试入口（Windows；自动探测本机 Rust/GTK4 工具链环境）。

.DESCRIPTION
    cargo 在 Windows 上编译 GTK4 客户端需要三类环境（2026-07-11 本机实证）：
      1) CARGO_HOME：必须是**与项目现有 target 指纹匹配**的那份依赖缓存——
         选错会触发依赖重编，而本机无 Windows SDK（缺 kernel32.lib）→ 链接失败；
      2) MSVC linker（link.exe）：VS 常装在 Program Files (x86) 下；
      3) pkg-config + PKG_CONFIG_PATH：GTK4 的 -sys crate 靠它定位系统库。
    这些路径因机器而异 → 本脚本自动探测并注入环境，使「一条命令跑通客户端构建/测试」可复现。

    设计要点：所有路径拼接空值安全（探测失败只告警、不崩）；优先沿用已存在的环境变量。

.PARAMETER Target
    build（默认）| test | release | clippy | fmt

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools/build_client.ps1 test
#>

[CmdletBinding()]
param(
    [ValidateSet("build", "test", "release", "clippy", "fmt")]
    [string]$Target = "build"
)

$ErrorActionPreference = "Continue"

function J([string]$a, [string]$b) {
    if ($a -and $b) { return (Join-Path $a $b) }
    return $null
}

function FirstExistingDir([string[]]$paths) {
    foreach ($p in $paths) {
        if ($p -and (Test-Path $p)) { return $p }
    }
    return $null
}

function FindCargoExe {
    $c = Get-Command cargo -ErrorAction SilentlyContinue
    if ($c -and $c.Source -and (Test-Path $c.Source)) { return $c.Source }
    return FirstExistingDir @(
        "D:\SoftWare\Rust\cargo\bin\cargo.exe",
        "C:\Users\" + $env:USERNAME + "\.cargo\bin\cargo.exe",
        "$env:USERPROFILE\.cargo\bin\cargo.exe"
    )
}

function UserHome {
    # 取当前用户目录：**不依赖环境变量**（env 可能被清空）——
    # WindowsIdentity 始终可用；whoami 需要 PATH，env 缺失时不可用。
    if ($env:USERPROFILE) { return $env:USERPROFILE }
    try {
        $id = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
        if ($id -and $id -match "\\([^\\]+)$") { return "C:\Users\" + $Matches[1] }
    } catch { }
    if ($env:USERNAME) { return "C:\Users\" + $env:USERNAME }
    return $null
}

function FindCargoHome([string]$cargoExe) {
    # 严格优先级：**不按目录规模比较**——规模大不等于与现有 target 指纹匹配。
    $cands = @()
    if ($env:CARGO_HOME) { $cands += $env:CARGO_HOME }
    $userHome = UserHome
    if ($userHome) { $cands += (J $userHome ".cargo") }
    if ($env:USERNAME) { $cands += ("C:\Users\" + $env:USERNAME + "\.cargo") }
    if ($cargoExe) {
        $root = Split-Path -Parent (Split-Path -Parent $cargoExe) -ErrorAction SilentlyContinue
        if ($root) { $cands += (J $root ".cargo") }
    }
    $cands += "D:\SoftWare\Rust\.cargo"
    foreach ($p in $cands) {
        if (-not $p) { continue }
        $src = J $p "registry\src"
        if ($src -and (Test-Path $src)) { return $p }
    }
    return FirstExistingDir $cands
}

function FindRustupHome([string]$cargoExe) {
    if ($env:RUSTUP_HOME -and (Test-Path $env:RUSTUP_HOME)) { return $env:RUSTUP_HOME }
    $cands = @()
    if ($cargoExe) {
        $root = Split-Path -Parent (Split-Path -Parent $cargoExe) -ErrorAction SilentlyContinue
        if ($root) { $cands += (J $root "rustup") }
    }
    $cands += "D:\SoftWare\Rust\rustup"
    $userHome = UserHome
    if ($userHome) { $cands += (J $userHome ".rustup") }
    return FirstExistingDir $cands
}

function FindMsvcLinkerDir {
    $roots = @(
        "C:\Program Files (x86)\Microsoft Visual Studio",
        "C:\Program Files\Microsoft Visual Studio",
        "D:\SoftWare\Microsoft Visual Studio"
    )
    foreach ($root in $roots) {
        if (-not (Test-Path $root)) { continue }
        $hit = Get-ChildItem -Path $root -Filter "link.exe" -Recurse -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -like "*\bin\Hostx64\x64\link.exe" } |
            Select-Object -First 1
        if ($hit) { return (Split-Path -Parent $hit.FullName) }
    }
    return $null
}

function FindGtkPkgConfig {
    $roots = @("D:\SoftWare\MSYS2", "C:\msys64", "C:\msys6464")
    foreach ($root in $roots) {
        if (-not (Test-Path $root)) { continue }
        $bin = Get-ChildItem -Path $root -Filter "pkg-config.exe" -Recurse -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -like "*\ucrt64\bin\pkg-config.exe" } |
            Select-Object -First 1
        if (-not $bin) { continue }
        $binDir = Split-Path -Parent $bin.FullName
        $pcDir = J (Split-Path -Parent $binDir) "lib\pkgconfig"
        if ($pcDir -and (Test-Path (J $pcDir "gtk4.pc"))) {
            return @{ Bin = $binDir; Pc = $pcDir }
        }
    }
    return $null
}

$scriptDir = $PSScriptRoot
if (-not $scriptDir) {
    try { $scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path -ErrorAction SilentlyContinue } catch { $scriptDir = $null }
}
if (-not $scriptDir) { $scriptDir = (Get-Location).Path }
$repoRoot = Split-Path -Parent $scriptDir -ErrorAction SilentlyContinue
if (-not $repoRoot) { $repoRoot = (Get-Location).Path }
$clientDir = J $repoRoot "client"

$envParts = @()
if ($env:PATH) { $envParts += $env:PATH }

$cargoExe = FindCargoExe
if ($cargoExe) {
    Write-Host "[env] cargo=$cargoExe"
    $envParts = @((Split-Path -Parent $cargoExe)) + $envParts
} else {
    Write-Warning "[env] 未找到 cargo.exe（无法构建）"
}

$cargoHome = FindCargoHome $cargoExe
if ($cargoHome) {
    $env:CARGO_HOME = $cargoHome
    Write-Host "[env] CARGO_HOME=$cargoHome"
} else {
    Write-Warning "[env] 未探测到 CARGO_HOME（cargo 可能重新下载依赖）"
}

$rustupHome = FindRustupHome $cargoExe
if ($rustupHome) {
    $env:RUSTUP_HOME = $rustupHome
    Write-Host "[env] RUSTUP_HOME=$rustupHome"
}

$linkDir = FindMsvcLinkerDir
if ($linkDir) {
    $envParts = @($linkDir) + $envParts
    Write-Host "[env] MSVC linker=$linkDir"
} else {
    Write-Warning "[env] 未探测到 MSVC link.exe（编译可能失败：linker not found）"
}

$gtk = FindGtkPkgConfig
if ($gtk) {
    $envParts = @($gtk.Bin) + $envParts
    $env:PKG_CONFIG_PATH = $gtk.Pc
    Write-Host "[env] pkg-config=$($gtk.Bin)"
    Write-Host "[env] PKG_CONFIG_PATH=$($gtk.Pc)"
} else {
    Write-Warning "[env] 未探测到 GTK4 pkg-config（gtk4-sys 构建可能失败）"
}

$gitDir = FirstExistingDir @("D:\SoftWare\Git\cmd", "C:\Program Files\Git\cmd")
if ($gitDir) { $envParts = @($gitDir) + $envParts }

$env:PATH = (@($envParts | Where-Object { $_ }) | Select-Object -Unique) -join ";"

if (-not $cargoExe) { Write-Host "[run] FAILED (未找到 cargo.exe)"; exit 2 }
if (-not $clientDir -or -not (Test-Path $clientDir)) { Write-Host "[run] FAILED (未找到客户端目录)"; exit 2 }

$cargoArgs = switch ($Target) {
    "build" { @("build") }
    "test" { @("test") }
    "release" { @("build", "--release") }
    "clippy" { @("clippy", "--", "-D", "warnings") }
    "fmt" { @("fmt", "--", "--check") }
    default { @("build") }
}

Push-Location $clientDir
$code = 127
try {
    Write-Host "[run] cargo $Target"
    $proc = Start-Process -FilePath $cargoExe -ArgumentList $cargoArgs -Wait -PassThru -NoNewWindow
    $code = $proc.ExitCode
} finally {
    Pop-Location
}

if ($code -ne 0) { Write-Host "[run] FAILED (exit=$code)"; exit $code }
Write-Host "[run] OK ($Target)"
exit 0
