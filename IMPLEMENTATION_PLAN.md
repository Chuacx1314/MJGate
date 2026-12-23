# MJ WIFI 2CH 家用 Autogate 双模加密控制与 Android 车机配套方案

## 目标说明

将手头的 **`MJ WIFI 2CH`（`ESP-WROOM-32D`）** 双路继电器模块改造为面向**家用电动大门（Autogate 无源干接点短接）**的高安全、高可靠智能门控系统，并开发适配 **Android 6.0.1+ 车机与手机** 的原生配套 App，同时无缝接入你现有的 **OpenWrt + Docker Home Assistant + Cloudflare One** 网络环境。

### 硬件识别总览

| 硬件要素 | 实拍识别结果 | 工程设计含义 |
| :--- | :--- | :--- |
| **主控芯片** | 米家生态 **`babai.switch.202s`**（丝印 `MJ WIFI 2CH` / `ESP-WROOM-32D`，实测为 **单核 `ESP32-SOLO-1` rev v1.1**，4MB Flash / 40MHz DIO） | 支持 Wi-Fi + BLE 4.2 + 硬件 `mbedtls` AES/SHA；固件需用 `pioarduino` **`esp32-solo1`（`CONFIG_FREERTOS_UNICORE=y`）** 编译；可在 OpenWrt/主路由中按 MAC 绑定固定静态 IP |
| **继电器** | 2× 松乐 `SRD-05VDC-SL-C`（NO / COM / NC） | 使用 `COM + NO` 无源干接点并联到 Autogate 触发端；**默认安全点动，上电绝对断开防误开门** |
| **供电接口** | AC 90~250V / DC 7~32V / `+5V & GND` | 可由电动门控制箱 12V/24V 直流或 220V 供电；**刷机时严禁接 AC 强电** |
| **板载外设** | `K1`/`K2` 实体按键 + 433MHz 射频接收模块 | 433MHz **默认关闭**防止固定码被克隆（管理员可在 App 开启学习）；`K1`/`K2` 支持本地控制、长按配对/复位及 App 锁定 |
| **烧录接口** | 无独立串口排针（中左侧 4 针排针实测为外接按键口：`1/2=GND`、`3/4=外接开关 3.28V`） | 刷机从底部 `+5V`/`GND` 供电，并在 ESP32 底边焊 `TXD0`/`RXD0`/`IO0` 临时飞线（刷完支持 OTA 后可拆线）；Phase 1 已完成原厂备份与 GPIO 探测 |

---

## 系统架构与通信设计

### 四层无感容灾通信架构

```mermaid
flowchart TD
    subgraph Clients["控制端"]
        Car["Android 6.0.1+ 车机 App\n(横屏大按钮 / 靠近弹窗 / 小组件 / Intent)"]
        Phone["管理员 / 家人手机 App\n(竖屏控制 / 钥匙分发 / 配置 / OTA)"]
        HA["Home Assistant (OpenWrt Docker)\n(MQTT 自动发现 / 自动化 / 审计)"]
    end

    subgraph Transports["四层容灾链路"]
        T1["1. Wi-Fi 局域网直连\n(mDNS + 固定静态 IP / Cloudflare One)"]
        T2["2. BLE 蓝牙常驻直连\n(NimBLE 轻量栈, 不断车机 4G/热点)"]
        T3["3. 断网加密 SoftAP 热点\n(WPA2-PSK, 6.0.1 静默切网)"]
        T4["4. HA MQTT / 可选外网触发\n(内网 Mosquitto Broker)"]
    end

    subgraph ESP["ESP-WROOM-32D 门控固件"]
        Crypto["应用层统一加密网关\nChallenge-Nonce + AES-128-GCM + 16槽位钥匙 + RBAC"]
        Engine["全模式安全继电器引擎\n点动 / 自锁 / 长按死人开关 / 互锁 / 联动 / 倒计时"]
        OTA["管理员防变砖双分区 OTA\nIP 直传 / URL 拉取 + SHA-256 + 自动回滚"]
        HW["硬件抽象层\nRelay1/2 + K1/K2 + LED + 可选 433MHz"]
    end

    Car --> T1 & T2 & T3 & T4
    Phone --> T1 & T2 & T3 & T4
    HA <--> T4

    T1 & T2 & T3 --> Crypto
    T4 --> Engine
    Crypto --> Engine
    Crypto --> OTA
    Engine --> HW
```

### 业界标准安全与密钥分发流程（统一覆盖 BLE / Wi-Fi / SoftAP）

不依赖兼容性差的 Android 系统级蓝牙配对（Bonding），将加密与权限控制全部做到**应用层**：

```mermaid
sequenceDiagram
    participant App as 车机 / 手机 App (持有 Slot N 密钥)
    participant ESP as ESP32 门控板 (NVS 16 槽位钥匙库)

    App->>ESP: 1. 请求挑战码 (GET /api/challenge 或 BLE READ)
    ESP-->>App: 2. 返回一次性 12B 随机 Nonce (15秒有效, 用完即毁)
    Note over App: 组装指令 {cmd, ch, slot_id, counter}<br/>用 Slot Key + Nonce 做 AES-128-GCM 加密与认证
    App->>ESP: 3. 发送加密帧 (Header + Ciphertext + 16B Tag)
    Note over ESP: 校验: 槽位有效 → Nonce未复用 → GCM Tag通过<br/>→ Counter递增 → RBAC权限匹配 (Admin/User)
    ESP->>ESP: 4. 执行动作并写入审计日志 & 上报 HA MQTT
    ESP-->>App: 5. 返回 AES-128-GCM 加密回执 (当前状态/日志)
```

---

## 需要用户确认的关键事项

> [!CAUTION]
> **强电与烧录安全红线**：接入 USB-TTL 烧录器备份或刷机时，**必须彻底断开 AC 90~250V 市电输入**，仅使用 USB-TTL 的 `3.3V`（或外部隔离 `5V`）供电，避免高压串入电脑主板或触电。

> [!IMPORTANT]
> **本地开发环境已探测就绪，但有 2 个实施前须知**：
> 1. 你的电脑已安装 `Android SDK (30~37)`、`Android Studio JBR (OpenJDK 21.0.8)`、`esptool` 以及 `Arduino15\packages\esp32\3.3.11`（含 `ArduinoJson`、`PubSubClient`）。编译 ESP32 固件只需补充轻量 CLI（`arduino-cli`）与 2 个库（`NimBLE-Arduino`、`rc-switch`），无需重复下载 1GB 工具链。
> 2. **硬件引脚需分步确认**：由于 PCB 背面无丝印，我们在 **Phase 1** 会先交付**原厂固件备份脚本 + 串口引脚交互探测固件**。你可以在完全确认 `Relay1/2`（及高/低电平有效）、`K1/K2`、`LED`、`433MHz` 的真实 GPIO 并填回 `board_pins.h` 后，再把主固件刷上板子；**Phase 2（主固件）与 Phase 3（Android App）的代码可以先一并开发并完成本地编译自测**，不阻塞进度。

> [!WARNING]
> **Android 6.0.1 车机蓝牙与 TLS 兼容策略**：
> - 如果实车测试发现车机蓝牙芯片被原厂电话模块独占（标准 Android BLE 不可用），App 的「硬件诊断页」会立刻给出明确提示，并自动将车机主链路回落到 **Wi-Fi 局域网 / 6.0.1 静默切连加密 SoftAP / HA 远程**，不卡死、不报错。
> - Android 6.0.1 缺少新版根证书，App 会内置兼容证书链（如 ISRG Root X1）并开启 TLS 1.2，确保老车机也能正常通过 HTTPS 访问外网 HA；**Cloudflare One 内网 OTA 则直接走已保存的 ESP32 静态内网 IP**（不依赖跨 VPN 失效的 mDNS）。

---

## 详细实施方案与目录规划

整个工程位于工作区根目录下，分为 4 个独立清晰的子模块：

```text
<repo-root>/
├── docs/                          # 接线与烧录指南、协议规范、OpenWrt/HA 配置示例
├── scripts/                       # PowerShell 备份/编译/烧录辅助脚本
├── firmware/
│   ├── pin_probe/                 # [Phase 1] 串口交互式 GPIO 探测固件
│   └── mj_gate_ctrl/              # [Phase 2] 生产级双模加密门控主固件
└── android_app/                   # [Phase 3] Android 6.0.1+ (minSdk 23) 原生 Kotlin 车机/手机 App
```

---

### 模块一：硬件摸底、原厂备份与 GPIO 探测（Phase 1）

#### [NEW] [HARDWARE_FLASHING_GUIDE.md](docs/HARDWARE_FLASHING_GUIDE.md)
- 提供 `ESP-WROOM-32D` 屏蔽罩外露焊盘标准管脚图（Pin 1 `GND`、Pin 2 `3V3`、Pin 3 `EN`、Pin 25 `IO0`、Pin 34 `RXD0`、Pin 35 `TXD0`），指导你用万用表蜂鸣档在 30 秒内测出板卡中左侧 4 针黑色公排针的每一根引脚定义。
- 说明如何通过拉低 `IO0` 进入下载模式、读取 `esptool flash_id` 确认 Flash 容量（4MB/8MB）。

#### [NEW] [backup_factory.ps1](scripts/backup_factory.ps1)
- 自动调用本地 `esptool` 完成两步：
  1. 读取芯片型号、MAC 与 Flash 容量；
  2. 完整备份原厂 4MB 固件至 `backups/factory_backup_<timestamp>.bin` 并输出 SHA-256 校验值（随时可一键刷回原厂）。

#### [NEW] `firmware/pin_probe/src/main.cpp`
- 安全串口探测工具（`115200` 波特率），专门规避内部 Flash 引脚（GPIO 6~11）：
  - `scan_in`：实时监听所有安全输入 GPIO（含 34/35/36/39），按下 `K1`/`K2` 或按 433MHz 遥控器时直接打印跳变的 GPIO 编号；
  - `pulse <gpio> <high|low> <ms>`：对单个候选 GPIO 输出短暂脉冲（如 300ms）后立即恢复高阻/反向态，听继电器“咔哒”声或看 LED 闪烁，精确锁定 `RELAY1`、`RELAY2`、`STATUS_LED` 以及**高电平触发 vs 低电平触发**；
  - `boot_check`：检查候选继电器引脚是否为上电敏感 Strapping 引脚（GPIO 0/2/5/12/15），并打印上电风险提示。

---

### 模块二：ESP32 生产级双模加密门控固件（Phase 2）

基于 **PlatformIO + `pioarduino/platform-espressif32`（`55.03.313`，`board = esp32-solo1`，`CONFIG_FREERTOS_UNICORE=y`）**（ESP-IDF v5.5.6 + Arduino-ESP32 3.3.13）+ **`NimBLE-Arduino`** + **`ArduinoJson`** + **`PubSubClient`** + **`rc-switch`** 开发，全部 C++ 模块化拆分：

#### [NEW] [partitions.csv](firmware/mj_gate_ctrl/partitions.csv)
针对 4MB Flash 定制双 OTA 防变砖分区表：
```csv
# Name,   Type, SubType, Offset,   Size,     Flags
nvs,      data, nvs,     0x9000,   0x5000,
otadata,  data, ota,     0xe000,   0x2000,
app0,     app,  ota_0,   0x10000,  0x1D0000,
app1,     app,  ota_1,   0x1E0000, 0x1D0000,
coredump, data, coredump,0x3B0000, 0x10000,
```
> 每个 OTA 分区约 **1.81 MB**，搭配精简 `NimBLE` 栈可宽裕容纳 Wi-Fi + BLE + HTTP + MQTT + mbedtls，且支持固件启动自检通过后才调用 `esp_ota_mark_app_valid_cancel_rollback()` 确认版本，否则自动回滚旧分区。

#### [NEW] [board_pins.h](firmware/mj_gate_ctrl/src/board_pins.h)
- 集中定义 Phase 1 实测确认的引脚：`RELAY1_PIN = 21`（左/CH1）、`RELAY2_PIN = 23`（右/CH2）、`RELAY_ACTIVE_LOW = false`（高电平触发，均非 Strapping 脚）、`BTN_K1_PIN = 34`（低有效，只读脚必须用 `INPUT`）、`BTN_K2_PIN = 32`（低有效）、`LED1_PIN = 19`（左灯，高亮）、`LED2_PIN = 18`（右灯，高亮）、`LED_ACTIVE_LOW = false`、`RF433_RX_PIN = -1`（暂未探测/默认禁用）。

#### [NEW] [crypto_auth.h](firmware/mj_gate_ctrl/src/crypto_auth.h) / `.cpp` & [key_store.h](firmware/mj_gate_ctrl/src/key_store.h) / `.cpp`
- **16 槽位电子钥匙库（持久化在 ESP32 NVS）**：
  - `Slot 0`：**Owner Admin**（仅通过物理长按 `K1` 3 秒开启 60 秒配对窗 + 烧录预设安装码激活）。
  - `Slot 1..15`：支持 `ADMIN` 或 `USER` 角色，每槽位保存独立 128-bit AES 密钥、可读名称（如“主车机”“妈妈手机”）、递增防重放 Counter、调用计数。
- **统一加密协议（Wi-Fi / SoftAP / BLE 共用）**：
  - `mbedtls_gcm_context` 硬件加速 **AES-128-GCM**；
  - 每次指令前获取一次性 12 字节硬件真随机 Nonce（`esp_fill_random`，15 秒 TTL，消费即失效）；
  - 严格 **RBAC 权限校验**：
    - `USER`：仅允许触发继电器、查询状态、心跳保活（长按模式）；
    - `ADMIN`：拥有全部权限（继电器模式配置、Wi-Fi/SoftAP/MQTT 配置、433MHz/K1K2 开关、钥匙增删吊销、查看审计日志、**IP / URL OTA 升级**）；
  - 暴力破解防护：连续 5 次验签失败自动触发退避锁定（10s → 30s → 120s）并向 HA 推送异常告警。

#### [NEW] [relay_engine.h](firmware/mj_gate_ctrl/src/relay_engine.h) / `.cpp`
- **上电绝对安全**：在 `setup()` 最首行初始化继电器引脚为**强制断开态**（绝不先拉低再拉高造成毛刺），并启用硬件看门狗。
- **全模式状态机（每路独立可配，出厂默认 Autogate 点动 500ms）**：
  1. `INCHING`（点动）：可调 `100ms ~ 60000ms`，带**防连击保护间隔**（如默认 800ms，防止手抖连点两下把刚开的门急停）；
  2. `LATCH`（自锁）：开关翻转，支持上电状态策略（默认 `FORCE_OFF` / `RESTORE` / `ON`）与最大通电超时保护 `max_on_sec`；
  3. `MOMENTARY_HOLD`（长按吸合、松开即断）：带 **Deadman 断线保护**（App 每 300ms 发送保活帧，一旦蓝牙/Wi-Fi 失联超过 800ms 强制立即断开继电器）；
  4. `INTERLOCK`（双路互锁）：吸合一路前先强制断开另一路并等待可配置死区延时（默认 250ms）；
  5. `LINKAGE`（通道联动）：支持“触发 CH1 时同步/延时 X 秒自动触发 CH2（可选再倒计时关 CH2）”；
  6. `COUNTDOWN`（倒计时关）：吸合指定秒数后自动断开。
- **审计日志环形缓冲**：本地保留最近 64 条开门/配置/异常记录（时间/运行秒数、操作者槽位名、通道、动作、来源链路 `LAN/BLE/AP/MQTT/BTN/RF`）。

#### [NEW] [net_manager.h](firmware/mj_gate_ctrl/src/net_manager.h) / `.cpp` & [ble_service.h](firmware/mj_gate_ctrl/src/ble_service.h) / `.cpp`
- **Wi-Fi STA + 断网自动加密 SoftAP (`WIFI_AP_STA`)**：
  - 正常连接家庭路由器，注册 mDNS `mjgate.local` (`_mjgate._tcp`) 并支持固定静态 IP；
  - 检测到 STA 断线超过阈值（默认 20 秒，可调）→ 自动拉起 **WPA2-PSK 加密 SoftAP**（默认 `MJGate-<后4位>`，自定义高强度密码，网关固定 `192.168.4.1`）；
  - SoftAP 运行期间后台每 30 秒静默尝试重连家庭 Wi-Fi（有客户端执行命令时自动避让不掉线）；家庭 Wi-Fi 恢复且无 SoftAP 客户端 60 秒后自动关闭热点（也支持管理员设为“热点常开备用”或长按 `K1` 手动唤起）。
- **轻量常驻 BLE (`NimBLE-Arduino`)**：
  - 广播紧凑 Manufacturer Data（仅含设备哈希 + 网络状态位，**零明文敏感信息**），供车机/手机按 RSSI 距离无感发现；
  - 实现**分包协议（兼容老安卓 6.0.1 固定 MTU=23 字节）**，保证完整 AES-GCM 帧在任何老手机/老车机上稳定收发。

#### [NEW] [mqtt_ha.h](firmware/mj_gate_ctrl/src/mqtt_ha.h) / `.cpp` & [ota_manager.h](firmware/mj_gate_ctrl/src/ota_manager.h) / `.cpp` & [peripherals.h](firmware/mj_gate_ctrl/src/peripherals.h) / `.cpp`
- **Home Assistant MQTT 自动发现**：对接你 OpenWrt Docker 里的 Mosquitto，自动生成：
  - `button`（CH1 / CH2 触发）、`switch`（自锁模式状态）、`sensor`（Wi-Fi RSSI、当前链路模式、最近触发人、触发通道、固件版本、运行时间）。
- **管理员专属防变砖 OTA**：
  - `POST /api/ota/upload`：支持管理员通过局域网 IP、**Cloudflare One 内网静态 IP** 或 SoftAP 直接流式上传 `.bin` + 校验 `SHA-256`；
  - `POST /api/ota/url`：管理员可下发内网/HTTPS 固件链接 + `SHA-256` 由 ESP32 主动拉取；
  - 启动后连续稳定运行 10 秒才标记新分区有效，任何异常重启自动回退旧固件。
- **K1/K2 与 433MHz**：
  - `K1`/`K2` 短按本地触发（受管理员 `button_lock` 开关控制），`K1` 长按 3 秒开 60 秒配对窗并唤醒热点，`K2` 长按 10 秒恢复出厂；
  - `433MHz` 默认禁用，管理员开启后可在 App 里执行 15 秒遥控学习与清码。

---

### 模块三：Android 6.0.1+ / iOS 14+ 跨平台 App 规范与配套端（Phase 3）

> 完整字节级通信协议、KAT 测试向量、HTTP/BLE/OTA 接口与 iOS/Android 适配规范已独立成稿：[APP_PROTOCOL_SPEC.md](docs/APP_PROTOCOL_SPEC.md)（可直接交给负责 App 与 UI 设计的 Agent 实现）。

使用本机已有的 **Android SDK + JBR 21** 构建轻量级原生 Kotlin 项目（**`minSdk = 23` / Android 6.0.1**，`targetSdk = 35`，XML ViewBinding，无 Google 服务依赖，支持 `armeabi-v7a` + `arm64-v8a`）。

#### 核心模块清单 (`android_app/app/src/main/java/com/mjgate/`)

- **[NEW] `crypto/GateCrypto.kt` & `model/ShareToken.kt`**
  - 实现与 ESP32 完全一致的 **AES-128-GCM** 挑战-应答封装、递增 Counter 持久化、以及 `MJG1:<base64>` 钥匙分享口令编解码 + 二维码生成/扫码导入（内置轻量离线 ZXing，不依赖谷歌扫码）。
- **[NEW] `transport/TransportRouter.kt`（四层智能路由核心）**
  - 按优先级自动选择最优可用链路，并实时反馈给 UI 徽标：
    1. `LanHttpTransport`：局域网 mDNS 自动发现 + **保存的固定静态 IP 直连**（开启 **Cloudflare One** 回到内网时自动走静态 IP，支持远程控制与管理员 OTA！）；
    2. `BleGattTransport`：支持 MTU=23 自动分包重组、断线重连与信号强度 RSSI 监测；启动时自动检测设备 BLE 能力，若车机蓝牙被阉割则安全降级不崩溃；
    3. `SoftApHelper`：双轨 API 切网——**Android 6.0.1~9 (API 23~28) 使用 `WifiManager` 静默切换至加密 SoftAP 并支持开完自动切回**；Android 10+ 使用 `WifiNetworkSpecifier`；所有请求强制通过 `Network.socketFactory` / `bindProcessToNetwork` 绑定到 Wi-Fi 网卡，**彻底避免车机 4G 流量抢占导致 `192.168.4.1` 不通**；
    4. `HaRemoteTransport`（可选）：支持填 HA 地址 + 长期令牌远程触发，内置 `ISRG Root X1` 证书兼容层解决 Android 6.0.1 TLS 握手失败问题。
- **[NEW] `ui/CarDashboardActivity.kt` & `ui/MainActivity.kt`（车载/手机自适应界面）**
  - 横屏/车机模式：深色高对比度防眩光大按钮（半屏 1 个巨型触发区），支持点按与长按保活，触发后带 **TTS 语音/音效播报**（“大门已触发”），顶部显示实时链路状态（`LAN` / `BLE` / `加密热点` / `HA`）。
  - 手机/管理员模式：集成 **管理员控制台**（仅 `ADMIN` 角色可见）——继电器模式与联动配置、16 槽位钥匙发放（二维码/口令复制）与一键吊销、审计日志列表、网络/SoftAP/MQTT 设置、433MHz 与实体键锁管理、**管理员 OTA 升级中心**（选 `.bin` 算 SHA-256 直传 IP 或输 URL 升级）、**车机硬件自检诊断页**。
- **[NEW] `service/ProximityService.kt`（靠近家门自动弹窗）**
  - 轻量后台服务（可开关）：当 BLE 扫描到绑定门控信号强于阈值，或车机连上家里 Wi-Fi / 门控 SoftAP 时，在导航界面上层弹出**简洁大号悬浮快捷条**（`[开大门] [开单扇门] [忽略]`），带防重复触发冷却期（如 90 秒）和自动超时收起。
- **[NEW] `widget/GateWidgetProvider.kt` & `receiver/GateIntentReceiver.kt`（小组件 + 开放接口）**
  - 桌面 2×1 / 4×1 快捷小组件，支持车机桌面一键开门；
  - 开放标准 Intent 广播接口 `com.mjgate.action.TRIGGER`（支持 `channel=1|2` 与本地可选防滥用 `token`），可直接绑定车机方控学习按键、车机语音助手或 Tasker。

---

### 模块四：联调与 OpenWrt / HA 集成文档（Phase 4）

#### [NEW] [OPENWRT_HA_SETUP.md](docs/OPENWRT_HA_SETUP.md)
- OpenWrt/主路由按 MAC 分配 DHCP 静态 IP 配置步骤；
- Docker Mosquitto + Home Assistant MQTT 自动发现验证步骤；
- Cloudflare One (WARP) 回到内网后使用 App 管理员直连静态 IP 远程 OTA 升级的操作流程。

---

## 验证与测试计划

### 自动化测试（本机无硬件也可立即跑通）
1. **ESP32 固件编译验证**：
   - 使用 `arduino-cli compile --fqbn esp32:esp32:esp32 --build-property build.partitions=partitions.csv` 编译 `firmware/pin_probe` 与 `firmware/mj_gate_ctrl`，确认零错误、Flash 占用 < 75%（单 OTA 分区 1.81MB 以内）、RAM 静态占用健康。
2. **协议加密与逻辑单元测试**：
   - 在 Android JVM 侧执行 `./gradlew testDebugUnitTest`（使用 `C:\Program Files\Android\Android Studio\jbr` JDK 21），覆盖：
     - AES-128-GCM 加密/解密与已知测试向量（与 ESP32 C++ 侧测试向量双向对齐，确保跨语言字节级一致）；
     - 挑战码 Nonce 防重放、Counter 递增校验、RBAC 权限拦截（普通用户被拒绝调用配置与 OTA）；
     - 钥匙分享 Token (`MJG1:...`) 编解码往返校验；
     - BLE MTU=23 分包与重组边界测试；
     - 继电器模式配置校验（互锁死区、点动范围）。
3. **Android APK 构建验证**：
   - 执行 `./gradlew assembleDebug` 与 `lintDebug`，验证 `minSdk = 23` 兼容性（无未加版本判断的高 API 调用），输出可安装的通用 APK。

### 硬件与实车手工验收清单（刷机与上车阶段）
1. **阶段 1（备份与摸底）**：断 AC 强电 → 接 USB-TTL → 跑 `backup_factory.ps1` 拿到 4MB 原厂备份 → 刷 `pin_probe` 确认 `RELAY1/2`、`K1/K2`、`LED`、`433MHz` 精确 GPIO 与有效电平 → 更新 `board_pins.h`。
2. **阶段 2（上电与安全回归）**：刷入主固件 → 反复插拔供电 10 次验证继电器**零误吸合** → 用第三方 BLE 工具发送重放包/伪造包确认全部被拒、连续错 5 次触发退避锁定。
3. **阶段 3（四层链路与模式测试）**：
   - 测试点动（500ms）、防连击、自锁、长按断线自动松开、双路互锁、延时联动；
   - 拔掉家里路由器网线 → 20 秒内自动出现 WPA2 加密 SoftAP → App 连上热点成功开门 → 插回网线自动恢复 STA；
   - 验证 Home Assistant MQTT 自动发现实体与操作日志。
4. **阶段 4（Android 6.0.1 车机实测 + Cloudflare One OTA）**：
   - 在 6.0.1 车机安装 APK → 打开“硬件自检页”确认 BLE 支持状态与静默切 SoftAP 能力 → 测试靠近自动弹窗、小组件与 Intent 触发；
   - 管理员用手机切出 4G 并开启 **Cloudflare One** 回到内网 → 通过静态 IP 给门控板完成一次完整 OTA 升级并确认版本号递增、配置与 16 槽位钥匙无丢失；验证普通用户钥匙界面**完全看不到且无法调用** OTA 与管理接口。
