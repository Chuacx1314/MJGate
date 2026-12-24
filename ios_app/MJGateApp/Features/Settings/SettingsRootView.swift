import MJGateCore
import SwiftUI
import UIKit

enum SettingsDestination: String, Hashable, Identifiable {
    case backup
    case diagnostics
    case shortcuts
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
                detailView(for: selection ?? .diagnostics)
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
        return List(selection: $selection) {
            if let dev = appModel.store.activeDevice {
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

            Section("外观与体验") {
                Picker("外观模式", selection: $store.appearance) {
                    ForEach(AppearancePreference.allCases) { mode in
                        Text(mode.title).tag(mode)
                    }
                }
                Toggle("面容 / 密码应用锁", isOn: $store.appLockEnabled)
                Toggle("触发前二次确认", isOn: $store.confirmBeforeTrigger)
            }

            Section("设备与工具") {
                Button {
                    showAddSheet = true
                } label: {
                    Label("添加 / 导入 / 近场传钥匙", systemImage: "plus.circle")
                }

                navRow(.diagnostics, title: "硬件诊断", systemImage: "waveform.path.ecg")
                navRow(.backup, title: "加密备份与恢复（.mjgbak）", systemImage: "lock.doc")
                navRow(.shortcuts, title: "捷径与 URL 触发", systemImage: "command")
                navRow(.about, title: "关于与重签说明", systemImage: "info.circle")
            }

            if appModel.store.activeDevice != nil {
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
            Label(title, systemImage: systemImage)
                .tag(dest)
        } else {
            NavigationLink(value: dest) {
                Label(title, systemImage: systemImage)
            }
        }
    }

    @ViewBuilder
    private func detailView(for dest: SettingsDestination) -> some View {
        switch dest {
        case .diagnostics:
            DiagnosticsView()
                .environment(appModel)
        case .backup:
            BackupView()
                .environment(appModel)
        case .shortcuts:
            ShortcutsConfigView()
                .environment(appModel)
        case .about:
            AboutView()
        }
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
                NavigationStack {
                    ScrollView {
                        VStack(spacing: 20) {
                            QRCodeImageView(content: shareTokenString, size: 240)
                            Text("仅在需要迁移本机同一槽位时使用。多人使用请由管理员在钥匙管理中签发独立槽位。")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                                .padding(.horizontal)
                            Button {
                                UIPasteboard.general.string = shareTokenString
                                HapticsManager.shared.successDoublePulse()
                            } label: {
                                Label("复制 MJG1: 口令", systemImage: "doc.on.doc")
                            }
                            .adaptiveProminentGlassButton()

                            ShareLink(item: shareTokenString) {
                                Label("隔空投送 / 系统分享", systemImage: "square.and.arrow.up")
                            }
                            .adaptiveGlassButton()
                        }
                        .padding(24)
                    }
                    .navigationTitle("分享钥匙")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("完成") { showShareSheet = false }
                        }
                    }
                }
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
                if token.isEmpty {
                    Text("当前未生成 Token，外部 mjgate:// 触发处于 Fail-Closed 拒绝状态。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                } else {
                    Text("已启用校验 Token（已安全保存于钥匙串）")
                        .font(.footnote)
                        .foregroundStyle(Color.mjSage)
                    Button("复制 CH1 触发 URL") {
                        UIPasteboard.general.string = "mjgate://trigger?ch=1&t=\(token)"
                        copied = true
                    }
                    Button("复制 CH2 触发 URL") {
                        UIPasteboard.general.string = "mjgate://trigger?ch=2&t=\(token)"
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
                    }
                }
                if copied {
                    Text("已复制到剪贴板，可粘贴到「快捷指令 → 打开 URL」用于操作按钮、轻点背面、NFC 贴纸或 CarPlay 自动化。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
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
                LabeledContent("协议对齐", value: "Crypto v1 · 固件 v1.0.11")
            }
            Section("免费个人签名重签提示") {
                Text("使用 AltStore / SideStore / Sideloadly 每 7 天续签或升级版本时，请使用相同的 Apple ID 直接覆盖重签，切勿卸载旧包，否则沙盒与 Keychain 中的钥匙和防重放计数器会丢失。建议定期导出 .mjgbak 加密备份。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("关于")
    }
}
