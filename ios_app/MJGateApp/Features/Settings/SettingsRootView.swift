import MJGateCore
import SwiftUI
import UIKit

enum SettingsDestination: String, Hashable, Identifiable {
    case relayConfig
    case keyManagement
    case networkConfig
    case cameraConfig
    case auditSecurity
    case otaCenter
    case geofence
    case backup
    case diagnostics
    case liveActivity
    case shortcuts
    case updates
    case about
    var id: String { rawValue }
}

struct SettingsRootView: View {
    @Environment(AppModel.self) private var appModel
    @Environment(\.dismiss) private var dismiss
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass

    @State private var selection: SettingsDestination? = .diagnostics
    @State private var showRenameAlert = false
    @State private var renameDraft = ""
    @State private var showShareSheet = false
    @State private var showAddSheet = false
    @State private var showDeleteConfirm = false
    @State private var shareTokenString = ""

    var body: some View {
        if horizontalSizeClass == .regular {
            NavigationSplitView {
                sidebarList
                    .navigationTitle("设置")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("完成") { dismiss() }
                        }
                    }
            } detail: {
                NavigationStack {
                    detailView(for: selection ?? .diagnostics)
                        .id(selection ?? .diagnostics)
                }
            }
            .modifier(SettingsAlertsAndSheets(
                appModel: appModel,
                showRenameAlert: $showRenameAlert,
                renameDraft: $renameDraft,
                showShareSheet: $showShareSheet,
                showAddSheet: $showAddSheet,
                showDeleteConfirm: $showDeleteConfirm,
                shareTokenString: shareTokenString
            ))
        } else {
            NavigationStack {
                sidebarList
                    .navigationTitle("设置")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("完成") { dismiss() }
                        }
                    }
                    .navigationDestination(for: SettingsDestination.self) { dest in
                        detailView(for: dest)
                    }
            }
            .modifier(SettingsAlertsAndSheets(
                appModel: appModel,
                showRenameAlert: $showRenameAlert,
                renameDraft: $renameDraft,
                showShareSheet: $showShareSheet,
                showAddSheet: $showAddSheet,
                showDeleteConfirm: $showDeleteConfirm,
                shareTokenString: shareTokenString
            ))
        }
    }

    private var sidebarList: some View {
        @Bindable var store = appModel.store
        let activeDev = appModel.store.activeDevice
        let isAdmin = (activeDev?.role == .admin)

        // Plain List (NEVER List(selection:)) so NavigationLink rows on iPhone and
        // explicit Button rows on iPad always respond reliably across iOS 17–26.
        return List {
            if let dev = activeDev {
                Section {
                    Button {
                        renameDraft = dev.displayName
                        showRenameAlert = true
                    } label: {
                        HStack(spacing: 12) {
                            ZStack {
                                Circle()
                                    .fill(Color.primary.opacity(0.08))
                                    .frame(width: 44, height: 44)
                                GateIconView(iconId: dev.ch1Icon, channel: 1, size: 22)
                                    .foregroundStyle(.primary)
                            }
                            VStack(alignment: .leading, spacing: 3) {
                                Text(dev.displayName)
                                    .font(.headline)
                                    .foregroundStyle(.primary)
                                Text("\(dev.role.displayName) · 槽位 \(dev.slotId)\(dev.lastFwVersion.isEmpty ? "" : " · v\(dev.lastFwVersion)")")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: "pencil")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }

                    Button {
                        if let tok = try? appModel.buildShareToken(for: dev) {
                            shareTokenString = tok
                            showShareSheet = true
                        }
                    } label: {
                        Label("分享本机钥匙（MJG1:）", systemImage: "square.and.arrow.up")
                    }
                }
            }

            if isAdmin {
                Section("管理员配置") {
                    navRow(.relayConfig, title: "继电器与外观", systemImage: "slider.horizontal.3")
                    navRow(.keyManagement, title: "钥匙管理（16 槽位）", systemImage: "key.fill")
                    navRow(.networkConfig, title: "网络与远程通道", systemImage: "network")
                    navRow(.cameraConfig, title: "摄像头与代理（:1986）", systemImage: "video.fill")
                    navRow(.auditSecurity, title: "记录与安全", systemImage: "shield.lefthalf.filled")
                    navRow(.otaCenter, title: "OTA 升级中心", systemImage: "arrow.up.circle")
                }
            }

            Section("外观与体验") {
                Picker("外观模式", selection: $store.appearance) {
                    ForEach(AppearancePreference.allCases) { mode in
                        Text(mode.title).tag(mode)
                    }
                }
                Toggle("面容 / 密码应用锁", isOn: $store.appLockEnabled)
                    .tint(.mjSage)
                Toggle("触发前二次确认", isOn: $store.confirmBeforeTrigger)
                    .tint(.mjSage)
            }

            Section("设备与工具") {
                Button {
                    showAddSheet = true
                } label: {
                    Label("添加 / 导入 / 近场传钥匙", systemImage: "plus.circle")
                }

                navRow(.geofence, title: "GPS 地理围栏", systemImage: "map")
                navRow(.liveActivity, title: "灵动岛与实时活动", systemImage: "platter.filled.top.and.arrow.up.iphone")
                navRow(.diagnostics, title: "硬件诊断", systemImage: "waveform.path.ecg")
                navRow(.backup, title: "加密备份与恢复（.mjgbak）", systemImage: "lock.doc")
                navRow(.shortcuts, title: "捷径与 URL 触发", systemImage: "command")
                navRow(.updates, title: "检查更新", systemImage: "arrow.triangle.2.circlepath")
                navRow(.about, title: "关于与重签说明", systemImage: "info.circle")
            }

            if activeDev != nil {
                Section {
                    Button("移除当前设备", role: .destructive) {
                        showDeleteConfirm = true
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func navRow(_ dest: SettingsDestination, title: String, systemImage: String) -> some View {
        if horizontalSizeClass == .regular {
            let isSelected = (selection ?? .diagnostics) == dest
            Button {
                HapticsManager.shared.selection()
                selection = dest
            } label: {
                HStack(spacing: 12) {
                    Label(title, systemImage: systemImage)
                        .foregroundStyle(.primary)
                    Spacer()
                    if isSelected {
                        Image(systemName: "chevron.right")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .listRowBackground(isSelected ? Color.primary.opacity(0.09) : nil)
        } else {
            NavigationLink(value: dest) {
                Label(title, systemImage: systemImage)
            }
        }
    }

    @ViewBuilder
    private func detailView(for dest: SettingsDestination) -> some View {
        let isAdmin = (appModel.store.activeDevice?.role == .admin)
        switch dest {
        case .relayConfig:
            if isAdmin { RelayConfigView().environment(appModel) } else { adminLockedPlaceholder }
        case .keyManagement:
            if isAdmin { KeyManagementView().environment(appModel) } else { adminLockedPlaceholder }
        case .networkConfig:
            if isAdmin { NetworkConfigView().environment(appModel) } else { adminLockedPlaceholder }
        case .cameraConfig:
            if isAdmin { CameraConfigView().environment(appModel) } else { adminLockedPlaceholder }
        case .auditSecurity:
            if isAdmin { AuditSecurityView().environment(appModel) } else { adminLockedPlaceholder }
        case .otaCenter:
            if isAdmin { OtaCenterView().environment(appModel) } else { adminLockedPlaceholder }
        case .geofence:
            GateMapPickerView().environment(appModel)
        case .diagnostics:
            DiagnosticsView().environment(appModel)
        case .liveActivity:
            LiveActivitySettingsView().environment(appModel)
        case .backup:
            BackupView().environment(appModel)
        case .shortcuts:
            ShortcutsConfigView().environment(appModel)
        case .updates:
            AppUpdateView().environment(appModel)
        case .about:
            AboutView()
        }
    }

    private var adminLockedPlaceholder: some View {
        ContentUnavailableView(
            "需要管理员权限",
            systemImage: "lock.fill",
            description: Text("当前钥匙角色为普通用户，仅支持开门与本机工具。")
        )
    }
}

private struct SettingsAlertsAndSheets: ViewModifier {
    let appModel: AppModel
    @Binding var showRenameAlert: Bool
    @Binding var renameDraft: String
    @Binding var showShareSheet: Bool
    @Binding var showAddSheet: Bool
    @Binding var showDeleteConfirm: Bool
    let shareTokenString: String

    func body(content: Content) -> some View {
        content
            .sheet(isPresented: $showAddSheet) {
                AddDeviceView()
                    .environment(appModel)
            }
            .alert("重命名设备", isPresented: $showRenameAlert) {
                TextField("设备名称", text: $renameDraft)
                Button("保存") {
                    if let dev = appModel.store.activeDevice {
                        appModel.store.renameDevice(id: dev.id, newName: renameDraft)
                    }
                }
                Button("取消", role: .cancel) {}
            }
            .confirmationDialog("确定从本机移除该设备钥匙？", isPresented: $showDeleteConfirm, titleVisibility: .visible) {
                Button("移除设备", role: .destructive) {
                    if let dev = appModel.store.activeDevice {
                        appModel.store.deleteDevice(id: dev.id)
                    }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("移除前请确认已导出 .mjgbak 备份，本操作不会删除门控固件上的槽位。")
            }
            .sheet(isPresented: $showShareSheet) {
                KeyShareSheet(
                    title: "分享钥匙",
                    subtitle: "仅在需要迁移本机同一槽位时使用。多人使用请由管理员在钥匙管理中签发独立槽位。",
                    shareTokenString: shareTokenString
                )
            }
    }
}

private struct ShortcutsConfigView: View {
    @Environment(AppModel.self) private var appModel
    @State private var token: String = ""
    @State private var copied = false

    var body: some View {
        Form {
            Section {
                Text("已内置原生 App Intents：打开系统「快捷指令」App 搜索「MJGate」，即可直接添加「触发通道 1 / 通道 2」，并绑定到操作按钮、轻点背面、NFC 贴纸或 CarPlay 自动化。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            } header: {
                Text("系统快捷指令（推荐）")
            }

            Section {
                if token.isEmpty {
                    Text("当前未生成 Token，外部 mjgate:// 触发处于 Fail-Closed 拒绝状态。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                } else {
                    Text("已启用校验 Token（已安全保存于钥匙串）")
                        .font(.footnote)
                        .foregroundStyle(Color.mjSageText)
                    Button("复制 CH1 触发 URL") {
                        SensitivePasteboard.copy("mjgate://trigger?ch=1&t=\(token)", expirationSeconds: 120)
                        copied = true
                    }
                    Button("复制 CH2 触发 URL") {
                        SensitivePasteboard.copy("mjgate://trigger?ch=2&t=\(token)", expirationSeconds: 120)
                        copied = true
                    }
                }
                Button(token.isEmpty ? "生成随机 Token" : "重新生成 Token（旧链接立即失效）") {
                    token = appModel.store.regenerateShortcutToken()
                    copied = false
                }
                if !token.isEmpty {
                    Button("清空并禁用外部触发", role: .destructive) {
                        appModel.store.clearShortcutToken()
                        token = ""
                        copied = false
                    }
                }
                if copied {
                    Text("已复制到剪贴板，可粘贴到「快捷指令 → 打开 URL」用于操作按钮、轻点背面、NFC 贴纸或 CarPlay 自动化。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            } header: {
                Text("URL Scheme 安全触发（Fail-Closed）")
            } footer: {
                Text("免费个人签名默认无 App Group，通过拉起主 App 执行开门可避免多进程并发撞 ERR_REPLAY。")
            }
        }
        .navigationTitle("捷径与 URL 触发")
        .onAppear {
            token = appModel.store.shortcutToken
        }
    }
}

private struct AboutView: View {
    var body: some View {
        Form {
            Section("版本信息") {
                LabeledContent("应用名称", value: "MJGate")
                LabeledContent("版本号", value: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.0.0")
                LabeledContent("构建号", value: Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "1")
                LabeledContent("协议对齐", value: "Crypto v1 · 固件 v1.0.13 · :1986")
            }
            Section("免费个人签名重签提示") {
                Text("使用 AltStore / SideStore / Sideloadly 每 7 天续签或升级版本时，请使用相同的 Apple ID 直接覆盖重签，切勿卸载旧包，否则沙盒与 Keychain 中的钥匙和防重放计数器会丢失。建议定期导出 .mjgbak 加密备份。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .navigationTitle("关于")
    }
}
