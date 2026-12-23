[CmdletBinding()]
param(
    [string]$Port,
    [int]$Baud = 460800,
    [ValidateSet("auto", "2MB", "4MB", "8MB", "16MB")]
    [string]$FlashSize = "auto",
    [string]$OutDir = "backups",
    [switch]$NoReset,
    [switch]$ListPorts
)

[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = "Stop"

$ExpectedMac = "84:46:93:E6:F7:E0"
$RepoRoot = Split-Path -Parent $PSScriptRoot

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

    throw "未找到 esptool.exe。请确认 Python esptool 或 Arduino ESP32 工具链已安装。"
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

function Show-SerialPorts {
    param([array]$PortList)
    if ($PortList.Count -eq 0) {
        Write-Host "  (未检测到任何 COM 串口)" -ForegroundColor Yellow
        return
    }
    foreach ($p in $PortList) {
        if ($p.IsBluetooth) {
            Write-Host ("  {0,-6} [蓝牙串口-跳过] {1}" -f $p.Port, $p.Name) -ForegroundColor DarkGray
        } else {
            Write-Host ("  {0,-6} [可用串口]      {1}" -f $p.Port, $p.Name) -ForegroundColor Green
        }
    }
}

function Select-SerialPort {
    param([string]$RequestedPort, [array]$PortList)

    if (-not [string]::IsNullOrWhiteSpace($RequestedPort)) {
        $norm = $RequestedPort.Trim().ToUpper()
        if ($norm -notmatch '^COM\d+$') {
            throw "无效的串口参数: '$RequestedPort'（应类似 COM6）。"
        }
        $match = $PortList | Where-Object { $_.Port -eq $norm } | Select-Object -First 1
        if (-not $match) {
            Write-Host "[警告] 当前系统列表中未看到 $norm，仍将尝试打开。" -ForegroundColor Yellow
        } elseif ($match.IsBluetooth) {
            throw "$norm 是蓝牙虚拟串口 ($($match.Name))，不是 USB-TTL 烧录器。"
        }
        return $norm
    }

    $usbPorts = @($PortList | Where-Object { -not $_.IsBluetooth })
    if ($usbPorts.Count -eq 0) {
        Write-Host ""
        Write-Host "未检测到可用的 USB-TTL 串口（蓝牙串口已自动跳过）。" -ForegroundColor Red
        Write-Host "请插入 3.3V USB-TTL 烧录器并确认驱动已安装，然后重新运行。" -ForegroundColor Yellow
        exit 1
    }

    if ($usbPorts.Count -eq 1) {
        $only = $usbPorts[0]
        Write-Host ""
        Write-Host "自动检测到唯一非蓝牙串口: $($only.Port) ($($only.Name))" -ForegroundColor Cyan
        $ans = Read-Host "按 [Enter] 使用 $($only.Port)，或输入其他 COM 口（输入 q 取消）"
        if ($ans -match '^[qQ]$') { exit 0 }
        if ([string]::IsNullOrWhiteSpace($ans)) { return $only.Port }
        return $ans.Trim().ToUpper()
    }

    Write-Host ""
    $pick = Read-Host "检测到多个串口，请输入要使用的串口号（如 $($usbPorts[0].Port)，输入 q 取消）"
    if ($pick -match '^[qQ]$' -or [string]::IsNullOrWhiteSpace($pick)) { exit 0 }
    return $pick.Trim().ToUpper()
}

function Get-FlashSizeBytes {
    param([string]$SizeLabel)
    switch ($SizeLabel.ToUpper()) {
        "2MB"  { return 0x200000 }
        "4MB"  { return 0x400000 }
        "8MB"  { return 0x800000 }
        "16MB" { return 0x1000000 }
        default { return 0x400000 }
    }
}

$Esptool = Find-Esptool
$PortList = Get-SerialPortList

Write-Host "=== MJ WIFI 2CH 原厂固件备份工具 ===" -ForegroundColor Cyan
Write-Host "esptool 路径: $Esptool"
Write-Host "当前系统串口:"
Show-SerialPorts -PortList $PortList

if ($ListPorts) {
    $verPrev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $verOut = & $Esptool version 2>&1
    $ErrorActionPreference = $verPrev
    Write-Host ("esptool 版本: " + (($verOut | Select-Object -First 1) -as [string]))
    exit 0
}

$SelectedPort = Select-SerialPort -RequestedPort $Port -PortList $PortList

Write-Host ""
Write-Host "================ 强电与烧录安全确认 ================" -ForegroundColor Red
Write-Host "1. 已彻底断开 AC 90~250V 绿色螺钉端子与 DC 7~32V 白色插座！" -ForegroundColor Yellow
Write-Host "2. USB-TTL 逻辑电平已设置为 3.3V，TX/RX 已交叉连接且已共地！" -ForegroundColor Yellow
Write-Host "3. 不要同时接 USB-TTL 的 3.3V 与板载 +5V 供电！" -ForegroundColor Yellow
Write-Host "4. 请确认 ESP32 已处于下载模式（IO0 拉低并上电/复位）。" -ForegroundColor Yellow
Write-Host "====================================================" -ForegroundColor Red
Write-Host ""

$BeforeMode = if ($NoReset) { "no-reset" } else { "default-reset" }

# Step 1: Query chip info and Flash ID (use v5 hyphenated command 'flash-id')
Write-Host "[1/3] 正在读取芯片型号、MAC 与 Flash 容量 ($SelectedPort)..." -ForegroundColor Cyan
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
$flashIdLines = & $Esptool --chip esp32 --port $SelectedPort --baud 115200 --no-stub --before $BeforeMode --after no-reset flash-id 2>&1
$flashIdExit = $LASTEXITCODE
$ErrorActionPreference = $prevEap

$flashIdText = ($flashIdLines | ForEach-Object { $_.ToString() }) -join "`n"
Write-Host $flashIdText

if ($flashIdExit -ne 0) {
    Write-Host ""
    Write-Host "[失败] flash-id 读取失败 (exit=$flashIdExit)。" -ForegroundColor Red
    Write-Host "排查建议：检查 TX/RX 是否交叉、IO0 是否拉低并复位、供电是否稳定；或尝试加 -NoReset。" -ForegroundColor Yellow
    exit $flashIdExit
}

$detectedMac = ""
if ($flashIdText -match 'MAC:\s*([0-9a-fA-F:]{17})') {
    $detectedMac = $Matches[1].ToUpper()
    if ($detectedMac -eq $ExpectedMac) {
        Write-Host "[核对] MAC 与屏蔽罩丝印一致: $detectedMac" -ForegroundColor Green
    } else {
        Write-Host "[提示] 读到 MAC 为 $detectedMac（计划书记录为 $ExpectedMac）。" -ForegroundColor Yellow
    }
}

$detectedSizeLabel = ""
if ($flashIdText -match 'Detected flash size:\s*(\d+MB)') {
    $detectedSizeLabel = $Matches[1].ToUpper()
}

if ($FlashSize -ne "auto") {
    $targetSizeLabel = $FlashSize.ToUpper()
    Write-Host "[配置] 使用手动指定 Flash 容量: $targetSizeLabel" -ForegroundColor Yellow
} elseif (-not [string]::IsNullOrWhiteSpace($detectedSizeLabel)) {
    $targetSizeLabel = $detectedSizeLabel
    Write-Host "[识别] 自动识别 Flash 容量: $targetSizeLabel" -ForegroundColor Green
} else {
    $targetSizeLabel = "4MB"
    Write-Host "[警告] 未从输出解析出 Flash 容量，默认按 4MB (0x400000) 备份！" -ForegroundColor Yellow
}

$ExpectedBytes = Get-FlashSizeBytes -SizeLabel $targetSizeLabel
$SizeHex = ("0x{0:X}" -f $ExpectedBytes)

# Resolve backup output directory relative to repo root if relative path given
if ([System.IO.Path]::IsPathRooted($OutDir)) {
    $BackupDir = $OutDir
} else {
    $BackupDir = Join-Path $RepoRoot $OutDir
}
if (-not (Test-Path $BackupDir)) {
    New-Item -ItemType Directory -Path $BackupDir -Force | Out-Null
}

$Timestamp = Get-Date -Format "yyyyMMdd_HHmmss"
$BaseName = "factory_backup_$Timestamp"
$BackupPath = Join-Path $BackupDir "$BaseName.bin"
$ShaPath = Join-Path $BackupDir "$BaseName.sha256"
$InfoPath = Join-Path $BackupDir "$BaseName.info.txt"

# Step 2: Read full flash content (stay in bootloader afterwards with --after no-reset)
Write-Host ""
Write-Host "[2/3] 正在备份完整 Flash ($targetSizeLabel / $SizeHex, 波特率 $Baud) 到:" -ForegroundColor Cyan
Write-Host "      $BackupPath"
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $Esptool --chip esp32 --port $SelectedPort --baud $Baud --before no-reset --after no-reset read-flash 0x0 $SizeHex $BackupPath
$readExit = $LASTEXITCODE
$ErrorActionPreference = $prevEap

if ($readExit -ne 0) {
    Write-Host ""
    Write-Host "[失败] read-flash 备份失败 (exit=$readExit)。可尝试降低波特率：-Baud 115200" -ForegroundColor Red
    exit $readExit
}

# Step 3: Integrity verification
Write-Host ""
Write-Host "[3/3] 正在校验备份文件完整性..." -ForegroundColor Cyan

if (-not (Test-Path $BackupPath)) {
    throw "未找到生成的备份文件: $BackupPath"
}

$fileInfo = Get-Item $BackupPath
if ($fileInfo.Length -ne $ExpectedBytes) {
    throw "备份文件大小异常！期望 $ExpectedBytes 字节，实际 $($fileInfo.Length) 字节。"
}
Write-Host "  [通过] 文件大小: $($fileInfo.Length) 字节 ($targetSizeLabel)" -ForegroundColor Green

$fs = [System.IO.File]::OpenRead($BackupPath)
try {
    # Check bootloader magic at 0x1000
    $fs.Position = 0x1000
    $magicByte = $fs.ReadByte()
    if ($magicByte -eq 0xE9) {
        Write-Host "  [通过] 偏移 0x1000 Bootloader Magic = 0xE9" -ForegroundColor Green
    } else {
        Write-Host ("  [警告] 偏移 0x1000 字节为 0x{0:X2}（非标准 0xE9，请复核是否正常备份）" -f $magicByte) -ForegroundColor Yellow
    }

    # Check first 64KB + 4 evenly spaced 64KB sample blocks are not all 0xFF or all 0x00
    $sampleSize = 65536
    $buf = New-Object byte[] $sampleSize
    $offsets = @(
        0,
        [Math]::Floor($ExpectedBytes * 0.25),
        [Math]::Floor($ExpectedBytes * 0.50),
        [Math]::Floor($ExpectedBytes * 0.75),
        ($ExpectedBytes - $sampleSize)
    )
    $allFFGlobal = $true
    $all00Global = $true
    foreach ($off in $offsets) {
        if ($off -lt 0 -or ($off + $sampleSize) -gt $ExpectedBytes) { continue }
        $fs.Position = [long]$off
        $read = $fs.Read($buf, 0, $sampleSize)
        $hasNonFF = $false
        $hasNon00 = $false
        for ($i = 0; $i -lt $read; $i++) {
            $b = $buf[$i]
            if ($b -ne 0xFF) { $hasNonFF = $true }
            if ($b -ne 0x00) { $hasNon00 = $true }
            if ($hasNonFF -and $hasNon00) { break }
        }
        if ($hasNonFF) { $allFFGlobal = $false }
        if ($hasNon00) { $all00Global = $false }
    }
    if ($allFFGlobal -or $all00Global) {
        $pattern = if ($allFFGlobal) { "0xFF" } else { "0x00" }
        throw "采样块全部为 $pattern，备份可能无效（请检查接线与供电）！"
    }
    Write-Host "  [通过] 采样块数据有效（非全 0xFF / 全 0x00）" -ForegroundColor Green
} finally {
    $fs.Dispose()
}

$hashObj = Get-FileHash -Path $BackupPath -Algorithm SHA256
$sha256 = $hashObj.Hash.ToLower()
$shaContent = "$sha256  $BaseName.bin"
[System.IO.File]::WriteAllText($ShaPath, "$shaContent`r`n", (New-Object System.Text.UTF8Encoding($false)))

$infoLines = @(
    "MJ WIFI 2CH Factory Flash Backup Record"
    "Timestamp      : $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
    "Port           : $SelectedPort"
    "Baud           : $Baud"
    "MAC            : $detectedMac"
    "FlashSize      : $targetSizeLabel ($SizeHex / $ExpectedBytes bytes)"
    "BackupFile     : $BaseName.bin"
    "Bootloader0x1k : 0x$('{0:X2}' -f $magicByte)"
    "SHA256         : $sha256"
    ""
    "--- esptool flash-id output ---"
    $flashIdText
)
[System.IO.File]::WriteAllText($InfoPath, ($infoLines -join "`r`n") + "`r`n", (New-Object System.Text.UTF8Encoding($true)))

Write-Host "  [通过] SHA-256: $sha256" -ForegroundColor Green
Write-Host ""
Write-Host "=== 原厂备份完成！请妥善保存以下文件 ===" -ForegroundColor Green
Write-Host "  固件镜像 : $BackupPath"
Write-Host "  校验文件 : $ShaPath"
Write-Host "  芯片记录 : $InfoPath"
Write-Host ""
Write-Host "下一步：如仍在下载模式，可直接执行：" -ForegroundColor Cyan
Write-Host "  .\scripts\flash_pin_probe.ps1 -Port $SelectedPort -NoReset" -ForegroundColor White
