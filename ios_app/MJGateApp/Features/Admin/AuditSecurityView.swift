import MJGateCore
import SwiftUI

struct AuditSecurityView: View {
    @Environment(AppModel.self) private var appModel

    @State private var allLogs: [AuditLogEntry] = []
    @State private var activeFilter = "ALL"
    @State private var buttonLock = false
    @State private var ttlLocked = false
    @State private var ledEnabled = true
    @State private var loadedPeriph = false
    @State private var suppressToggle = false

    @State private var syncState: AdminSyncState = .idle
    @State private var feedbackText: String?
    @State private var feedbackIsError = false

    @State private var showPinAlert = false
    @State private var newPinDraft = ""
    @State private var showRebootConfirm = false
    @State private var showResetConfirm = false

    private let filters = ["ALL", "LAN", "BLE", "REM", "AP", "MQTT", "BTN"]

    private var filteredLogs: [AuditLogEntry] {
        activeFilter == "ALL" ? allLogs : allLogs.filter { $0.src.caseInsensitiveCompare(activeFilter) == .orderedSame }
    }

    var body: some View {
        List {
            Section {
                SyncStatusBanner(state: syncState) {
                    Task { await loadAll() }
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

            Section("外设与安全") {
                Toggle("锁定板载物理按键", isOn: Binding(
                    get: { buttonLock },
                    set: { newVal in
                        guard !suppressToggle, loadedPeriph else { return }
                        buttonLock = newVal
                        Task { await pushPeriph(["button_lock": newVal], rollback: { buttonLock = !newVal }) }
                    }
                ))
                .tint(.mjSage)

                Toggle("锁定 TTL 调试串口", isOn: Binding(
                    get: { ttlLocked },
                    set: { newVal in
                        guard !suppressToggle, loadedPeriph else { return }
                        ttlLocked = newVal
                        Task { await pushPeriph(["ttl_locked": newVal], rollback: { ttlLocked = !newVal }) }
                    }
                ))
                .tint(.mjSage)

                Toggle("板载指示灯总开关（LED）", isOn: Binding(
                    get: { ledEnabled },
                    set: { newVal in
                        guard !suppressToggle, loadedPeriph else { return }
                        ledEnabled = newVal
                        Task { await pushPeriph(["led_enabled": newVal], rollback: { ledEnabled = !newVal }) }
                    }
                ))
                .tint(.mjSage)

                Button {
                    newPinDraft = ""
                    showPinAlert = true
                } label: {
                    Label("修改安装配对码（6~11 位）", systemImage: "lock.rotation")
                }

                Button {
                    Task { await triggerLedDemo() }
                } label: {
                    Label("板载灯效演示（9 秒）", systemImage: "light.beacon.max")
                }

                Button {
                    showRebootConfirm = true
                } label: {
                    Label("重启门控设备", systemImage: "arrow.clockwise")
                }

                Button(role: .destructive) {
                    showResetConfirm = true
                } label: {
                    Label("恢复出厂设置", systemImage: "exclamationmark.triangle")
                }
            }

            Section {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(filters, id: \.self) { f in
                            let selected = (activeFilter == f)
                            Button(f == "ALL" ? "全部" : f) {
                                HapticsManager.shared.selection()
                                activeFilter = f
                            }
                            .buttonStyle(.plain)
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .foregroundStyle(selected ? Color.mjCharcoal : Color.primary)
                            .background(selected ? Color.mjSage : Color.primary.opacity(0.08), in: Capsule())
                        }
                    }
                    .padding(.vertical, 2)
                }

                if filteredLogs.isEmpty {
                    Text("暂无符合条件的操作记录")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 12)
                } else {
                    ForEach(filteredLogs) { entry in
                        let isAlert = entry.action.contains("FAIL") || entry.action.contains("LOCKOUT") || entry.action.contains("DENY")
                        HStack(alignment: .top, spacing: 10) {
                            Image(systemName: isAlert ? "exclamationmark.shield.fill" : "clock")
                                .font(.caption)
                                .foregroundStyle(isAlert ? Color.mjCoral : .secondary)
                                .padding(.top, 3)
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 6) {
                                    Text(entry.action)
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(isAlert ? Color.mjCoral : .primary)
                                    Text(entry.src)
                                        .font(.caption2.weight(.semibold))
                                        .foregroundStyle(.secondary)
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 1)
                                        .background(Color.primary.opacity(0.07), in: Capsule())
                                    if entry.ch > 0 {
                                        Text("CH\(entry.ch)")
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                let actorPart = entry.actor.isEmpty ? "系统" : entry.actor
                                let slotPart = entry.slotId.map { " (Slot \($0))" } ?? ""
                                let detailPart = entry.detail.isEmpty ? "" : " · \(entry.detail)"
                                Text("\(actorPart)\(slotPart)\(detailPart) · +\(entry.uptimeS)s")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .monospacedDigit()
                            }
                        }
                        .padding(.vertical, 2)
                    }
                }
            } header: {
                Text("审计日志（最多 64 条）")
            }
        }
        .navigationTitle("记录与安全")
        .refreshable {
            await loadAll()
        }
        .onAppear {
            Task { await loadAll() }
        }
        .alert("修改安装配对码", isPresented: $showPinAlert) {
            SecureField("6~11 位数字", text: $newPinDraft)
                .keyboardType(.numberPad)
            Button("保存") {
                let pin = newPinDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                newPinDraft = ""
                if (6...11).contains(pin.count) {
                    Task { await pushPeriph(["setup_pin": pin], rollback: {}) }
                } else {
                    setFeedback("配对码长度须为 6~11 位", error: true)
                }
            }
            Button("取消", role: .cancel) { newPinDraft = "" }
        }
        .confirmationDialog("重启门控设备？", isPresented: $showRebootConfirm, titleVisibility: .visible) {
            Button("确认重启") { Task { await sendSimpleAdmin("reboot", okMsg: "重启指令已发送") } }
            Button("取消", role: .cancel) {}
        } message: {
            Text("设备将在 800ms 后重启，期间短暂不可用。")
        }
        .confirmationDialog("恢复出厂设置？", isPresented: $showResetConfirm, titleVisibility: .visible) {
            Button("确认清空并恢复出厂", role: .destructive) {
                Task { await sendSimpleAdmin("factory_reset", okMsg: "已触发恢复出厂") }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("警告：此操作将清空全部 16 槽位电子钥匙及网络配置并重启。")
        }
    }

    private func loadAll() async {
        guard let dev = appModel.store.activeDevice else { return }
        syncState = .loading("正在同步操作记录...")
        appModel.router.invalidateProbes(profileId: dev.id)
        do {
            var collected: [AuditLogEntry] = []
            var beforeSeq: UInt64 = 0
            var lastLink = ""
            var lastMs: Int64 = 0
            for _ in 0..<4 {
                var args: [String: Any] = ["limit": 16]
                if beforeSeq > 0 { args["before_seq"] = beforeSeq }
                let cur = appModel.store.device(matching: dev.id) ?? dev
                let res = try await appModel.router.executeCommand(profile: cur, cmd: "logs_get", args: args, allowSoftAp: false)
                lastLink = res.link.shortCode
                lastMs = res.latencyMs
                let page = GateCommandCodec.parseAuditLogs(res.json)
                if page.entries.isEmpty { break }
                collected.append(contentsOf: page.entries)
                if !page.hasMore || page.nextBeforeSeq == 0 || collected.count >= 64 { break }
                beforeSeq = page.nextBeforeSeq
            }
            allLogs = Array(collected.prefix(64))

            let cur2 = appModel.store.device(matching: dev.id) ?? dev
            let pRes = try await appModel.router.executeCommand(profile: cur2, cmd: "periph_get", allowSoftAp: false)
            let p = GateCommandCodec.parsePeriphConfig(pRes.json)
            suppressToggle = true
            buttonLock = p.buttonLock
            ttlLocked = p.ttlLocked
            ledEnabled = p.ledEnabled
            loadedPeriph = true
            suppressToggle = false
            syncState = .synced(link: lastLink.isEmpty ? pRes.link.shortCode : lastLink, latencyMs: lastMs > 0 ? lastMs : pRes.latencyMs, at: Date())
        } catch is CancellationError {
        } catch {
            syncState = .cachedError(error.localizedDescription)
        }
    }

    private func pushPeriph(_ args: [String: Any], rollback: () -> Void) async {
        guard let dev = appModel.store.activeDevice else { return }
        do {
            _ = try await appModel.router.executeCommand(profile: dev, cmd: "periph_set", args: args, allowSoftAp: false)
            HapticsManager.shared.successDoublePulse()
            setFeedback("✓ 安全设置已生效", error: false)
        } catch is CancellationError {
        } catch {
            suppressToggle = true
            rollback()
            suppressToggle = false
            HapticsManager.shared.errorThud()
            setFeedback("设置失败：\(error.localizedDescription)", error: true)
        }
    }

    private func triggerLedDemo() async {
        guard let dev = appModel.store.activeDevice else { return }
        do {
            _ = try await appModel.router.executeCommand(profile: dev, cmd: "led_demo", allowSoftAp: false)
            HapticsManager.shared.successDoublePulse()
            setFeedback("✓ 已触发 9 秒板载灯效轮播", error: false)
        } catch is CancellationError {
        } catch {
            setFeedback("触发失败：\(error.localizedDescription)", error: true)
        }
    }

    private func sendSimpleAdmin(_ cmd: String, okMsg: String) async {
        guard let dev = appModel.store.activeDevice else { return }
        do {
            _ = try await appModel.router.executeCommand(profile: dev, cmd: cmd, allowSoftAp: false)
            HapticsManager.shared.successDoublePulse()
            setFeedback("✓ \(okMsg)", error: false)
        } catch is CancellationError {
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback("失败：\(error.localizedDescription)", error: true)
        }
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }
}
