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
$ProjectDir = Join-Path $RepoRoot "firmware\pin_probe"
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

    $arduinoDir = Join-Path $env:LOCALAPPDATA "Arduino15\packages\esp32\tools\esptool_py"
    if (Test-Path $arduinoDir) {
        $found = Get-ChildItem -Path $arduinoDir -Filter "esptool.exe" -Recurse -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1
        if ($found) { return $found.FullName }
    }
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

function Find-BootApp0 {
    $pioCandidate = Join-Path $env:USERPROFILE ".platformio\packages\framework-arduinoespressif32\tools\partitions\boot_app0.bin"
    if (Test-Path $pioCandidate) { return $pioCandidate }

    $espHw = Join-Path $env:LOCALAPPDATA "Arduino15\packages\esp32\hardware\esp32"
    if (Test-Path $espHw) {
        $found = Get-ChildItem -Path $espHw -Filter "boot_app0.bin" -Recurse -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1
        if ($found) { return $found.FullName }
    }
    throw "未找到 boot_app0.bin（请确认 PlatformIO/Arduino15 esp32 框架包完整）。"
}

Write-Host "=== MJ WIFI 2CH pin_probe 编译与烧录工具 (ESP32-SOLO-1 单核) ===" -ForegroundColor Cyan
Write-Host "工程目录 : $ProjectDir"
Write-Host "输出目录 : $BuildDir"

if (-not $SkipBuild) {
    $Pio = Find-Pio
    # Shorten ONLY $RepoRoot (contains space 'MJ-WICH2 Switch'); keep 'pin_probe' intact for CMake target name.
    $fso = New-Object -ComObject Scripting.FileSystemObject
    $ShortRepoRoot = $fso.GetFolder($RepoRoot).ShortPath
    $ShortProjectDir = Join-Path $ShortRepoRoot "firmware\pin_probe"

    Write-Host "pio 路径 : $Pio"
    Write-Host "短路径   : $ShortProjectDir"
    Write-Host ""
    Write-Host "[1/2] 正在使用 pioarduino (esp32-solo1 / UNICORE) 编译 pin_probe..." -ForegroundColor Cyan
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
$AppBin = Join-Path $BuildDir "firmware.bin"
$BootApp0Bin = Find-BootApp0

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
Write-Host "[提醒] 刷机前请确认已彻底断开 AC 90~250V / DC 7~32V，且 ESP32 处于下载模式。" -ForegroundColor Yellow
$BeforeMode = if ($NoReset) { "no-reset" } else { "default-reset" }

Write-Host ""
Write-Host "[2/2] 正在通过 esptool 刷入单核版 pin_probe ($SelectedPort, 波特率 $Baud)..." -ForegroundColor Cyan
Write-Host "  0x1000  <- $BootloaderBin"
Write-Host "  0x8000  <- $PartitionsBin"
Write-Host "  0xe000  <- $BootApp0Bin"
Write-Host "  0x10000 <- $AppBin"

$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $Esptool --chip esp32 --port $SelectedPort --baud $Baud --before $BeforeMode --after hard-reset write-flash -z `
    --flash-mode dio --flash-freq 40m --flash-size detect `
    0x1000  $BootloaderBin `
    0x8000  $PartitionsBin `
    0xe000  $BootApp0Bin `
    0x10000 $AppBin
$flashExit = $LASTEXITCODE
$ErrorActionPreference = $prevEap

if ($flashExit -ne 0) {
    Write-Host "[失败] 刷机失败 (exit=$flashExit)。请保持 IO0 接地后拔插 +5V 重进下载模式再试。" -ForegroundColor Red
    exit $flashExit
}

Write-Host ""
Write-Host "=== pin_probe (单核 ESP32-SOLO-1) 刷入完成！===" -ForegroundColor Green
Write-Host "接下来请：" -ForegroundColor Cyan
Write-Host "  1. 务必断开 IO0 与 GND 的短接；"
Write-Host "  2. 拔插 +5V 重新上电；"
Write-Host "  3. 打开串口监视器："
Write-Host "     .\scripts\serial_monitor.ps1 -Port $SelectedPort" -ForegroundColor White
