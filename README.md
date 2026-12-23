# MJGate — 米家巴拜双键智能开关 (`babai.switch.202s` / `MJ WIFI 2CH`) 门控改装项目

将接入米家生态的 **巴拜（babai）Ai 智能二键开关（WiFi 双模版，型号 `babai.switch.202s`，PCB 丝印 `MJ WIFI 2CH`）** 刷写为自研开源固件，改装为用于**家用电动门（Autogate 无源干接点短接）**的 **Wi-Fi + BLE 双模加密控制器**，并配套支持 **Android 6.0.1+ 车机与手机** 的原生 Kotlin 客户端。

> 原厂模块基于单核 **`ESP32-SOLO-1` rev v1.1**（模块屏蔽罩丝印常为 `ESP-WROOM-32D`），4 MB Flash（40 MHz DIO），板载 2 路松乐 `SRD-05VDC-SL-C` 干接点继电器与 `K1`/`K2` 实体按键。同系列 `babai.switch.201s`（单键）/ `202s`（二键）/ `203s`（三键）共用原厂固件体系（MIoT SDK `2.1.8` / ESP-IDF `v4.0.1`），具体差异请以万用表与 `pin_probe` 实测为准。

---

## ⚠️ 强电与部署安全警告

1. **强电红线**：接线、测量、备份原厂固件或 USB-TTL 刷机前，**必须彻底断开 `AC 90~250V` 与 `DC 7~32V` 供电**，仅使用 3.3V 逻辑电平串口工具。
2. **刷机前务必修改默认凭据**：公开仓库中的 [config_defaults.h](firmware/mj_gate_ctrl/src/config_defaults.h) 仅包含示例默认值（`DEFAULT_SETUP_PIN`、`DEFAULT_AP_PASS`），编译烧录到自家设备前**请务必改成你自己的强密码**；完成后尽快绑定 `Slot 0` 管理员并在 App 开启 `ttl_locked`。
3. **干接点接线**：电动门（Autogate）控制仅使用继电器的 `COM + NO` 无源干接点并联触发端；固件在 `app_main()` 第一行强制拉低/断开双路继电器，防止停电来电误开门。
4. **切勿提交敏感文件**：原厂备份 `backups/`（可能含旧设备 Token 与 Wi-Fi 凭据）、APK 签名私钥 `android_app/signing/`、`keystore.properties` 及 `secret/` 已通过 `.gitignore` 屏蔽。

---

## 核心特性

### 1. ESP32 固件（`firmware/mj_gate_ctrl`，当前 `v1.0.9`）
- **单核适配 & 防变砖双 OTA**：基于 PlatformIO + `pioarduino/platform-espressif32`（ESP-IDF v5.5.6，`board = esp32-solo1`，`CONFIG_FREERTOS_UNICORE=y`）；双 `ota_0`/`ota_1` 分区（各 1.81 MB），新固件启动稳定 10 秒才固化，异常自动回滚。
- **全模式安全继电器引擎**（每路独立可配，默认 Autogate `500 ms` 点动）：
  - 点动（`INCHING`，`100~60000 ms`，含防连击冷却）
  - 自锁（`LATCH`，可配通电超时与上电策略 `FORCE_OFF`/`RESTORE`/`ON`）
  - 按住吸合松开断（`MOMENTARY_HOLD`，`300 ms` 保活 + `800 ms` Deadman 断线即断）
  - 双路互锁（`INTERLOCK`，含死区延时）
  - 通道延时联动（`LINKAGE`）与倒计时自动关（`COUNTDOWN`）
- **应用层端到端加密 + 16 槽位电子钥匙**：
  - 不依赖兼容性差的 Android 系统蓝牙配对，**BLE / LAN / SoftAP 统一运行 `MJGate Crypto v1`**（`AES-128-GCM` + 12B 一次性随机挑战 Nonce + 递增 Counter 防重放 + 5 次失败退避锁定）；
  - `Slot 0` 为 Owner `ADMIN`（需物理长按 `K1` 3 秒开配对窗 + Setup PIN 首次绑定），`Slot 1..15` 支持独立名称、角色（`ADMIN` / `USER`）、`MJG1:` 二维码/口令分发与精准吊销；
  - 64 条本地环形审计日志，来源区分 `LAN` / `BLE` / `AP` / `REM` / `MQTT` / `BTN` / `TTL` / `LINK`。
- **四层无感容灾链路**：
  1. **Wi-Fi 局域网直连**（mDNS `mjgate.local` + 固定静态 IP）
  2. **BLE 蓝牙常驻直连**（NimBLE，兼容 Android 6.0.1 `MTU=23` 分包，不断车机 4G/热点）
  3. **断网自动拉起 WPA2 加密 SoftAP**（默认 `192.168.4.1`，附带仅限局域网/SoftAP 访问的离线零 CDN 应急控制网页与 Captive DNS）
  4. **Cloudflare Tunnel 远程 HTTPS 直连**（零 Nginx，`CONFIG_HTTPD_MAX_REQ_HDR_LEN=4096`，代理来源自动屏蔽 `/api/pair/bind` 与应急网页）+ **Home Assistant MQTT 自动发现**（10 个实体 + 爆破锁定告警）。
- **板载 3 路 `LEDC` 1 kHz PWM 状态灯**（`GPIO 19` CH1、`GPIO 18` CH2、`GPIO 16` 双蓝灯系统状态呼吸/闪烁，支持 `led_demo` 9 秒轮播预览）。
- **管理员专属 OTA**：支持局域网 / SoftAP / Cloudflare Tunnel 静态 IP 或远程域名直传 `.bin`（流式 SHA-256 校验），以及 `ota_url` 拉取升级。
- **外设策略**：板载 433MHz 固定码射频模块默认关闭（防克隆）；`K1`/`K2` 支持本地短按触发、`K1` 长按 3s 开配对窗+热点、`K2` 长按 10s 恢复出厂，并可在 App 锁定实体按键与 TTL 串口。

### 2. Android 6.0.1+ 原生配套 App（`android_app`，`v1.9.1`）
- 原生 Kotlin + ViewBinding，`minSdk = 23`（兼容老旧 Android 6.0.1 车机）、`targetSdk = 35`，零 Google Play 服务依赖，Release APK 启用 **v1 + v2 双签名**。
- **车机专属适配**：横屏大按钮防眩光 `CarDashboardActivity`、TTS 语音播报、靠近家门悬浮快捷条（`ProximityService`）、桌面小组件（`GateWidgetProvider`）、开放方控/语音/Tasker 广播接口（`com.mjgate.action.TRIGGER`）、硬件能力自检诊断页（自动检测老车机蓝牙/BLE 可用性并降级）。
- **API 23 兼容强化**：`WifiManager` 静默切加密 SoftAP + 绑定 Wi-Fi `Network` 防 4G 抢占；内置 `remote_ca_bundle.pem` 解决老系统访问 Cloudflare / Let's Encrypt HTTPS 根证书缺失问题。
- **完整管理端（仅 `ADMIN` 可见）**：继电器 6 模式与联动、16 槽位钥匙管理与二维码/口令分享（含反向扫码、BLE/经典蓝牙/LAN 辅助传输）、网络/Cloudflare/MQTT 配置、地图地理围栏、审计日志、OTA 升级中心。
- **可选门口摄像头预览**：原生 Media3（ExoPlayer）对接 OpenWrt `go2rtc` 的 fMP4 双码流（默认关闭以防老设备卡顿）。

---

## 硬件引脚对照（`MJ WIFI 2CH` / `babai.switch.202s` 实测）

原厂固件提取信息显示其对应 `babai.switch.202s`（与 `201s` / `203s` 共用固件体系）；本仓库实际使用的 `MJ WIFI 2CH` 双路板卡经 `pin_probe` 实测锁定如下（见 [board_pins.h](firmware/mj_gate_ctrl/src/board_pins.h)）：

| 功能 | 实测 GPIO | 有效电平 / 备注 |
| :--- | :---: | :--- |
| `RELAY1_PIN`（CH1 左继电器） | `GPIO 21` | **高电平吸合**，非 Strapping 脚 |
| `RELAY2_PIN`（CH2 右继电器） | `GPIO 23` | **高电平吸合**，非 Strapping 脚 |
| `BTN_K1_PIN`（上按键 K1） | `GPIO 34` | 低电平有效，只读脚（外部上拉） |
| `BTN_K2_PIN`（下按键 K2） | `GPIO 32` | 低电平有效（外部上拉） |
| `LED_CH1_PIN`（左横向指示灯） | `GPIO 19` | 高电平亮，1 kHz `LEDC` PWM |
| `LED_CH2_PIN`（右横向指示灯） | `GPIO 18` | 高电平亮，1 kHz `LEDC` PWM |
| `LED_STATUS_PIN`（中间双竖蓝灯） | `GPIO 16` | 高电平亮，1 kHz `LEDC` PWM |
| `LED_UNUSED_PIN` | `GPIO 17` | 此双键板型无可见 LED，保持高阻输入 |
| `RF433_RX_PIN` | `-1`（禁用） | 固件默认禁用防固定码克隆 |

> **排针提示**：该板卡中左侧 4 针黑色排针实测**不是**串口烧录口（为 `GND` 与外接墙面开关口）。刷机需从底部 `GND`/`+5V` 排针供电，并在 ESP32 模组底边焊接 `IO0`、`TXD0`、`RXD0` 临时飞线。

---

## 目录结构

```text
.
├── firmware/
│   ├── pin_probe/                           # 交互式串口 GPIO 探测固件
│   └── mj_gate_ctrl/                        # 主固件（含 vendored components/mdns v1.16.1）
├── android_app/                             # Android 6.0.1+ (API 23~35) 原生 Kotlin 工程
├── scripts/                                 # 备份/恢复/烧录/串口/Web 内嵌构建/端到端校验脚本
├── IMPLEMENTATION_PLAN.md                   # 初始设计方案归档
└── .gitignore
```

---

## 快速开始

### 1. 备份原厂固件与探测引脚（新板必做）
```powershell
.\scripts\backup_factory.ps1 -ListPorts
.\scripts\backup_factory.ps1 -Port COMx
.\scripts\flash_pin_probe.ps1 -Port COMx
.\scripts\serial_monitor.ps1 -Port COMx
```

### 2. 自定义默认凭据并编译主固件
1. 编辑 `firmware/mj_gate_ctrl/src/config_defaults.h`，修改 `DEFAULT_SETUP_PIN` 与 `DEFAULT_AP_PASS`；
2. 使用 PlatformIO（已配置 `pioarduino/platform-espressif32`）编译/烧录：
   ```powershell
   .\scripts\flash_mj_gate.ps1 -CompileOnly
   .\scripts\flash_mj_gate.ps1 -Port COMx
   ```
3. 如修改了 `firmware/mj_gate_ctrl/src/web/emergency.html`，先运行 `python .\scripts\build_web_asset.py` 重新生成 `emergency.html.gz`（内置 Node.js AES-GCM KAT 自检）。

### 3. 构建与测试 Android App
```powershell
cd android_app
.\gradlew.bat testDebugUnitTest assembleDebug
```
如要打正式签名 Release APK（兼容 Android 6.0.1 v1+v2 签名），在本地创建 `android_app/keystore.properties`（已被 `.gitignore` 忽略）：
```properties
storeFile=signing/your-release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```
再运行 `.\gradlew.bat assembleRelease`。

### 4. 协议与蓝牙端到端验证
```powershell
python .\scripts\e2e_verify.py --help
python .\scripts\ble_verify.py --help
```

---

## 安全提醒（部署前）

- 公开仓库中的 `firmware/mj_gate_ctrl/src/config_defaults.h` 与测试脚本含示例默认配对码/热点密码；在真实门禁环境中请务必修改并在 App 中定期轮换密钥。
- `com.mjgate.action.TRIGGER` 广播接收器默认未设置校验 Token，建议在 App「快捷入口」中配置自定义 Token 防止同机第三方 App 误触发。
- 个人部署文档（`docs/`）、原厂固件备份（`backups/`）、签名私钥（`android_app/signing/`、`keystore.properties`）及本地秘钥（`secret/`）均已通过 `.gitignore` 排除，不会上传至公开仓库。
