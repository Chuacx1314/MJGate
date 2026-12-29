import MJGateCore
import SwiftUI
import UIKit

struct NetworkConfigView: View {
    @Environment(AppModel.self) private var appModel

    @State private var initialProfile: GateDeviceProfile?
    @State private var loadedNet: NetConfigModel?
    @State private var loadedMqtt: MqttConfigModel?
    @State private var loadedStaticDns = ""
    @State private var initialSnapshot = NetworkFormState()
    @State private var form = NetworkFormState()
    @State private var currentStaIp = "未获取"
    @State private var mqttConnected = false

    @State private var showCfAccess = false
    @State private var showCfGuide = false
    @State private var homeWifis: [HomeWifiEntry] = []
    @State private var manualWifiInput = ""

    @State private var syncState: AdminSyncState = .idle
    @State private var saveState: SaveButtonState = .idle
    @State private var feedbackText: String?
    @State private var feedbackIsError = false
    @State private var saveResetTask: Task<Void, Never>?

    var body: some View {
        Form {
            Section {
                SyncStatusBanner(state: syncState) {
                    Task { await loadRemote() }
                }
            }

            if let feedbackText {
                Section {
                    Label(feedbackText, systemImage: feedbackIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                        .font(.footnote)
                        .foregroundStyle(feedbackIsError ? Color.mjCoral : Color.mjSage)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            // Wi-Fi & IP
            Section("局域网 Wi-Fi 与 IP") {
                Toggle("启用 Wi-Fi 连接", isOn: $form.wifiEnabled)
                    .tint(.mjSage)
                LabeledContent("当前 IP", value: currentStaIp)
                TextField("Wi-Fi 名称（2.4GHz SSID）", text: $form.wifiSsid)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                SecureField("Wi-Fi 密码（留空则不修改）", text: $form.wifiPass)

                Toggle("使用 DHCP 自动获取 IP", isOn: $form.dhcp)
                    .tint(.mjSage)
                if !form.dhcp {
                    TextField("静态 IP", text: $form.ip).keyboardType(.numbersAndPunctuation)
                    TextField("网关地址", text: $form.gw).keyboardType(.numbersAndPunctuation)
                    TextField("子网掩码", text: $form.mask).keyboardType(.numbersAndPunctuation)
                }
                TextField("mDNS 主机名（如 mjgate.local）", text: $form.mdns)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            }

            // SoftAP & BLE Name
            Section {
                TextField("应急热点名称（SoftAP SSID）", text: $form.apSsid)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                SecureField("应急热点密码（≥8 位，留空不改）", text: $form.apPass)
                Toggle("应急热点常开", isOn: $form.apAlwaysOn)
                    .tint(.mjSage)
                HStack {
                    Text("断网开启延时 (秒)")
                    Spacer()
                    TextField("60", value: $form.apOfflineDelaySec, format: .number.grouping(.never))
                        .keyboardType(.numberPad)
                        .multilineTextAlignment(.trailing)
                        .frame(width: 80)
                }

                VStack(alignment: .leading, spacing: 4) {
                    TextField("蓝牙广播名（留空恢复默认）", text: $form.bleName)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    let bytes = form.bleName.utf8.count
                    Text("UTF-8 字节：\(bytes) / \(BleNameValidator.maxUtf8Bytes)")
                        .font(.caption2)
                        .monospacedDigit()
                        .foregroundStyle(bytes > BleNameValidator.maxUtf8Bytes ? Color.mjCoral : .secondary)
                }
            } header: {
                Text("应急热点与蓝牙广播名")
            } footer: {
                Text("蓝牙广播名热生效，App 按服务 UUID 匹配，改名不会影响自动连接。")
            }

            // Remote HTTPS (local only)
            Section {
                TextField("远程地址（如 https://gate.你的域名）", text: $form.remoteUrl)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("鉴权 Header 名（默认 X-Gate-Key）", text: $form.remoteHeaderName)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                HStack {
                    SecureField(secretHint(saved: !(initialProfile?.remoteHeaderValue.isEmpty ?? true)), text: $form.remoteHeaderValue)
                    Button("生成") {
                        let secret = Self.generateEdgeSecret()
                        form.remoteHeaderValue = secret
                        SensitivePasteboard.copy(secret, expirationSeconds: 300)
                        HapticsManager.shared.successDoublePulse()
                        setFeedback("已生成 32 位随机码并复制（5 分钟后过期），请填入 Cloudflare WAF 规则", error: false)
                    }
                    .font(.caption.weight(.semibold))
                }

                DisclosureGroup("Cloudflare Access Service Token（可选）", isExpanded: $showCfAccess) {
                    SecureField(secretHint(saved: !(initialProfile?.cfAccessClientId.isEmpty ?? true)), text: $form.cfAccessClientId)
                    SecureField(secretHint(saved: !(initialProfile?.cfAccessClientSecret.isEmpty ?? true)), text: $form.cfAccessClientSecret)
                }

                Button {
                    showCfGuide = true
                } label: {
                    Label("查看 Cloudflare PAR / WAF 配置指引", systemImage: "book")
                }
            } header: {
                Text("远程加密通道（仅本地保存，不重启门控网络）")
            }

            // MQTT
            Section("MQTT（可选）") {
                Toggle("启用 MQTT", isOn: $form.mqttEnabled)
                    .tint(.mjSage)
                LabeledContent("连接状态", value: mqttConnected ? "已连接" : "未连接")
                TextField("Broker 地址", text: $form.mqttHost)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                HStack {
                    Text("端口")
                    Spacer()
                    TextField("1883", value: $form.mqttPort, format: .number.grouping(.never))
                        .keyboardType(.numberPad)
                        .multilineTextAlignment(.trailing)
                        .frame(width: 80)
                }
                TextField("用户名", text: $form.mqttUser)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                SecureField("密码（留空则不修改）", text: $form.mqttPass)
                TextField("主题前缀（默认 mjgate）", text: $form.mqttPrefix)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            }

            // Home Wi-Fi rules (Android interop only on free signing)
            Section {
                HStack {
                    TextField("输入 SSID 或 BSSID", text: $manualWifiInput)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("添加") {
                        addManualWifi()
                    }
                    .disabled(manualWifiInput.trimmingCharacters(in: .whitespaces).isEmpty)
                }
                ForEach(homeWifis, id: \.self) { entry in
                    HStack {
                        Text(entry.displayLabel)
                            .font(.subheadline)
                        Spacer()
                        Button(role: .destructive) {
                            removeWifi(entry)
                        } label: {
                            Image(systemName: "trash")
                                .font(.caption)
                        }
                    }
                }
            } header: {
                Text("家庭 Wi-Fi 列表（仅跨端互通字段）")
            } footer: {
                Text("免费个人签名无法自动读取当前 Wi-Fi SSID/BSSID，此列表仅保留用于 MJG1: 与 .mjgbak 与 Android 端互通。")
            }
        }
        .navigationTitle("网络与远程通道")
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                SaveActionButton(state: saveState) {
                    Task { await saveAll() }
                }
            }
        }
        .refreshable {
            await loadRemote()
        }
        .sheet(isPresented: $showCfGuide) {
            cloudflareGuideSheet
        }
        .onAppear {
            hydrateFromLocal()
            Task { await loadRemote() }
        }
    }

    private var cloudflareGuideSheet: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text("1. Cloudflare Tunnel (PAR) 差异铁律")
                        .font(.headline)
                    Text("• gate.<你的域名>（ESP32 :80）：Disable Chunked Encoding 必须开启 ON，HTTP2 origin 关闭 OFF。\n• cam.<你的域名>（go2rtc :1984）：Disable Chunked Encoding 必须保持关闭 OFF，否则实时视频流会断死。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)

                    Text("2. WAF 放行路径")
                        .font(.headline)
                    Text("仅放行携带匹配 X-Gate-Key 的 /api/info、/api/challenge、/api/cmd、/api/ota/upload；建议对这些路径配置 Cache Rule = Bypass cache。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)

                    Text("3. Cloudflare Access（可选）")
                        .font(.headline)
                    Text("若开启 Access，Strategy 必须选 Service Auth，并在此页填入 Service Token。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .padding(24)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .scrollBounceBehavior(.basedOnSize)
            .navigationTitle("Cloudflare 配置指引")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { showCfGuide = false }
                }
            }
        }
    }

    private func secretHint(saved: Bool) -> String {
        saved ? "已保存（留空则不修改）" : "留空可选"
    }

    private func hydrateFromLocal() {
        guard let dev = appModel.store.activeDevice else { return }
        initialProfile = dev
        form.ip = dev.staticIp
        form.mdns = dev.mdnsHost
        form.apSsid = dev.apSsid
        form.remoteUrl = dev.remoteUrl
        form.remoteHeaderName = dev.remoteHeaderName
        form.remoteHeaderValue = ""
        form.cfAccessClientId = ""
        form.cfAccessClientSecret = ""
        homeWifis = dev.homeWifis
        initialSnapshot = effectiveForm(base: dev)
    }

    private func effectiveForm(base: GateDeviceProfile) -> NetworkFormState {
        var f = form
        let cleanUrl = HttpTransport.cleanBaseURL(f.remoteUrl) ?? ""
        f.remoteUrl = cleanUrl
        if cleanUrl.isEmpty {
            f.remoteHeaderValue = ""
            f.cfAccessClientId = ""
            f.cfAccessClientSecret = ""
        } else {
            if f.remoteHeaderValue.trimmingCharacters(in: .whitespaces).isEmpty {
                f.remoteHeaderValue = base.remoteHeaderValue
            }
            if f.cfAccessClientId.trimmingCharacters(in: .whitespaces).isEmpty {
                f.cfAccessClientId = base.cfAccessClientId
            }
            if f.cfAccessClientSecret.trimmingCharacters(in: .whitespaces).isEmpty {
                f.cfAccessClientSecret = base.cfAccessClientSecret
            }
        }
        if f.remoteHeaderName.trimmingCharacters(in: .whitespaces).isEmpty {
            f.remoteHeaderName = GateDeviceProfile.defaultRemoteHeader
        }
        return f
    }

    private func loadRemote() async {
        guard let dev = appModel.store.activeDevice else { return }
        syncState = .loading("正在从门控同步网络配置...")
        appModel.router.invalidateProbes(profileId: dev.id)
        do {
            let netRes = try await appModel.router.executeCommand(profile: dev, cmd: "net_get", allowSoftAp: false)
            let n = GateCommandCodec.parseNetConfig(netRes.json)
            loadedNet = n
            form.wifiEnabled = n.wifiEnabled
            form.wifiSsid = n.staSsid
            form.wifiPass = ""
            currentStaIp = (n.staIp.isEmpty || n.staIp == "0.0.0.0") ? "未获取" : n.staIp
            form.dhcp = !n.useStaticIp
            form.ip = n.staticIp.isEmpty ? dev.staticIp : n.staticIp
            form.gw = n.staticGw
            form.mask = n.staticMask
            loadedStaticDns = n.staticDns
            form.mdns = n.mdnsHost.isEmpty ? dev.mdnsHost : n.mdnsHost
            form.apSsid = n.apSsid
            form.apPass = ""
            form.apAlwaysOn = n.apAlwaysOn
            form.apOfflineDelaySec = n.apOfflineDelaySec
            form.bleName = n.bleName

            let cur2 = appModel.store.device(matching: dev.id) ?? dev
            let mqttRes = try await appModel.router.executeCommand(profile: cur2, cmd: "mqtt_get", allowSoftAp: false)
            let m = GateCommandCodec.parseMqttConfig(mqttRes.json)
            loadedMqtt = m
            form.mqttEnabled = m.enabled
            mqttConnected = m.connected
            form.mqttHost = m.host
            form.mqttPort = m.port
            form.mqttUser = m.user
            form.mqttPass = ""
            form.mqttPrefix = m.topicPrefix

            initialProfile = appModel.store.device(matching: dev.id) ?? dev
            if let base = initialProfile {
                initialSnapshot = effectiveForm(base: base)
            }
            syncState = .synced(link: mqttRes.link.shortCode, latencyMs: mqttRes.latencyMs, at: Date())
            feedbackText = nil
        } catch is CancellationError {
        } catch {
            syncState = .cachedError(error.localizedDescription)
        }
    }

    private func saveAll() async {
        guard let base = initialProfile ?? appModel.store.activeDevice else { return }
        if !form.apPass.isEmpty && form.apPass.count < 8 {
            setFeedback("应急热点密码至少 8 位（留空表示不修改）", error: true)
            return
        }
        if let bleErr = BleNameValidator.validate(form.bleName.trimmingCharacters(in: .whitespacesAndNewlines)) {
            setFeedback(bleErr, error: true)
            return
        }

        let resolved = effectiveForm(base: base)
        let diff = NetworkDirtyChecker.compute(
            initialProfile: base,
            loadedNet: loadedNet,
            loadedMqtt: loadedMqtt,
            initialFormSnapshot: initialSnapshot,
            current: resolved
        )
        guard diff.hasAnyChange else {
            setFeedback("未检测到修改", error: false)
            return
        }
        if diff.deviceAttemptedWhileUnsynced {
            HapticsManager.shared.errorThud()
            setFeedback("尚未同步设备网络配置，为防覆盖请先下拉刷新", error: true)
            return
        }

        saveResetTask?.cancel()
        saveState = .saving
        HapticsManager.shared.tapSending()

        if diff.localChanged {
            appModel.store.updateDeviceProfile(id: base.id) { p in
                if !resolved.dhcp && !resolved.ip.isEmpty { p.staticIp = resolved.ip }
                p.mdnsHost = resolved.mdns.isEmpty ? p.mdnsHost : resolved.mdns
                if !resolved.apSsid.isEmpty { p.apSsid = resolved.apSsid }
                if resolved.apPass.count >= 8 { p.apPass = resolved.apPass }
                p.remoteUrl = resolved.remoteUrl
                p.remoteHeaderName = resolved.remoteHeaderName
                p.remoteHeaderValue = resolved.remoteHeaderValue
                p.cfAccessClientId = resolved.cfAccessClientId
                p.cfAccessClientSecret = resolved.cfAccessClientSecret
            }
            appModel.router.invalidateProbes(profileId: base.id)
            initialProfile = appModel.store.device(matching: base.id) ?? base
            form.remoteHeaderValue = ""
            form.cfAccessClientId = ""
            form.cfAccessClientSecret = ""
        }

        if !diff.netDeviceChanged && !diff.mqttDeviceChanged {
            if let updated = initialProfile { initialSnapshot = effectiveForm(base: updated) }
            markSaved()
            syncState = .localSaved("已仅保存本机远程配置（未重启设备网络）")
            setFeedback("已仅保存本机远程配置", error: false)
            return
        }

        do {
            var lastLink = ""
            var lastMs: Int64 = 0
            if diff.netDeviceChanged {
                var args: [String: Any] = [
                    "wifi_enabled": resolved.wifiEnabled,
                    "ap_always_on": resolved.apAlwaysOn,
                    "use_static_ip": !resolved.dhcp,
                    "static_ip": resolved.ip,
                    "static_gw": resolved.gw,
                    "static_mask": resolved.mask
                ]
                if !resolved.wifiSsid.isEmpty { args["sta_ssid"] = resolved.wifiSsid }
                if !resolved.wifiPass.isEmpty { args["sta_pass"] = resolved.wifiPass }
                if !resolved.apSsid.isEmpty { args["ap_ssid"] = resolved.apSsid }
                if !resolved.apPass.isEmpty { args["ap_pass"] = resolved.apPass }
                if resolved.apOfflineDelaySec >= 5 { args["ap_offline_delay_sec"] = resolved.apOfflineDelaySec }
                let dns = loadedStaticDns.isEmpty ? resolved.gw : loadedStaticDns
                if !dns.isEmpty { args["static_dns"] = dns }
                let cleanBle = resolved.bleName.trimmingCharacters(in: .whitespacesAndNewlines)
                if cleanBle != (loadedNet?.bleName ?? "") { args["ble_name"] = cleanBle }

                let cur1 = appModel.store.device(matching: base.id) ?? base
                let res1 = try await appModel.router.executeCommand(profile: cur1, cmd: "net_set", args: args, allowSoftAp: false)
                lastLink = res1.link.shortCode
                lastMs = res1.latencyMs
                let effBle = (res1.json["ble_name"] as? String) ?? cleanBle
                loadedNet?.wifiEnabled = resolved.wifiEnabled
                loadedNet?.staSsid = resolved.wifiSsid
                loadedNet?.useStaticIp = !resolved.dhcp
                loadedNet?.staticIp = resolved.ip
                loadedNet?.staticGw = resolved.gw
                loadedNet?.staticMask = resolved.mask
                loadedNet?.apSsid = resolved.apSsid
                loadedNet?.apAlwaysOn = resolved.apAlwaysOn
                loadedNet?.apOfflineDelaySec = resolved.apOfflineDelaySec
                loadedNet?.bleName = effBle
                form.bleName = effBle
                form.wifiPass = ""
                form.apPass = ""
            }
            if diff.mqttDeviceChanged {
                var args: [String: Any] = [
                    "enabled": resolved.mqttEnabled,
                    "host": resolved.mqttHost,
                    "port": resolved.mqttPort,
                    "user": resolved.mqttUser,
                    "topic_prefix": resolved.mqttPrefix
                ]
                if !resolved.mqttPass.isEmpty { args["pass"] = resolved.mqttPass }
                let cur2 = appModel.store.device(matching: base.id) ?? base
                let res2 = try await appModel.router.executeCommand(profile: cur2, cmd: "mqtt_set", args: args, allowSoftAp: false)
                lastLink = res2.link.shortCode
                lastMs = res2.latencyMs
                loadedMqtt?.enabled = resolved.mqttEnabled
                loadedMqtt?.host = resolved.mqttHost
                loadedMqtt?.port = resolved.mqttPort
                loadedMqtt?.user = resolved.mqttUser
                loadedMqtt?.topicPrefix = resolved.mqttPrefix
                form.mqttPass = ""
            }
            initialProfile = appModel.store.device(matching: base.id) ?? base
            if let latest = initialProfile { initialSnapshot = effectiveForm(base: latest) }
            markSaved()
            syncState = .synced(link: lastLink, latencyMs: lastMs, at: Date())
            setFeedback("已同步至门控设备 · \(lastLink) \(lastMs)ms", error: false)
        } catch is CancellationError {
            saveState = .idle
        } catch {
            saveState = .retry
            HapticsManager.shared.errorThud()
            let note = diff.localChanged ? "（本机远程配置已保存）" : ""
            setFeedback("保存失败\(note)：\(error.localizedDescription)", error: true)
        }
    }

    private func addManualWifi() {
        guard let dev = appModel.store.activeDevice,
              let entry = HomeWifiEntry.parseManualInput(manualWifiInput) else {
            return
        }
        let merged = HomeWifiEntry.mergeDedupe(homeWifis, extra: entry)
        homeWifis = merged
        manualWifiInput = ""
        appModel.store.updateDeviceProfile(id: dev.id) { $0.homeWifis = merged }
    }

    private func removeWifi(_ entry: HomeWifiEntry) {
        guard let dev = appModel.store.activeDevice else { return }
        homeWifis.removeAll { $0 == entry }
        let snapshot = homeWifis
        appModel.store.updateDeviceProfile(id: dev.id) { $0.homeWifis = snapshot }
    }

    private func markSaved() {
        saveState = .saved
        HapticsManager.shared.successDoublePulse()
        saveResetTask = Task {
            try? await Task.sleep(for: .milliseconds(1600))
            guard !Task.isCancelled else { return }
            if saveState == .saved { saveState = .idle }
        }
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }

    private static func generateEdgeSecret(length: Int = 32) -> String {
        let alphabet = Array("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz")
        let raw = Array(GateCrypto.randomBytes(count: length))
        return String(raw.map { alphabet[Int($0) % alphabet.count] })
    }
}
