import MJGateCore
import SwiftUI

struct KeyManagementView: View {
    @Environment(AppModel.self) private var appModel

    @State private var keys: [KeySlotInfo] = []
    @State private var syncState: AdminSyncState = .idle
    @State private var feedbackText: String?
    @State private var feedbackIsError = false

    @State private var showIssueSheet = false
    @State private var issueName = ""
    @State private var issueRole: KeyRole = .user
    @State private var isIssuing = false

    @State private var issuedShareToken: String?
    @State private var issuedSubtitle = ""
    @State private var issuedCamContext: CamViewerMintContext?
    @State private var showIssuedShare = false

    @State private var renameTarget: KeySlotInfo?
    @State private var renameDraft = ""
    @State private var revokeTarget: KeySlotInfo?
    @State private var showResetAllConfirm = false
    @State private var cleanupAlertMessage: String?

    var body: some View {
        List {
            Section {
                SyncStatusBanner(state: syncState) {
                    Task { await loadKeys() }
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

            Section {
                ForEach(keys) { slot in
                    HStack(spacing: 12) {
                        ZStack {
                            Circle()
                                .fill(Color.primary.opacity(0.08))
                                .frame(width: 38, height: 38)
                            Image(systemName: slot.role == .admin ? "key.fill" : "key")
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(slot.role == .admin ? .primary : .secondary)
                        }
                        VStack(alignment: .leading, spacing: 3) {
                            HStack(spacing: 6) {
                                Text(slot.name)
                                    .font(.body.weight(.medium))
                                Text("\(slot.role.displayName) · Slot \(slot.slotId)")
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(.secondary)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.primary.opacity(0.07), in: Capsule())
                            }
                            Text(slot.slotId == 0 ? "主管理员钥匙 · 开门 \(slot.useCount) 次" : "开门 \(slot.useCount) 次")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Menu {
                            Button {
                                renameTarget = slot
                                renameDraft = slot.name
                            } label: {
                                Label("重命名", systemImage: "pencil")
                            }
                            Button {
                                Task { await resetCounts(slotId: slot.slotId) }
                            } label: {
                                Label("清零使用次数", systemImage: "arrow.counterclockwise")
                            }
                            if slot.slotId > 0 {
                                Divider()
                                Button(role: .destructive) {
                                    revokeTarget = slot
                                } label: {
                                    Label("吊销此钥匙", systemImage: "trash")
                                }
                            }
                        } label: {
                            Image(systemName: "ellipsis.circle")
                                .font(.title3)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 2)
                }
            } header: {
                Text("已分配 \(keys.count) / 16 个槽位")
            } footer: {
                Text("固件 v1.0.11 起，使用次数仅统计成功的继电器开门指令；清零计数不会影响钥匙本身或防重放计数器。")
            }

            if !keys.isEmpty {
                Section {
                    Button {
                        showResetAllConfirm = true
                    } label: {
                        Label("清零全部槽位使用次数", systemImage: "arrow.counterclockwise")
                    }
                }
            }
        }
        .navigationTitle("钥匙管理")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button {
                    issueName = ""
                    issueRole = .user
                    showIssueSheet = true
                } label: {
                    Label("签发钥匙", systemImage: "plus")
                }
            }
        }
        .refreshable {
            await loadKeys()
        }
        .onAppear {
            Task { await loadKeys() }
        }
        .sheet(isPresented: $showIssueSheet) {
            NavigationStack {
                Form {
                    Section {
                        TextField("钥匙名称（如：家人 iPhone）", text: $issueName)
                        Picker("权限角色", selection: $issueRole) {
                            Text("普通用户（仅开门）").tag(KeyRole.user)
                            Text("管理员（全部配置）").tag(KeyRole.admin)
                        }
                    } footer: {
                        Text("每个设备须分配独立槽位。签发后仅此一次返回私钥，请当场扫码或近场发送给对方。")
                    }
                }
                .navigationTitle("签发新钥匙")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消") { showIssueSheet = false }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button {
                            Task { await issueKey() }
                        } label: {
                            if isIssuing { ProgressView().controlSize(.small) } else { Text("签发").fontWeight(.semibold) }
                        }
                        .disabled(isIssuing || issueName.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .sheet(isPresented: $showIssuedShare) {
            if let tok = issuedShareToken {
                KeyShareSheet(
                    title: "分发新签发钥匙",
                    subtitle: issuedSubtitle,
                    shareTokenString: tok,
                    warningNote: "关闭后本页不再显示此一次性私钥。若对方尚未收到，可在钥匙列表中吊销该槽位后重新签发。",
                    camViewerContext: issuedCamContext
                )
            }
        }
        .alert("请补充清理监控令牌", isPresented: Binding(
            get: { cleanupAlertMessage != nil },
            set: { if !$0 { cleanupAlertMessage = nil } }
        )) {
            Button("知道了", role: .cancel) { cleanupAlertMessage = nil }
        } message: {
            Text(cleanupAlertMessage ?? "")
        }
        .alert("重命名钥匙", isPresented: Binding(
            get: { renameTarget != nil },
            set: { if !$0 { renameTarget = nil } }
        )) {
            TextField("钥匙名称", text: $renameDraft)
            Button("保存") {
                if let target = renameTarget {
                    Task { await renameKey(target, newName: renameDraft) }
                }
                renameTarget = nil
            }
            Button("取消", role: .cancel) { renameTarget = nil }
        }
        .confirmationDialog("吊销此钥匙？", isPresented: Binding(
            get: { revokeTarget != nil },
            set: { if !$0 { revokeTarget = nil } }
        ), titleVisibility: .visible) {
            if let target = revokeTarget {
                Button("确认吊销「\(target.name)」(Slot \(target.slotId))", role: .destructive) {
                    Task { await revokeKey(target) }
                    revokeTarget = nil
                }
            }
            Button("取消", role: .cancel) { revokeTarget = nil }
        } message: {
            let hasLink: Bool = {
                guard let dev = appModel.store.activeDevice else { return false }
                return !dev.camLanUrl.isEmpty && !appModel.store.localCamAdminToken(for: dev.deviceId).isEmpty
            }()
            Text(hasLink
                 ? "吊销后持有该槽位钥匙的手机将立即失效；如为普通用户，还将同步删除 :1986 代理中关联该槽位的 viewer 监控令牌（Slot 0 / admin 不受影响）。"
                 : "吊销后持有该槽位钥匙的手机将立即无法开门。")
        }
        .confirmationDialog("清零全部槽位使用次数？", isPresented: $showResetAllConfirm, titleVisibility: .visible) {
            Button("全部清零") {
                Task { await resetCounts(slotId: nil) }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("仅重置开门次数统计，绝不影响任何钥匙或防重放计数器。")
        }
    }

    private func loadKeys() async {
        guard let dev = appModel.store.activeDevice else { return }
        syncState = .loading("正在同步钥匙列表...")
        appModel.router.invalidateProbes(profileId: dev.id)
        do {
            let res = try await appModel.router.executeCommand(profile: dev, cmd: "key_list", allowSoftAp: false)
            keys = GateCommandCodec.parseKeys(res.json)
            syncState = .synced(link: res.link.shortCode, latencyMs: res.latencyMs, at: Date())
        } catch is CancellationError {
        } catch {
            syncState = .cachedError(error.localizedDescription)
        }
    }

    private func issueKey() async {
        guard let dev = appModel.store.activeDevice else { return }
        let name = issueName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        isIssuing = true
        defer { isIssuing = false }
        do {
            let res = try await appModel.router.executeCommand(
                profile: dev,
                cmd: "key_add",
                args: ["role": issueRole.wireName, "name": name],
                allowSoftAp: false
            )
            let issued = try GateCommandCodec.parseIssuedKey(res.json)
            let latestProfile = appModel.store.device(matching: dev.id) ?? dev
            let updateOpt = appModel.store.updateUrl.isEmpty ? nil : appModel.store.updateUrl
            let adminCamTok = appModel.store.localCamAdminToken(for: latestProfile.deviceId)
            // Never leak the Admin's own camHeaderValue into a newly issued slot's initial QR!
            var shareProfile = latestProfile
            if issued.role == .user || !adminCamTok.isEmpty {
                shareProfile.camHeaderValue = ""
                if !latestProfile.camReuseGateAuth {
                    shareProfile.camHeaderName = CamProxyDefaults.headerName
                }
            }
            let shareTok = try ShareToken.fromDeviceProfile(
                shareProfile,
                slotId: issued.slotId,
                role: issued.role,
                keyName: issued.name,
                keyB64: issued.keyB64,
                updateUrl: updateOpt
            ).encode()
            if latestProfile.hasCameraConfig && !latestProfile.camLanUrl.isEmpty {
                issuedCamContext = CamViewerMintContext(
                    deviceId: latestProfile.deviceId,
                    slotId: issued.slotId,
                    keyName: issued.name,
                    camLanUrl: CamProxyTokenParser.replacePortWith1986(latestProfile.camLanUrl),
                    adminToken: adminCamTok,
                    rebuildTokenWithViewer: { viewerTok in
                        var p = shareProfile
                        p.camReuseGateAuth = false
                        p.camHeaderName = CamProxyDefaults.headerName
                        p.camHeaderValue = viewerTok
                        return try ShareToken.fromDeviceProfile(
                            p,
                            slotId: issued.slotId,
                            role: issued.role,
                            keyName: issued.name,
                            keyB64: issued.keyB64,
                            updateUrl: updateOpt
                        ).encode()
                    }
                )
            } else {
                issuedCamContext = nil
            }
            showIssueSheet = false
            issuedSubtitle = "已为「\(issued.name)」分配 Slot \(issued.slotId)（\(issued.role.displayName)），包含完整设备配置与远程/摄像头信息。"
            issuedShareToken = shareTok
            showIssuedShare = true
            HapticsManager.shared.successDoublePulse()
            AppEventLog.shared.record("KEY", "签发 Slot \(issued.slotId) (\(issued.role.wireName))")
            await loadKeys()
        } catch is CancellationError {
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback("签发失败：\(error.localizedDescription)", error: true)
        }
    }

    private func renameKey(_ slot: KeySlotInfo, newName: String) async {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let dev = appModel.store.activeDevice else { return }
        do {
            _ = try await appModel.router.executeCommand(
                profile: dev,
                cmd: "key_rename",
                args: ["slot_id": slot.slotId, "name": trimmed],
                allowSoftAp: false
            )
            HapticsManager.shared.successDoublePulse()
            setFeedback("✓ 已重命名为「\(trimmed)」", error: false)
            await loadKeys()
        } catch is CancellationError {
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback("重命名失败：\(error.localizedDescription)", error: true)
        }
    }

    private func revokeKey(_ slot: KeySlotInfo) async {
        guard let dev = appModel.store.activeDevice else { return }
        do {
            _ = try await appModel.router.executeCommand(
                profile: dev,
                cmd: "key_del",
                args: ["slot_id": slot.slotId],
                allowSoftAp: false
            )
            HapticsManager.shared.successDoublePulse()

            // Best-effort LAN-only cascade delete of linked viewer cam_tokens (never touches Slot 0 / admin).
            let rawLan = dev.camLanUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            let lanUrl = rawLan.isEmpty ? "" : CamProxyTokenParser.replacePortWith1986(rawLan)
            let adminToken = appModel.store.localCamAdminToken(for: dev.deviceId)
            if !lanUrl.isEmpty && !adminToken.isEmpty && (1...15).contains(slot.slotId) {
                do {
                    let allTokens = try await CamProxyAdminClient.shared.listTokens(lanBaseUrl: lanUrl, adminToken: adminToken)
                    let linked = CamProxyTokenParser.findLinkedViewerTokens(tokens: allTokens, slotId: slot.slotId)
                    var deleted = 0
                    var failed = 0
                    for tok in linked {
                        do {
                            try await CamProxyAdminClient.shared.deleteToken(lanBaseUrl: lanUrl, adminToken: adminToken, tokenId: tok.id)
                            deleted += 1
                        } catch {
                            failed += 1
                        }
                    }
                    AppEventLog.shared.record("KEY", "revoke slot=\(slot.slotId) cam_tok_del=\(deleted) cam_tok_fail=\(failed)")
                    if linked.isEmpty {
                        setFeedback("✓ 已吊销 Slot \(slot.slotId)（未发现关联监控令牌）", error: false)
                    } else if failed == 0 {
                        setFeedback("✓ 已吊销 Slot \(slot.slotId)，并删除 \(deleted) 个关联监控令牌", error: false)
                    } else {
                        setFeedback("已吊销 Slot \(slot.slotId)（部分监控令牌待清理）", error: true)
                        cleanupAlertMessage = "已吊销门控钥匙 Slot \(slot.slotId)；已删除 \(deleted) 个关联监控令牌，但有 \(failed) 个删除失败。请回到家庭内网后在「摄像头与代理 → MJCamProxy 令牌管理」核查。"
                    }
                } catch {
                    AppEventLog.shared.record("KEY", "revoke slot=\(slot.slotId) cam_tok_err=\(error.localizedDescription)")
                    setFeedback("已吊销 Slot \(slot.slotId)（监控令牌待清理）", error: true)
                    cleanupAlertMessage = "门控钥匙 Slot \(slot.slotId) 已吊销，但未能自动删除关联的 CCTV 监控令牌（\(error.localizedDescription)）。\n\n因管理接口仅限家庭内网直连 :1986，请回家后前往「摄像头与代理 → MJCamProxy 令牌管理」手动删除该槽位令牌。"
                }
            } else {
                AppEventLog.shared.record("KEY", "revoke slot=\(slot.slotId)")
                setFeedback("✓ 已吊销 Slot \(slot.slotId)", error: false)
            }
            await loadKeys()
        } catch is CancellationError {
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback("吊销失败：\(error.localizedDescription)", error: true)
        }
    }

    private func resetCounts(slotId: Int?) async {
        guard let dev = appModel.store.activeDevice else { return }
        do {
            let args: [String: Any]? = slotId.map { ["slot_id": $0] }
            _ = try await appModel.router.executeCommand(
                profile: dev,
                cmd: "key_reset_counts",
                args: args,
                allowSoftAp: false
            )
            HapticsManager.shared.successDoublePulse()
            setFeedback(slotId.map { "✓ 已清零 Slot \($0) 使用次数" } ?? "✓ 已清零全部槽位使用次数", error: false)
            await loadKeys()
        } catch is CancellationError {
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback("清零失败：\(error.localizedDescription)", error: true)
        }
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }
}
