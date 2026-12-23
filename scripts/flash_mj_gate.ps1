[CmdletBinding()]
param(
    [string]$Port,
    [int]$Baud = 115200,
    [switch]$CompileOnly,
    [switch]$SkipBuild,
    [switch]$NoReset
)

[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$ProjectDir = Join-Path $RepoRoot "firmware\mj_gate_ctrl"
$BuildDir = Join-Path $ProjectDir ".pio\build\esp32solo1"

function Find-Pio {
    $cmd = Get-Command pio -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $candidates = @(
        (Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\Scripts\pio.exe"),
        (Join-Path $env:USERPROFILE ".platformio\penv\Scripts\pio.exe")
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return $c }
    }
    throw "未找到 pio.exe（PlatformIO CLI）。请先运行 python -m pip install --upgrade platformio。"
}

function Find-Esptool {
    $cmd = Get-Command esptool -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $pyScript = Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\Scripts\esptool.exe"
    if (Test-Path $pyScript) { return $pyScript }

    $pioTool = Join-Path $env:USERPROFILE ".platformio\packages\tool-esptoolpy\esptool.exe"
    if (Test-Path $pioTool) { return $pioTool }

    throw "未找到 esptool.exe。"
}

function Get-SerialPortList {
    $ports = @()
    $entities = Get-CimInstance -ClassName Win32_PnPEntity -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '\(COM(\d+)\)' }
    foreach ($e in $entities) {
        if ($e.Name -match '\((COM\d+)\)') {
            $comName = $Matches[1].ToUpper()
            $comNum = [int]($comName -replace '^COM', '')
            $isBt = ($e.Name -match 'Bluetooth') -or ($e.DeviceID -match '^BTHENUM')
            $ports += [PSCustomObject]@{
                Port        = $comName
                Number      = $comNum
                Name        = $e.Name
                IsBluetooth = $isBt
            }
        }
    }
    return @($ports | Sort-Object Number)
}

function Select-SerialPort {
    param([string]$RequestedPort, [array]$PortList)
    if (-not [string]::IsNullOrWhiteSpace($RequestedPort)) {
        $norm = $RequestedPort.Trim().ToUpper()
        $match = $PortList | Where-Object { $_.Port -eq $norm } | Select-Object -First 1
        if ($match -and $match.IsBluetooth) {
            throw "$norm 是蓝牙虚拟串口，不是 USB-TTL 烧录器。"
        }
        return $norm
    }
    $usbPorts = @($PortList | Where-Object { -not $_.IsBluetooth })
    if ($usbPorts.Count -eq 0) {
        throw "未检测到可用的 USB-TTL 串口（蓝牙串口已跳过）。请插上 USB-TTL 或指定 -Port COMx。"
    }
    if ($usbPorts.Count -eq 1) {
        Write-Host "自动选择串口: $($usbPorts[0].Port) ($($usbPorts[0].Name))" -ForegroundColor Cyan
        return $usbPorts[0].Port
    }
    foreach ($p in $usbPorts) {
        Write-Host ("  {0,-6} {1}" -f $p.Port, $p.Name) -ForegroundColor Green
    }
    $pick = Read-Host "请输入要使用的串口号（输入 q 取消）"
    if ($pick -match '^[qQ]$' -or [string]::IsNullOrWhiteSpace($pick)) { exit 0 }
    return $pick.Trim().ToUpper()
}

Write-Host "=== MJGate 生产级主固件编译与烧录工具 (ESP32-SOLO-1 单核 / ESP-IDF 5.5.6) ===" -ForegroundColor Cyan
Write-Host "工程目录 : $ProjectDir"
Write-Host "输出目录 : $BuildDir"

if (-not $SkipBuild) {
    $Pio = Find-Pio
    # Shorten ONLY $RepoRoot (contains space 'MJ-WICH2 Switch'); keep 'mj_gate_ctrl' intact for CMake target.
    $fso = New-Object -ComObject Scripting.FileSystemObject
    $ShortRepoRoot = $fso.GetFolder($RepoRoot).ShortPath
    $ShortProjectDir = Join-Path $ShortRepoRoot "firmware\mj_gate_ctrl"

    Write-Host "pio 路径 : $Pio"
    Write-Host "短路径   : $ShortProjectDir"
    Write-Host ""
    Write-Host "[1/2] 正在编译 mj_gate_ctrl (NimBLE + Rollback + UNICORE)..." -ForegroundColor Cyan
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    & $Pio run -d $ShortProjectDir
    $compileExit = $LASTEXITCODE
    $ErrorActionPreference = $prevEap

    if ($compileExit -ne 0) {
        Write-Host "[失败] 固件编译失败 (exit=$compileExit)。" -ForegroundColor Red
        exit $compileExit
    }
} else {
    Write-Host ""
    Write-Host "[1/2] 已跳过编译 (-SkipBuild)，直接使用现有产物。" -ForegroundColor Yellow
}

$BootloaderBin = Join-Path $BuildDir "bootloader.bin"
$PartitionsBin = Join-Path $BuildDir "partitions.bin"
$OtaDataBin    = Join-Path $BuildDir "ota_data_initial.bin"
$AppBin        = Join-Path $BuildDir "firmware.bin"

if (-not (Test-Path $BootloaderBin)) { throw "缺少 $BootloaderBin" }
if (-not (Test-Path $PartitionsBin)) { throw "缺少 $PartitionsBin" }
if (-not (Test-Path $AppBin))        { throw "缺少 $AppBin" }

Write-Host ""
Write-Host "编译产物:" -ForegroundColor Green
Get-ChildItem -Path $BuildDir -Filter "*.bin" | Sort-Object Name | ForEach-Object {
    Write-Host ("  {0,-32} {1,10:N0} bytes" -f $_.Name, $_.Length)
}

if ($CompileOnly) {
    Write-Host ""
    Write-Host "[完成] 仅编译模式结束（未连接/未烧录板卡）。" -ForegroundColor Green
    exit 0
}

$Esptool = Find-Esptool
$PortList = Get-SerialPortList
$SelectedPort = Select-SerialPort -RequestedPort $Port -PortList $PortList

Write-Host ""
Write-Host "[提醒] 刷机前请确认已彻底断开 AC 90~250V / DC 7~32V，且 ESP32 处于下载模式（IO0 接 1 号 GND）。" -ForegroundColor Yellow
$BeforeMode = if ($NoReset) { "no-reset" } else { "default-reset" }

$flashArgs = @(
    "--chip", "esp32",
    "--port", $SelectedPort,
    "--baud", "$Baud",
    "--before", $BeforeMode,
    "--after", "hard-reset",
    "write-flash", "-z",
    "--flash-mode", "dio",
    "--flash-freq", "40m",
    "--flash-size", "detect",
    "0x1000", $BootloaderBin,
    "0x8000", $PartitionsBin
)
if (Test-Path $OtaDataBin) {
    $flashArgs += @("0xe000", $OtaDataBin)
}
$flashArgs += @("0x10000", $AppBin)

Write-Host ""
Write-Host "[2/2] 正在通过 esptool 刷入 mj_gate_ctrl ($SelectedPort, 波特率 $Baud)..." -ForegroundColor Cyan
Write-Host "  0x1000  <- $BootloaderBin"
Write-Host "  0x8000  <- $PartitionsBin"
if (Test-Path $OtaDataBin) { Write-Host "  0xe000  <- $OtaDataBin" }
Write-Host "  0x10000 <- $AppBin"

$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $Esptool @flashArgs
$flashExit = $LASTEXITCODE
$ErrorActionPreference = $prevEap

if ($flashExit -ne 0) {
    Write-Host "[失败] 刷机失败 (exit=$flashExit)。请保持 IO0 接 GND 后拔插 +5V 重进下载模式再试。" -ForegroundColor Red
    exit $flashExit
}

Write-Host ""
Write-Host "=== mj_gate_ctrl 刷入完成！===" -ForegroundColor Green
Write-Host "接下来请：" -ForegroundColor Cyan
Write-Host "  1. 务必断开 IO0 与 GND 的短接；"
Write-Host "  2. 拔插 +5V 重新上电；"
Write-Host "  3. 打开串口监视器（默认 Setup PIN: 48291736）："
Write-Host "     .\scripts\serial_monitor.ps1 -Port $SelectedPort" -ForegroundColor White
Write-Host "     输入 'selftest' 与 'net status' / 'relay status' 开始测试！" -ForegroundColor White
