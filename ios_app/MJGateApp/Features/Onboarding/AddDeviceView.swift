import MJGateCore
import SwiftUI
import UIKit

enum AddDeviceTab: String, CaseIterable, Identifiable {
    case token = "扫码/粘贴"
    case nearby = "近场互传"
    case bind = "首次绑定"
    var id: String { rawValue }
}

struct AddDeviceView: View {
    @Environment(AppModel.self) private var appModel
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var selectedTab: AddDeviceTab = .token
    @State private var tokenInput = ""
    @State private var showQrScanner = false
    @State private var scannerMode: ScannerMode = .importToken

    // Nearby: LAN reverse receiver (MJGR1:) & BLE receiver / sender
    @State private var lanServer = LanShareServer()
    @State private var bleSharePeripheral = BleSharePeripheral()
    @State private var bleShareCentral = BleShareCentral()
    @State private var bleReceivePin = ""
    @State private var isPullingBle = false
    @State private var isPushingLan = false
    @State private var showBleSender = false
    @State private var senderDeviceId: String?

    // First-time Slot 0 bind
    @State private var bindDeviceName = ""
    @State private var bindKeyName = "OwnerPhone"
    @State private var bindSetupPin = ""
    @State private var bindHostHint = ""
    @State private var isBinding = false

    // Shared feedback
    @State private var statusMessage: String?
    @State private var statusIsError = false

    private enum ScannerMode {
        case importToken
        case pushReverseLan
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("添加方式", selection: $selectedTab) {
                    ForEach(AddDeviceTab.allCases) { tab in
                        Text(tab.rawValue).tag(tab)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                .padding(.top, 12)
                .padding(.bottom, 8)

                Form {
                    if let statusMessage {
                        Section {
                            Label(statusMessage, systemImage: statusIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                                .foregroundStyle(statusIsError ? Color.mjCoral : Color.mjSage)
                                .font(.subheadline)
                        }
                    }

                    switch selectedTab {
                    case .token:
                        tokenImportSection
                    case .nearby:
                        nearbySection
                    case .bind:
                        firstTimeBindSection
                    }
                }
            }
            .navigationTitle("添加 / 导入设备")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") {
                        cleanup()
                        dismiss()
                    }
                }
            }
            .sheet(isPresented: $showQrScanner) {
                QRScannerSheetView(
                    title: scannerMode == .importToken ? "扫描钥匙二维码" : "扫描接收端二维码",
                    hint: scannerMode == .importToken ? "对准 MJG1: 钥匙二维码" : "对准对方屏幕上的 MJGR1: 二维码"
                ) { code in
                    handleScannedCode(code)
                }
            }
            .onChange(of: selectedTab) { _, _ in
                statusMessage = nil
                if selectedTab != .nearby {
                    stopNearbyServices()
                }
            }
            .onDisappear {
                cleanup()
            }
        }
    }

    // MARK: - Tab 1: MJG1: Scan / Paste

    private var tokenImportSection: some View {
        Group {
            Section {
                Button {
                    scannerMode = .importToken
                    showQrScanner = true
                } label: {
                    Label("使用相机扫描 MJG1: 二维码", systemImage: "qrcode.viewfinder")
                }

                Button {
                    if let clip = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines), !clip.isEmpty {
                        tokenInput = clip
                        if clip.hasPrefix(ShareToken.prefix) {
                            importToken(clip)
                        } else {
                            setStatus("已粘贴剪贴板内容，请检查是否以 MJG1: 开头", error: true)
                        }
                    } else {
                        setStatus("剪贴板为空", error: true)
                    }
                } label: {
                    Label("从剪贴板粘贴并导入", systemImage: "doc.on.clipboard")
                }
            } header: {
                Text("快捷导入")
            }

            Section {
                TextField("粘贴完整 MJG1: 口令", text: $tokenInput, axis: .vertical)
                    .lineLimit(3...6)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.footnote.monospaced())

                Button("校验并导入") {
                    importToken(tokenInput)
                }
                .disabled(tokenInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            } header: {
                Text("手动粘贴")
            } footer: {
                Text("每台 iPhone / iPad 必须使用独立钥匙槽位，请勿与 Android 共用同一槽位。")
            }
        }
    }

    // MARK: - Tab 2: Nearby (LAN MJGR1: + BLE 6-digit PIN)

    private var nearbySection: some View {
        Group {
            // LAN reverse receive (MJGR1:)
            Section {
                if lanServer.isRunning && !lanServer.qrPayloadString.isEmpty {
                    VStack(spacing: 12) {
                        QRCodeImageView(content: lanServer.qrPayloadString, size: 190)
                        Text(lanServer.statusText)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                        Button("停止接收", role: .destructive) {
                            lanServer.stop()
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                } else {
                    Button {
                        lanServer.start { token in
                            importToken(token)
                        }
                    } label: {
                        Label("生成局域网接收二维码（MJGR1:）", systemImage: "qrcode")
                    }
                    if !lanServer.statusText.isEmpty && lanServer.statusText != "未启动" {
                        Text(lanServer.statusText)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            } header: {
                Text("局域网反向接收")
            } footer: {
                Text("让 Android 或另一台 iPhone 扫码，通过局域网加密直传 MJG1: 钥匙（适合二维码过密场景）。")
            }

            // BLE receive (Central)
            Section {
                HStack {
                    TextField("6 位数字配对码", text: $bleReceivePin)
                        .keyboardType(.numberPad)
                        .onChange(of: bleReceivePin) { _, val in
                            let digits = val.filter(\.isNumber)
                            if digits.count > 6 {
                                bleReceivePin = String(digits.prefix(6))
                            } else if digits != val {
                                bleReceivePin = digits
                            }
                        }
                    Button {
                        Task { await pullViaBle() }
                    } label: {
                        if isPullingBle {
                            ProgressView().controlSize(.small)
                        } else {
                            Text("蓝牙接收")
                        }
                    }
                    .disabled(bleReceivePin.count != 6 || isPullingBle)
                }
            } header: {
                Text("蓝牙近场接收（Central）")
            } footer: {
                Text("输入发送端屏幕上显示的 6 位一次性配对码，直接拉取加密钥匙。")
            }

            // Send existing key to another phone / car head unit
            if !appModel.store.devices.isEmpty {
                Section {
                    Picker("要发送的设备", selection: Binding(
                        get: { senderDeviceId ?? appModel.store.activeDevice?.id ?? "" },
                        set: { senderDeviceId = $0 }
                    )) {
                        ForEach(appModel.store.devices) { dev in
                            Text("\(dev.displayName)（槽位 \(dev.slotId)）").tag(dev.id)
                        }
                    }

                    Button {
                        scannerMode = .pushReverseLan
                        showQrScanner = true
                    } label: {
                        HStack {
                            Label("扫对方 MJGR1: 局域网推送", systemImage: "arrow.up.forward.circle")
                            Spacer()
                            if isPushingLan { ProgressView().controlSize(.small) }
                        }
                    }
                    .disabled(isPushingLan)

                    if showBleSender {
                        VStack(spacing: 10) {
                            if bleSharePeripheral.isAdvertising {
                                Text(bleSharePeripheral.sessionPin)
                                    .font(.system(size: 36, weight: .bold, design: .monospaced))
                                    .tracking(6)
                                    .foregroundStyle(.primary)
                            }
                            Text(bleSharePeripheral.statusText)
                                .font(.footnote)
                                .foregroundStyle(bleSharePeripheral.transferredSuccessfully ? Color.mjSageText : .secondary)
                            Button("停止蓝牙广播", role: .destructive) {
                                stopBleSender()
                            }
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                    } else {
                        Button {
                            startBleSender()
                        } label: {
                            Label("开启蓝牙近场发送（6 位配对码）", systemImage: "dot.radiowaves.left.and.right")
                        }
                    }
                } header: {
                    Text("向其他设备发送当前钥匙")
                } footer: {
                    Text("iOS 退到后台会暂停蓝牙广播，发送期间请保持本页面在前台常亮。")
                }
            }
        }
    }

    // MARK: - Tab 3: First-time Slot 0 Bind

    private var firstTimeBindSection: some View {
        Group {
            Section {
                TextField("设备名称（留空默认 MJGate）", text: $bindDeviceName)
                TextField("本机钥匙名称", text: $bindKeyName)
                SecureField("8 位数字配对码", text: $bindSetupPin)
                    .keyboardType(.numberPad)
                TextField("局域网 IP（可选，留空自动探测）", text: $bindHostHint)
                    .keyboardType(.numbersAndPunctuation)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            } header: {
                Text("绑定 Slot 0（管理员）")
            } footer: {
                Text("请先长按门控板载 K1 键 3 秒开启 60 秒配对窗（与应急热点）。免费签名无法自动切换热点，若需走 SoftAP 请先前往系统 Wi-Fi 手动连接 MJGate-xxxx。")
            }

            Section {
                Button {
                    Task { await runPairBind() }
                } label: {
                    HStack {
                        Spacer()
                        if isBinding {
                            ProgressView().controlSize(.small)
                            Text("正在绑定...")
                        } else {
                            Text("开始安全绑定").fontWeight(.semibold)
                        }
                        Spacer()
                    }
                }
                .disabled(isBinding || bindSetupPin.trimmingCharacters(in: .whitespaces).count < 6)

                Button("打开系统设置（连接 Wi-Fi 热点）") {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        openURL(url)
                    }
                }
            }
        }
    }

    // MARK: - Actions

    private func handleScannedCode(_ code: String) {
        let trimmed = code.trimmingCharacters(in: .whitespacesAndNewlines)
        switch scannerMode {
        case .importToken:
            tokenInput = trimmed
            importToken(trimmed)
        case .pushReverseLan:
            guard let dev = selectedSenderDevice() else {
                setStatus("请先选择要发送的设备", error: true)
                return
            }
            Task { await pushViaLan(qr: trimmed, device: dev) }
        }
    }

    private func importToken(_ raw: String) {
        do {
            let profile = try appModel.importShareTokenString(raw)
            // Clear clipboard if it held the imported secret
            if UIPasteboard.general.string?.contains(ShareToken.prefix) == true {
                UIPasteboard.general.string = ""
            }
            setStatus("已导入「\(profile.displayName)」（槽位 \(profile.slotId) · \(profile.role.displayName)）", error: false)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) {
                cleanup()
                dismiss()
            }
        } catch {
            setStatus(error.localizedDescription, error: true)
        }
    }

    private func pullViaBle() async {
        isPullingBle = true
        defer { isPullingBle = false }
        do {
            let tok = try await bleShareCentral.pullShareToken(pin: bleReceivePin)
            importToken(tok)
        } catch is CancellationError {
        } catch {
            setStatus(error.localizedDescription, error: true)
        }
    }

    private func pushViaLan(qr: String, device: GateDeviceProfile) async {
        isPushingLan = true
        defer { isPushingLan = false }
        do {
            let tok = try appModel.buildShareToken(for: device)
            try await LanShareClient.pushToken(qrString: qr, shareToken: tok)
            HapticsManager.shared.successDoublePulse()
            setStatus("✓ 已向接收端安全推送钥匙", error: false)
        } catch {
            HapticsManager.shared.errorThud()
            setStatus(error.localizedDescription, error: true)
        }
    }

    private func startBleSender() {
        guard let dev = selectedSenderDevice() else {
            setStatus("请先选择要发送的设备", error: true)
            return
        }
        do {
            let tok = try appModel.buildShareToken(for: dev)
            showBleSender = true
            UIApplication.shared.isIdleTimerDisabled = true
            bleSharePeripheral.start(shareToken: tok)
        } catch {
            setStatus(error.localizedDescription, error: true)
        }
    }

    private func stopBleSender() {
        bleSharePeripheral.stop()
        showBleSender = false
        UIApplication.shared.isIdleTimerDisabled = false
    }

    private func runPairBind() async {
        isBinding = true
        defer { isBinding = false }
        do {
            let profile = try await appModel.router.pairBindOwner(
                hostHint: bindHostHint,
                setupPin: bindSetupPin.trimmingCharacters(in: .whitespacesAndNewlines),
                keyName: bindKeyName.trimmingCharacters(in: .whitespacesAndNewlines),
                deviceDisplayName: bindDeviceName
            )
            bindSetupPin = ""
            HapticsManager.shared.successDoublePulse()
            setStatus("✓ 已绑定「\(profile.displayName)」（Slot 0 管理员）", error: false)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) {
                cleanup()
                dismiss()
            }
        } catch {
            HapticsManager.shared.errorThud()
            setStatus(error.localizedDescription, error: true)
        }
    }

    private func selectedSenderDevice() -> GateDeviceProfile? {
        if let id = senderDeviceId, let found = appModel.store.devices.first(where: { $0.id == id }) {
            return found
        }
        return appModel.store.activeDevice
    }

    private func setStatus(_ msg: String, error: Bool) {
        statusMessage = msg
        statusIsError = error
    }

    private func stopNearbyServices() {
        lanServer.stop()
        bleShareCentral.cancel()
        stopBleSender()
    }

    private func cleanup() {
        stopNearbyServices()
        UIApplication.shared.isIdleTimerDisabled = false
    }
}
