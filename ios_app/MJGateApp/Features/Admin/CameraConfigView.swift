import MJGateCore
import SwiftUI

struct CameraConfigView: View {
    @Environment(AppModel.self) private var appModel

    @State private var previewEnabled = false
    @State private var defaultHd = false
    @State private var lanUrl = ""
    @State private var remoteUrl = ""
    @State private var streamSd = ""
    @State private var streamHd = ""
    @State private var reuseGateAuth = true
    @State private var headerName = GateDeviceProfile.defaultRemoteHeader
    @State private var headerValue = ""
    @State private var basicUser = ""
    @State private var basicPass = ""
    @State private var showAdvAuth = false

    @State private var availableStreams: [String] = []
    @State private var pickingForHd = false
    @State private var showStreamPicker = false
    @State private var isTesting = false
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

            Section("go2rtc 服务地址") {
                TextField("内网地址（如 http://192.168.0.250:1984）", text: $lanUrl)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("远程地址（如 https://cam.你的域名）", text: $remoteUrl)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            }

            Section {
                HStack {
                    TextField("流畅流名 (SD)", text: $streamSd)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("从 LAN 读取") {
                        Task { await fetchStreams(forHd: false) }
                    }
                    .font(.caption.weight(.semibold))
                }
                HStack {
                    TextField("高清流名 (HD，可选)", text: $streamHd)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("从 LAN 读取") {
                        Task { await fetchStreams(forHd: true) }
                    }
                    .font(.caption.weight(.semibold))
                }
            } header: {
                Text("视频流名称")
            } footer: {
                Text("仅在家庭 Wi-Fi 下读取 /api/streams 的顶层流名，绝不日志打印或缓存 RTSP 密码。提醒：Cloudflare PAR 对 cam 域名必须关闭 Disable Chunked Encoding。")
            }

            Section("鉴权") {
                Toggle("远程复用门控鉴权头", isOn: $reuseGateAuth)
                    .tint(.mjSage)
                DisclosureGroup("独立鉴权 / Basic Auth（可选）", isExpanded: $showAdvAuth) {
                    TextField("独立 Header 名（默认 X-Gate-Key）", text: $headerName)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField((dev?.camHeaderValue.isEmpty ?? true) ? "关闭复用时生效" : "已保存（留空不改）", text: $headerValue)
                    TextField("Basic Auth 用户名（可选）", text: $basicUser)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField((dev?.camBasicPass.isEmpty ?? true) ? "可选" : "已保存（留空不改）", text: $basicPass)
                }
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
        .navigationTitle("摄像头配置")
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
        headerName = dev.camHeaderName
        headerValue = ""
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
        c.camHeaderName = hn.isEmpty ? GateDeviceProfile.defaultRemoteHeader : hn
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
            pickingForHd = forHd
            showStreamPicker = true
        } catch {
            setFeedback("读取失败：请在家庭 Wi-Fi 下填写内网地址读取（\(error.localizedDescription)）", error: true)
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
        do {
            let res = try await appModel.router.go2rtc.fetchSnapshot(profile: cand, streamName: stream)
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
        headerValue = ""
        basicPass = ""
        saveState = .saved
        HapticsManager.shared.successDoublePulse()
        setFeedback("✓ 已保存摄像头配置（将同步进后续 MJG1: 分享与备份）", error: false)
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
