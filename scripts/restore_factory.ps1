[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$BackupFile,
    [string]$Port,
    [int]$Baud = 460800,
    [switch]$NoReset
)

[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = "Stop"

function Find-Esptool {
    $cmd = Get-Command esptool -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $pyScript = Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\Scripts\esptool.exe"
    if (Test-Path $pyScript) { return $pyScript }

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

if (-not (Test-Path $BackupFile)) {
    throw "备份文件不存在: $BackupFile"
}
$ResolvedBackup = (Resolve-Path $BackupFile).Path
$FileInfo = Get-Item $ResolvedBackup

Write-Host "=== MJ WIFI 2CH 原厂固件恢复工具 ===" -ForegroundColor Cyan
Write-Host "目标备份: $ResolvedBackup"
Write-Host "文件大小: $($FileInfo.Length) 字节 ($([Math]::Round($FileInfo.Length / 1MB, 2)) MB)"

# Verify SHA-256 if matching .sha256 file exists
$dir = Split-Path -Parent $ResolvedBackup
$stem = [System.IO.Path]::GetFileNameWithoutExtension($ResolvedBackup)
$shaCandidates = @(
    (Join-Path $dir "$stem.sha256"),
    "$ResolvedBackup.sha256"
)
$shaFile = $shaCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
$actualSha = (Get-FileHash -Path $ResolvedBackup -Algorithm SHA256).Hash.ToLower()

if ($shaFile) {
    $shaRaw = (Get-Content -Path $shaFile -Raw).Trim()
    if ($shaRaw -match '^([0-9a-fA-F]{64})\b') {
        $expectedSha = $Matches[1].ToLower()
        if ($actualSha -ne $expectedSha) {
            Write-Host "[严重错误] SHA-256 校验不匹配！拒绝写入 Flash。" -ForegroundColor Red
            Write-Host "  期望: $expectedSha"
            Write-Host "  实际: $actualSha"
            exit 1
        }
        Write-Host "[校验通过] SHA-256 与 $(Split-Path -Leaf $shaFile) 一致: $actualSha" -ForegroundColor Green
    } else {
        Write-Host "[警告] 未能解析 $(Split-Path -Leaf $shaFile) 中的 SHA-256，当前文件 SHA-256: $actualSha" -ForegroundColor Yellow
    }
} else {
    Write-Host "[提示] 未找到对应 .sha256 文件，当前文件 SHA-256: $actualSha" -ForegroundColor Yellow
}

# Sanity check bootloader magic at 0x1000
if ($FileInfo.Length -gt 0x1001) {
    $fs = [System.IO.File]::OpenRead($ResolvedBackup)
    try {
        $fs.Position = 0x1000
        $magic = $fs.ReadByte()
        if ($magic -eq 0xE9) {
            Write-Host "[校验通过] 偏移 0x1000 Bootloader Magic = 0xE9" -ForegroundColor Green
        } else {
            Write-Host ("[警告] 偏移 0x1000 字节为 0x{0:X2}（非标准 0xE9）。" -f $magic) -ForegroundColor Yellow
        }
    } finally {
        $fs.Dispose()
    }
}

$validSizes = @(0x200000, 0x400000, 0x800000, 0x1000000)
if ($validSizes -notcontains $FileInfo.Length) {
    Write-Host "[警告] 备份大小 ($($FileInfo.Length) 字节) 不是常见整片 Flash 容量 (2/4/8/16MB)。" -ForegroundColor Yellow
}

$Esptool = Find-Esptool
$PortList = Get-SerialPortList
$SelectedPort = Select-SerialPort -RequestedPort $Port -PortList $PortList

Write-Host ""
Write-Host "================ 危险操作确认 ================" -ForegroundColor Red
Write-Host "即将从地址 0x0 覆盖整片 ESP32 Flash ($SelectedPort)！" -ForegroundColor Yellow
Write-Host "请确认：已彻底断开 AC 90~250V 与 DC 7~32V 强电，仅接 3.3V USB-TTL，且处于下载模式。" -ForegroundColor Yellow
Write-Host "==============================================" -ForegroundColor Red
$confirm = Read-Host "请输入大写 RESTORE 开始恢复（其他任意输入取消）"
if ($confirm -cne "RESTORE") {
    Write-Host "已取消恢复操作。" -ForegroundColor Yellow
    exit 0
}

$BeforeMode = if ($NoReset) { "no-reset" } else { "default-reset" }
Write-Host ""
Write-Host "正在写入原厂备份 ($SelectedPort, 波特率 $Baud)..." -ForegroundColor Cyan
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $Esptool --chip esp32 --port $SelectedPort --baud $Baud --before $BeforeMode --after hard-reset write-flash -z 0x0 $ResolvedBackup
$writeExit = $LASTEXITCODE
$ErrorActionPreference = $prevEap

if ($writeExit -ne 0) {
    Write-Host "[失败] 恢复失败 (exit=$writeExit)。可尝试 -Baud 115200 或检查下载模式接线。" -ForegroundColor Red
    exit $writeExit
}

Write-Host ""
Write-Host "=== 原厂固件恢复完成！===" -ForegroundColor Green
Write-Host "请断开 IO0 与 GND 的短接并重新上电。" -ForegroundColor Cyan
