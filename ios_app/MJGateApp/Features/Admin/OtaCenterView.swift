import MJGateCore
import os
import SwiftUI
import UniformTypeIdentifiers

struct OtaCenterView: View {
    @Environment(AppModel.self) private var appModel

    @State private var otaStatus: OtaStatusModel?
    @State private var mode = 0 // 0 local, 1 URL
    @State private var showFilePicker = false
    @State private var selectedFileName = ""
    @State private var selectedData: Data?
    @State private var selectedSha256 = ""

    @State private var urlInput = ""
    @State private var shaInput = ""

    @State private var progressPct = 0
    @State private var stageText = "等待操作"
    @State private var isWorking = false
    @State private var syncState: AdminSyncState = .idle
    @State private var feedbackText: String?
    @State private var feedbackIsError = false
    @State private var pollTask: Task<Void, Never>?

    var body: some View {
        Form {
            Section {
                SyncStatusBanner(state: syncState) {
                    Task { await loadOtaStatus() }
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

            Section("当前固件") {
                LabeledContent("版本号", value: otaStatus.map { "v\($0.fw)" } ?? (appModel.store.activeDevice?.lastFwVersion.isEmpty == false ? "v\(appModel.store.activeDevice!.lastFwVersion)" : "未同步"))
                LabeledContent("运行分区", value: otaStatus?.part ?? "未知")
                if otaStatus?.pendingVerify == true {
                    Button {
                        Task { await confirmPartition() }
                    } label: {
                        Label("固化当前新分区（防回滚）", systemImage: "checkmark.seal.fill")
                            .foregroundStyle(Color.mjSage)
                    }
                }
            }

            Section {
                Picker("升级方式", selection: $mode) {
                    Text("本地 .bin 直传").tag(0)
                    Text("URL OTA").tag(1)
                }
                .pickerStyle(.segmented)

                if mode == 0 {
                    Button {
                        showFilePicker = true
                    } label: {
                        Label(selectedData == nil ? "选择固件 .bin 文件" : "重选（\(selectedFileName)）", systemImage: "doc.badge.plus")
                    }
                    if let selectedData {
                        LabeledContent("大小", value: String(format: "%.2f MB", Double(selectedData.count) / (1024 * 1024)))
                        Text("SHA-256: \(selectedSha256)")
                            .font(.caption2.monospaced())
                            .foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                } else {
                    TextField("http(s)://...firmware.bin", text: $urlInput)
                        .keyboardType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("64 位 SHA-256 校验值", text: $shaInput)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.footnote.monospaced())
                }
            } header: {
                Text("固件升级")
            }

            Section("升级进度") {
                ProgressView(value: Double(progressPct), total: 100)
                    .tint(.mjSage)
                HStack {
                    Text(stageText)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer()
                    Text("\(progressPct)%")
                        .font(.footnote.weight(.semibold))
                        .monospacedDigit()
                }
                PrimaryGlassButton {
                    Task { await startOta() }
                } label: {
                    HStack(spacing: 6) {
                        if isWorking {
                            ProgressView()
                                .controlSize(.mini)
                                .tint(.gray)
                        }
                        Text(isWorking ? "正在升级..." : "开始升级")
                    }
                    .frame(maxWidth: .infinity)
                }
                .disabled(isWorking)
                .frame(maxWidth: .infinity)
            }
        }
        .navigationTitle("OTA 升级中心")
        .refreshable {
            await loadOtaStatus()
        }
        .fileImporter(
            isPresented: $showFilePicker,
            allowedContentTypes: [.data],
            allowsMultipleSelection: false
        ) { result in
            handlePickedBin(result)
        }
        .onAppear {
            Task { await loadOtaStatus() }
        }
        .onDisappear {
            pollTask?.cancel()
            pollTask = nil
        }
    }

    private func loadOtaStatus() async {
        guard let dev = appModel.store.activeDevice else { return }
        syncState = .loading("正在读取固件状态...")
        do {
            let res = try await appModel.router.executeCommand(profile: dev, cmd: "ota_status", allowSoftAp: false)
            let st = GateCommandCodec.parseOtaStatus(res.json)
            otaStatus = st
            appModel.store.updateCachedFwVersion(profileId: dev.id, fw: st.fw)
            progressPct = st.progress
            stageText = st.err.isEmpty ? "状态：\(st.state)" : "错误：\(st.err)"
            syncState = .synced(link: res.link.shortCode, latencyMs: res.latencyMs, at: Date())
        } catch is CancellationError {
        } catch {
            syncState = .cachedError(error.localizedDescription)
        }
    }

    private func handlePickedBin(_ result: Result<[URL], Error>) {
        switch result {
        case .success(let urls):
            guard let url = urls.first else { return }
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            do {
                if let fileSize = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                   fileSize > 8 * 1024 * 1024 {
                    setFeedback("固件文件超过 8MB 限制", error: true)
                    return
                }
                let data = try Data(contentsOf: url)
                guard data.count <= 8 * 1024 * 1024 else {
                    setFeedback("固件文件超过 8MB 限制", error: true)
                    return
                }
                selectedFileName = url.lastPathComponent
                selectedData = data
                selectedSha256 = GateCrypto.sha256Hex(data)
                feedbackText = nil
            } catch {
                setFeedback("读取文件失败：\(error.localizedDescription)", error: true)
            }
        case .failure(let err):
            setFeedback("未选择文件：\(err.localizedDescription)", error: true)
        }
    }

    private func confirmPartition() async {
        guard let dev = appModel.store.activeDevice else { return }
        do {
            _ = try await appModel.router.executeCommand(profile: dev, cmd: "ota_confirm", allowSoftAp: false)
            HapticsManager.shared.successDoublePulse()
            setFeedback("✓ 已固化当前新分区", error: false)
            await loadOtaStatus()
        } catch is CancellationError {
        } catch {
            setFeedback("固化失败：\(error.localizedDescription)", error: true)
        }
    }

    private func startOta() async {
        guard let dev = appModel.store.activeDevice else { return }
        if mode == 0 {
            guard let data = selectedData else {
                setFeedback("请先选择 .bin 固件文件", error: true)
                return
            }
            isWorking = true
            defer { isWorking = false }
            progressPct = 0
            do {
                let finishedFlag = OSAllocatedUnfairLock(initialState: false)
                _ = try await appModel.router.uploadOtaFirmware(
                    profile: dev,
                    firmwareData: data,
                    onStage: { msg in
                        Task { @MainActor in
                            guard !finishedFlag.withLock({ $0 }) else { return }
                            self.stageText = msg
                        }
                    },
                    onProgress: { pct in
                        Task { @MainActor in
                            guard !finishedFlag.withLock({ $0 }) else { return }
                            self.progressPct = pct
                        }
                    }
                )
                finishedFlag.withLock { $0 = true }
                progressPct = 100
                stageText = "校验通过，设备将在 1.5 秒后重启"
                HapticsManager.shared.successDoublePulse()
                setFeedback("✓ OTA 升级成功，设备重启中", error: false)
            } catch is CancellationError {
            } catch {
                HapticsManager.shared.errorThud()
                stageText = "升级失败：\(error.localizedDescription)"
                setFeedback(error.localizedDescription, error: true)
            }
        } else {
            let url = urlInput.trimmingCharacters(in: .whitespacesAndNewlines)
            let sha = shaInput.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let lowerUrl = url.lowercased()
            let validScheme = lowerUrl.hasPrefix("https://") || lowerUrl.hasPrefix("http://")
            let validSha = sha.count == 64 && sha.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
            guard validScheme, validSha else {
                setFeedback("请填写以 http(s):// 开头的有效 URL 与 64 位十六进制 SHA-256", error: true)
                return
            }
            isWorking = true
            progressPct = 0
            stageText = "正在下发 URL OTA 指令..."
            do {
                _ = try await appModel.router.executeCommand(
                    profile: dev,
                    cmd: "ota_url",
                    args: ["url": url, "sha256": sha],
                    allowSoftAp: false
                )
                HapticsManager.shared.successDoublePulse()
                startPolling(dev)
            } catch is CancellationError {
                isWorking = false
            } catch {
                isWorking = false
                HapticsManager.shared.errorThud()
                setFeedback("下发失败：\(error.localizedDescription)", error: true)
            }
        }
    }

    private func startPolling(_ dev: GateDeviceProfile) {
        pollTask?.cancel()
        pollTask = Task {
            var lastPct = 0
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                guard !Task.isCancelled else { break }
                do {
                    let cur = appModel.store.device(matching: dev.id) ?? dev
                    let res = try await appModel.router.executeCommand(profile: cur, cmd: "ota_status", allowSoftAp: false)
                    let st = GateCommandCodec.parseOtaStatus(res.json)
                    otaStatus = st
                    let decision = OtaPollEvaluator.evaluate(st)
                    progressPct = decision.progress
                    lastPct = decision.progress
                    stageText = decision.displayStage
                    switch decision.action {
                    case .continue:
                        continue
                    case .successRebooting:
                        isWorking = false
                        HapticsManager.shared.successDoublePulse()
                        setFeedback("✓ 固件已校验，设备重启切换中", error: false)
                        return
                    case .failed:
                        isWorking = false
                        HapticsManager.shared.errorThud()
                        setFeedback(decision.displayStage, error: true)
                        return
                    }
                } catch is CancellationError {
                    return
                } catch {
                    if OtaPollEvaluator.shouldTreatDisconnectAsReboot(lastProgress: lastPct) {
                        isWorking = false
                        progressPct = 100
                        stageText = "设备正在重启切换新分区，稍后下拉刷新确认版本号"
                        setFeedback("✓ 设备重启验证中", error: false)
                        return
                    }
                    isWorking = false
                    setFeedback("轮询中断：\(error.localizedDescription)", error: true)
                    return
                }
            }
        }
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }
}
