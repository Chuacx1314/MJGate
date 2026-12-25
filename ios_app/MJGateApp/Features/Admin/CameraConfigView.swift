import MJGateCore
import SwiftUI
import UIKit

struct CameraConfigView: View {
    @Environment(AppModel.self) private var appModel

    @State private var previewEnabled = false
    @State private var defaultHd = false
    @State private var lanUrl = ""
    @State private var remoteUrl = ""
    @State private var streamSd = ""
    @State private var streamHd = ""
    @State private var reuseGateAuth = true
    @State private var headerName = CamProxyDefaults.headerName
    @State private var headerValue = ""
    @State private var adminTokenInput = ""
    @State private var hasSavedAdminToken = false
    @State private var basicUser = ""
    @State private var basicPass = ""
    @State private var showAdvAuth = false

    @State private var availableStreams: [String] = []
    @State private var pickingForHd = false
    @State private var showStreamPicker = false
    @State private var showPresetPicker = false
    @State private var isTesting = false
    @State private var showTokenManager = false
    @State private var saveState: SaveButtonState = .idle
    @State private var feedbackText: String?
    @State private var feedbackIsError = false

    var body: some View {
        let dev = appModel.store.activeDevice
        Form {
            if let feedbackText {
                Section {
                    Label(feedbackText, systemImage: feedbackIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                        .font(.footnote)
                        .foregroundStyle(feedbackIsError ? Color.mjCoral : Color.mjSage)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            Section {
                Toggle("启用首页摄像头预览", isOn: $previewEnabled)
                    .tint(.mjSage)
                Picker("默认清晰度", selection: $defaultHd) {
                    Text("流畅 (SD)").tag(false)
                    Text("高清 (HD)").tag(true)
                }
            } footer: {
                Text("默认关闭以省电；开启后进首页仅拉取一次快照，点击播放才建立实时视频流，切后台立刻断流。")
            }

            Section {
                TextField("内网代理地址（如 http://192.168.0.250:1986）", text: $lanUrl)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("远程地址（如 https://cam.你的域名）", text: $remoteUrl)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Button {
                    lanUrl = CamProxyTokenParser.replacePortWith1986(lanUrl)
                    reuseGateAuth = false
                    headerName = CamProxyDefaults.headerName
                    showAdvAuth = true
                    HapticsManager.shared.selection()
                    setFeedback("已填入 :1986 与 X-Cam-Token，填写本机 Admin 令牌即可测试抓拍", error: false)
                } label: {
                    Label("一键切换至 MJCamProxy (:1986)", systemImage: "shield.checkered")
                }
            } header: {
                Text("go2rtc / MJCamProxy 服务地址")
            }

            Section {
                HStack {
                    TextField("流畅流名 (SD)", text: $streamSd)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("选择流名") {
                        Task { await fetchStreams(forHd: false) }
                    }
                    .font(.caption.weight(.semibold))
                }
                HStack {
                    TextField("高清流名 (HD，可选)", text: $streamHd)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("选择流名") {
                        Task { await fetchStreams(forHd: true) }
                    }
                    .font(.caption.weight(.semibold))
                }
            } header: {
                Text("视频流名称")
            } footer: {
                Text("MJCamProxy (:1986) 已默认禁用 /api/streams 防泄露 RTSP 凭据；遇到 403 时可直接选用 cw500_sub / cw500 预设或手动填写。Cloudflare PAR 对 cam 域名须关闭 Disable Chunked Encoding。")
            }

            Section {
                SecureField(hasSavedAdminToken ? "已保存于钥匙串（留空不改）" : "仅本机保存，绝不写入 MJG1:", text: $adminTokenInput)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Button {
                    showTokenManager = true
                } label: {
                    Label("MJCamProxy 令牌管理（仅家庭内网）", systemImage: "key.viewfinder")
                }
                Toggle("远程复用门控鉴权头（旧版直连模式）", isOn: $reuseGateAuth)
                    .tint(.mjSage)
                DisclosureGroup("独立监控令牌 / Basic Auth（可选）", isExpanded: $showAdvAuth) {
                    TextField("独立 Header 名（默认 X-Cam-Token）", text: $headerName)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField((dev?.camHeaderValue.isEmpty ?? true) ? "留空则本机自动用 Admin 令牌" : "已保存（留空不改）", text: $headerValue)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("Basic Auth 用户名（可选）", text: $basicUser)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField((dev?.camBasicPass.isEmpty ?? true) ? "可选" : "已保存（留空不改）", text: $basicPass)
                }
            } header: {
                Text("鉴权与 :1986 令牌管理")
            } footer: {
                Text("远程 HTTPS 会同时保留 X-Gate-Key / CF-Access-* 与 X-Cam-Token，满足 Cloudflare WAF 与 :1986 双重校验。本机 Admin 令牌仅存钥匙串并随加密 .mjgbak v2 备份。")
            }

            Section {
                Button {
                    Task { await testSnapshot() }
                } label: {
                    HStack {
                        Label("测试抓拍快照（超时 20s）", systemImage: "camera")
                        Spacer()
                        if isTesting { ProgressView().controlSize(.small) }
                    }
                }
                .disabled(isTesting)
            }
        }
        .navigationTitle("摄像头与代理")
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                SaveActionButton(state: saveState) {
                    save()
                }
            }
        }
        .confirmationDialog("选择 go2rtc 流名", isPresented: $showStreamPicker, titleVisibility: .visible) {
            ForEach(availableStreams, id: \.self) { name in
                Button(name) {
                    if pickingForHd { streamHd = name } else { streamSd = name }
                }
            }
            Button("取消", role: .cancel) {}
        }
        .confirmationDialog("proxy :1986 已禁用流列表", isPresented: $showPresetPicker, titleVisibility: .visible) {
            Button("cw500_sub（流畅 SD）") {
                if pickingForHd { streamHd = "cw500_sub" } else { streamSd = "cw500_sub" }
            }
            Button("cw500（高清 HD）") {
                if pickingForHd { streamHd = "cw500" } else { streamSd = "cw500" }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("可直接选用预设流名或手动输入。")
        }
        .sheet(isPresented: $showTokenManager) {
            if let dev = appModel.store.activeDevice {
                let effectiveLan = lanUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    ? CamProxyTokenParser.replacePortWith1986(dev.camLanUrl)
                    : Go2RtcUrlBuilder.cleanBaseUrl(lanUrl, defaultScheme: "http")
                let effectiveAdmin = adminTokenInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    ? appModel.store.localCamAdminToken(for: dev.deviceId)
                    : adminTokenInput.trimmingCharacters(in: .whitespacesAndNewlines)
                CamProxyTokenManagerSheet(lanBaseUrl: effectiveLan, adminToken: effectiveAdmin)
            }
        }
        .onAppear {
            hydrate()
        }
    }

    private func hydrate() {
        previewEnabled = appModel.store.cameraPreviewEnabled
        defaultHd = appModel.store.cameraDefaultHd
        guard let dev = appModel.store.activeDevice else { return }
        lanUrl = dev.camLanUrl
        remoteUrl = dev.camRemoteUrl
        streamSd = dev.camStreamSd
        streamHd = dev.camStreamHd
        reuseGateAuth = dev.camReuseGateAuth
        headerName = dev.camHeaderName.isEmpty ? CamProxyDefaults.headerName : dev.camHeaderName
        headerValue = ""
        adminTokenInput = ""
        hasSavedAdminToken = !appModel.store.localCamAdminToken(for: dev.deviceId).isEmpty
        basicUser = dev.camBasicUser
        basicPass = ""
    }

    private func buildCandidate(_ base: GateDeviceProfile) -> GateDeviceProfile {
        var c = base
        c.camLanUrl = lanUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : Go2RtcUrlBuilder.cleanBaseUrl(lanUrl, defaultScheme: "http")
        c.camRemoteUrl = remoteUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : Go2RtcUrlBuilder.cleanBaseUrl(remoteUrl, defaultScheme: "https")
        c.camStreamSd = streamSd.trimmingCharacters(in: .whitespacesAndNewlines)
        c.camStreamHd = streamHd.trimmingCharacters(in: .whitespacesAndNewlines)
        c.camReuseGateAuth = reuseGateAuth
        let hn = headerName.trimmingCharacters(in: .whitespacesAndNewlines)
        c.camHeaderName = hn.isEmpty ? CamProxyDefaults.headerName : hn
        if !headerValue.trimmingCharacters(in: .whitespaces).isEmpty {
            c.camHeaderValue = headerValue.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let user = basicUser.trimmingCharacters(in: .whitespacesAndNewlines)
        c.camBasicUser = user
        if user.isEmpty {
            c.camBasicPass = ""
        } else if !basicPass.isEmpty {
            c.camBasicPass = basicPass
        }
        return c
    }

    private func fetchStreams(forHd: Bool) async {
        guard let dev = appModel.store.activeDevice else { return }
        let cand = buildCandidate(dev)
        pickingForHd = forHd
        if cand.camLanUrl.contains(":1986") {
            showPresetPicker = true
            return
        }
        do {
            let names = try await appModel.router.go2rtc.fetchLanStreamNames(
                lanUrl: cand.camLanUrl,
                basicUser: cand.camBasicUser,
                basicPass: cand.camBasicPass
            )
            guard !names.isEmpty else {
                setFeedback("未读取到任何流名，请检查 go2rtc 配置", error: true)
                return
            }
            availableStreams = names
            showStreamPicker = true
        } catch {
            if error.localizedDescription.contains("403") || error.localizedDescription.contains("1986") {
                showPresetPicker = true
            } else {
                setFeedback("读取失败：请在家庭 Wi-Fi 下填写内网地址读取（\(error.localizedDescription)）", error: true)
            }
        }
    }

    private func testSnapshot() async {
        guard let dev = appModel.store.activeDevice else { return }
        let cand = buildCandidate(dev)
        guard cand.hasCameraConfig else {
            setFeedback("请先填写地址与流名", error: true)
            return
        }
        isTesting = true
        defer { isTesting = false }
        let stream = cand.resolveCameraStream(preferHd: defaultHd)
        let draftAdmin = adminTokenInput.trimmingCharacters(in: .whitespacesAndNewlines)
        let fallbackTok = draftAdmin.isEmpty ? appModel.store.localCamAdminToken(for: cand.deviceId) : draftAdmin
        do {
            let res = try await appModel.router.go2rtc.fetchSnapshot(
                profile: cand,
                streamName: stream,
                fallbackCamTokenOverride: fallbackTok
            )
            HapticsManager.shared.successDoublePulse()
            setFeedback("✓ 快照成功 · \(res.isRemote ? "远程" : "LAN") · \(res.latencyMs)ms", error: false)
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback("快照失败：\(error.localizedDescription)", error: true)
        }
    }

    private func save() {
        guard let dev = appModel.store.activeDevice else { return }
        let updated = buildCandidate(dev)
        appModel.store.cameraPreviewEnabled = previewEnabled
        appModel.store.cameraDefaultHd = defaultHd
        appModel.store.updateDeviceProfile(id: dev.id) { p in
            p.camLanUrl = updated.camLanUrl
            p.camRemoteUrl = updated.camRemoteUrl
            p.camStreamSd = updated.camStreamSd
            p.camStreamHd = updated.camStreamHd
            p.camReuseGateAuth = updated.camReuseGateAuth
            p.camHeaderName = updated.camHeaderName
            p.camHeaderValue = updated.camHeaderValue
            p.camBasicUser = updated.camBasicUser
            p.camBasicPass = updated.camBasicPass
        }
        let draftAdmin = adminTokenInput.trimmingCharacters(in: .whitespacesAndNewlines)
        if !draftAdmin.isEmpty {
            appModel.store.setLocalCamAdminToken(draftAdmin, for: dev.deviceId)
            hasSavedAdminToken = true
        }
        adminTokenInput = ""
        headerValue = ""
        basicPass = ""
        saveState = .saved
        HapticsManager.shared.successDoublePulse()
        setFeedback("✓ 已保存摄像头与代理配置", error: false)
        Task {
            try? await Task.sleep(for: .milliseconds(1600))
            if saveState == .saved { saveState = .idle }
        }
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }
}

private struct CamProxyTokenManagerSheet: View {
    let lanBaseUrl: String
    let adminToken: String

    @Environment(\.dismiss) private var dismiss
    @State private var tokens: [CamTokenInfo] = []
    @State private var isLoading = false
    @State private var feedback: String?
    @State private var feedbackIsError = false
    @State private var showIssueAlert = false
    @State private var newName = ""
    @State private var issuedOnce: IssuedCamToken?

    var body: some View {
        NavigationStack {
            List {
                if let feedback {
                    Section {
                        Label(feedback, systemImage: feedbackIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                            .font(.footnote)
                            .foregroundStyle(feedbackIsError ? Color.mjCoral : Color.mjSage)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }

                if adminToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    Section {
                        Text("请先在上一页填写本机 Admin cam_token（role=admin）。")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                } else {
                    Section {
                        ForEach(tokens) { tok in
                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 3) {
                                    HStack(spacing: 6) {
                                        Text(tok.name)
                                            .font(.body.weight(.medium))
                                        Text(tok.role)
                                            .font(.caption2.weight(.semibold))
                                            .foregroundStyle(tok.isAdmin ? Color.mjAmber : .secondary)
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.primary.opacity(0.07), in: Capsule())
                                    }
                                    let slotTxt = tok.slotHint.map { "Slot \($0) · " } ?? ""
                                    Text("\(slotTxt)\(tok.revoked ? "已吊销" : "有效")")
                                        .font(.caption)
                                        .foregroundStyle(tok.revoked ? Color.mjCoral : Color.mjSage)
                                }
                                Spacer()
                                Menu {
                                    if !tok.revoked {
                                        Button(role: .destructive) {
                                            Task { await revoke(tok) }
                                        } label: {
                                            Label("立即吊销（秒断直播）", systemImage: "hand.raised.slash")
                                        }
                                    }
                                    Button(role: .destructive) {
                                        Task { await delete(tok) }
                                    } label: {
                                        Label("删除记录", systemImage: "trash")
                                    }
                                } label: {
                                    Image(systemName: "ellipsis.circle")
                                        .font(.title3)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        if tokens.isEmpty && !isLoading {
                            Text("暂无令牌记录")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    } header: {
                        Text("MJCamProxy 令牌（\(tokens.count)）")
                    } footer: {
                        Text("管理接口仅限家庭内网直连 :1986。吊销或删除将在数十毫秒内主动掐断对应直播连接。")
                    }
                }
            }
            .navigationTitle("监控令牌管理")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        newName = ""
                        showIssueAlert = true
                    } label: {
                        Label("新建", systemImage: "plus")
                    }
                    .disabled(adminToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
            .refreshable {
                await reload()
            }
            .task {
                await reload()
            }
            .alert("签发 viewer 监控令牌", isPresented: $showIssueAlert) {
                TextField("备注名称（如：家人手机）", text: $newName)
                Button("签发") {
                    Task { await issue(name: newName) }
                }
                Button("取消", role: .cancel) {}
            }
            .alert("已签发（仅此一次显示）", isPresented: Binding(
                get: { issuedOnce != nil },
                set: { if !$0 { issuedOnce = nil } }
            )) {
                if let tok = issuedOnce {
                    Button("复制令牌") {
                        UIPasteboard.general.string = tok.token
                        feedback = "✓ 已复制 viewer 令牌"
                        feedbackIsError = false
                        issuedOnce = nil
                    }
                }
                Button("关闭", role: .cancel) { issuedOnce = nil }
            } message: {
                Text("名称：\(issuedOnce?.name ?? "")\n请立即复制交给对方或填入分享页，关闭后不再回显。")
            }
        }
    }

    private func reload() async {
        guard !adminToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        isLoading = true
        defer { isLoading = false }
        do {
            tokens = try await CamProxyAdminClient.shared.listTokens(lanBaseUrl: lanBaseUrl, adminToken: adminToken)
            feedback = nil
        } catch {
            feedback = error.localizedDescription
            feedbackIsError = true
        }
    }

    private func issue(name: String) async {
        do {
            let issued = try await CamProxyAdminClient.shared.issueToken(
                lanBaseUrl: lanBaseUrl,
                adminToken: adminToken,
                name: name,
                role: "viewer",
                slotHint: nil
            )
            AppEventLog.shared.record("CAM", "签发 viewer token id=\(issued.id)")
            issuedOnce = issued
            await reload()
        } catch {
            feedback = "签发失败：\(error.localizedDescription)"
            feedbackIsError = true
        }
    }

    private func revoke(_ tok: CamTokenInfo) async {
        do {
            try await CamProxyAdminClient.shared.revokeToken(lanBaseUrl: lanBaseUrl, adminToken: adminToken, tokenId: tok.id)
            AppEventLog.shared.record("CAM", "吊销 token id=\(tok.id)")
            feedback = "✓ 已吊销「\(tok.name)」"
            feedbackIsError = false
            await reload()
        } catch {
            feedback = "吊销失败：\(error.localizedDescription)"
            feedbackIsError = true
        }
    }

    private func delete(_ tok: CamTokenInfo) async {
        do {
            try await CamProxyAdminClient.shared.deleteToken(lanBaseUrl: lanBaseUrl, adminToken: adminToken, tokenId: tok.id)
            AppEventLog.shared.record("CAM", "删除 token id=\(tok.id)")
            feedback = "✓ 已删除「\(tok.name)」"
            feedbackIsError = false
            await reload()
        } catch {
            feedback = "删除失败：\(error.localizedDescription)"
            feedbackIsError = true
        }
    }
}
