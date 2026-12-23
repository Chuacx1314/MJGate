[CmdletBinding()]
param(
    [string]$Port,
    [int]$Baud = 115200
)

[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = "Stop"

function Find-Python {
    $preferred = Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\python.exe"
    if (Test-Path $preferred) { return $preferred }

    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    throw "未找到 Python（需要 pyserial 模块）。"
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
        Write-Host "未检测到可用的 USB-TTL 串口（蓝牙串口已自动跳过）。" -ForegroundColor Red
        exit 1
    }
    if ($usbPorts.Count -eq 1) {
        return $usbPorts[0].Port
    }
    Write-Host "检测到多个可用串口:" -ForegroundColor Cyan
    foreach ($p in $usbPorts) {
        Write-Host ("  {0,-6} {1}" -f $p.Port, $p.Name) -ForegroundColor Green
    }
    $pick = Read-Host "请输入要连接的串口号（输入 q 取消）"
    if ($pick -match '^[qQ]$' -or [string]::IsNullOrWhiteSpace($pick)) { exit 0 }
    return $pick.Trim().ToUpper()
}

$Python = Find-Python
$PortList = Get-SerialPortList
$SelectedPort = Select-SerialPort -RequestedPort $Port -PortList $PortList

Write-Host "=== MJ WIFI 2CH 串口监视器 ===" -ForegroundColor Cyan
Write-Host "Python : $Python"
Write-Host "串口   : $SelectedPort @ $Baud bps (DTR=0, RTS=0 避免误复位)"
Write-Host "退出键 : Ctrl + ]" -ForegroundColor Yellow
Write-Host "常用命令: help | info | boot_check | scan_in | scan_in pullup | rf_watch <gpio> | sweep high 300" -ForegroundColor DarkGray
Write-Host "---------------------------------------------------------------"

& $Python -m serial.tools.miniterm $SelectedPort $Baud --dtr 0 --rts 0 --eol LF --echo
