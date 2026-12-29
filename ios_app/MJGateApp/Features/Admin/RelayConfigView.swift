import MJGateCore
import SwiftUI

struct RelayConfigView: View {
    @Environment(AppModel.self) private var appModel

    @State private var selectedCh = 1
    @State private var channels: [RelayChannelConfig] = [
        RelayChannelConfig(ch: 1, label: "大门", mode: .inching, inchingMs: 500, cooldownMs: 800, maxOnSec: 0, interlockDeadMs: 250, countdownSec: 60, powerPolicy: .forceOff),
        RelayChannelConfig(ch: 2, label: "单扇门", mode: .inching, inchingMs: 500, cooldownMs: 800, maxOnSec: 0, interlockDeadMs: 250, countdownSec: 60, powerPolicy: .forceOff)
    ]
    @State private var chIcons: [String] = [GateIconCatalog.defaultCh1Icon, GateIconCatalog.defaultCh2Icon]
    @State private var chStyles: [ButtonCircleStyle] = [.white, .white]
    @State private var linkage = LinkageConfig(enabled: false, triggerCh: 1, targetCh: 2, delayMs: 1500, targetOffSec: 30)

    @State private var loadedConfig: RelayAllConfig?
    @State private var loadedIcons: (String, String) = (GateIconCatalog.defaultCh1Icon, GateIconCatalog.defaultCh2Icon)
    @State private var loadedStyles: (ButtonCircleStyle, ButtonCircleStyle) = (.white, .white)
    @State private var initialFormChannels: [RelayChannelConfig] = []
    @State private var initialFormLinkage = LinkageConfig(enabled: false, triggerCh: 1, targetCh: 2, delayMs: 1500, targetOffSec: 30)

    @State private var syncState: AdminSyncState = .idle
    @State private var saveState: SaveButtonState = .idle
    @State private var feedbackText: String?
    @State private var feedbackIsError = false
    @State private var saveResetTask: Task<Void, Never>?

    private var currentIdx: Int { selectedCh == 2 ? 1 : 0 }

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

            Section {
                Picker("通道", selection: $selectedCh) {
                    Text("CH1 · \(channels[0].label)").tag(1)
                    Text("CH2 · \(channels[1].label)").tag(2)
                }
                .pickerStyle(.segmented)
            }

            Section {
                TextField("按钮名称", text: Binding(
                    get: { channels[currentIdx].label },
                    set: { channels[currentIdx].label = $0 }
                ))

                Picker("圆钮底色风格", selection: Binding(
                    get: { chStyles[currentIdx] },
                    set: { chStyles[currentIdx] = $0 }
                )) {
                    ForEach(ButtonCircleStyle.allCases) { st in
                        Text(st.label).tag(st)
                    }
                }

                iconGridView
                    .padding(.vertical, 6)
            } header: {
                Text("外观定制（仅本地 0ms 保存并同步进 MJG1:）")
            }

            Section("继电器工作模式") {
                Picker("模式", selection: Binding(
                    get: { channels[currentIdx].mode },
                    set: { channels[currentIdx].mode = $0 }
                )) {
                    ForEach(RelayMode.allCases) { m in
                        Text("\(m.title)（\(m.subtitle)）").tag(m)
                    }
                }

                numberRow("点动时长 (100~60000 ms)", value: Binding(
                    get: { channels[currentIdx].inchingMs },
                    set: { channels[currentIdx].inchingMs = $0 }
                ))
                numberRow("防连击冷却 (0~10000 ms)", value: Binding(
                    get: { channels[currentIdx].cooldownMs },
                    set: { channels[currentIdx].cooldownMs = $0 }
                ))
                numberRow("最长通电保护 (秒, 0=不限)", value: Binding(
                    get: { channels[currentIdx].maxOnSec },
                    set: { channels[currentIdx].maxOnSec = $0 }
                ))
                numberRow("互锁死区延时 (50~5000 ms)", value: Binding(
                    get: { channels[currentIdx].interlockDeadMs },
                    set: { channels[currentIdx].interlockDeadMs = $0 }
                ))
                numberRow("倒计时时长 (1~86400 秒)", value: Binding(
                    get: { channels[currentIdx].countdownSec },
                    set: { channels[currentIdx].countdownSec = $0 }
                ))

                Picker("上电策略", selection: Binding(
                    get: { channels[currentIdx].powerPolicy },
                    set: { channels[currentIdx].powerPolicy = $0 }
                )) {
                    ForEach(PowerPolicy.allCases) { pol in
                        Text(pol.title).tag(pol)
                    }
                }
            }

            Section("双路联动") {
                Toggle("启用联动", isOn: $linkage.enabled)
                    .tint(.mjSage)
                Picker("联动方向", selection: Binding(
                    get: { linkage.triggerCh == 1 ? 1 : 2 },
                    set: { dir in
                        linkage.triggerCh = dir
                        linkage.targetCh = (dir == 1 ? 2 : 1)
                    }
                )) {
                    Text("CH1 → CH2").tag(1)
                    Text("CH2 → CH1").tag(2)
                }
                numberRow("触发延时 (0~60000 ms)", value: $linkage.delayMs)
                numberRow("目标自动关闭 (秒, 0=按目标模式)", value: $linkage.targetOffSec)
            }
        }
        .navigationTitle("继电器与外观")
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                SaveActionButton(state: saveState) {
                    Task { await saveChanges() }
                }
            }
        }
        .refreshable {
            await loadRemote()
        }
        .onAppear {
            hydrateFromLocal()
            Task { await loadRemote() }
        }
    }

    private var iconGridView: some View {
        let cols = [GridItem(.adaptive(minimum: 56), spacing: 10)]
        let selectedIcon = GateIconCatalog.normalize(chIcons[currentIdx], defaultChannel: selectedCh)
        let style = chStyles[currentIdx]
        return LazyVGrid(columns: cols, spacing: 10) {
            ForEach(GateIconCatalog.items) { item in
                let isSelected = (item.id == selectedIcon)
                Button {
                    HapticsManager.shared.selection()
                    chIcons[currentIdx] = item.id
                } label: {
                    VStack(spacing: 4) {
                        ZStack {
                            Circle()
                                .fill(style == .white ? Color.white : Color(hex: 0x282A2C))
                                .frame(width: 44, height: 44)
                                .shadow(color: .black.opacity(isSelected ? 0.25 : 0.08), radius: isSelected ? 6 : 2, y: 2)
                                .overlay {
                                    Circle()
                                        .strokeBorder(isSelected ? Color.mjSage : Color.primary.opacity(0.12), lineWidth: isSelected ? 2.5 : 0.7)
                                }
                            GateIconView(iconId: item.id, channel: selectedCh, size: 20)
                                .foregroundStyle(style == .white ? Color.mjCharcoal : Color(hex: 0xE3E3E3))
                        }
                        Text(item.label)
                            .font(.caption2)
                            .foregroundStyle(isSelected ? .primary : .secondary)
                            .lineLimit(1)
                    }
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func numberRow(_ title: String, value: Binding<Int>) -> some View {
        HStack {
            Text(title)
                .font(.subheadline)
            Spacer()
            TextField("0", value: value, format: .number.grouping(.never))
                .keyboardType(.numberPad)
                .multilineTextAlignment(.trailing)
                .monospacedDigit()
                .frame(width: 96)
        }
    }

    private func hydrateFromLocal() {
        guard let dev = appModel.store.activeDevice else { return }
        channels = [
            RelayChannelConfig(ch: 1, label: dev.ch1Label, mode: dev.ch1Mode, inchingMs: dev.ch1InchingMs, cooldownMs: dev.ch1CooldownMs, maxOnSec: 0, interlockDeadMs: 250, countdownSec: dev.ch1CountdownSec, powerPolicy: .forceOff),
            RelayChannelConfig(ch: 2, label: dev.ch2Label, mode: dev.ch2Mode, inchingMs: dev.ch2InchingMs, cooldownMs: dev.ch2CooldownMs, maxOnSec: 0, interlockDeadMs: 250, countdownSec: dev.ch2CountdownSec, powerPolicy: .forceOff)
        ]
        chIcons = [GateIconCatalog.normalize(dev.ch1Icon, defaultChannel: 1), GateIconCatalog.normalize(dev.ch2Icon, defaultChannel: 2)]
        chStyles = [dev.ch1Style, dev.ch2Style]
        loadedIcons = (chIcons[0], chIcons[1])
        loadedStyles = (chStyles[0], chStyles[1])
        initialFormChannels = channels
        initialFormLinkage = linkage
    }

    private func loadRemote() async {
        guard let dev = appModel.store.activeDevice else { return }
        syncState = .loading("正在同步继电器配置...")
        appModel.router.invalidateProbes(profileId: dev.id)
        do {
            let res = try await appModel.router.executeCommand(profile: dev, cmd: "relay_config_get", allowSoftAp: false)
            let parsed = try GateCommandCodec.parseRelayConfig(res.json)
            if parsed.channels.count >= 2 {
                channels = parsed.channels
            }
            linkage = parsed.linkage
            loadedConfig = parsed
            initialFormChannels = channels
            initialFormLinkage = linkage
            syncState = .synced(link: res.link.shortCode, latencyMs: res.latencyMs, at: Date())
            feedbackText = nil
        } catch is CancellationError {
        } catch {
            syncState = .cachedError(error.localizedDescription)
        }
    }

    private func saveChanges() async {
        guard let dev = appModel.store.activeDevice else { return }
        let trimmed0 = channels[0].label.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmed1 = channels[1].label.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed0.isEmpty { channels[0].label = trimmed0 }
        if !trimmed1.isEmpty { channels[1].label = trimmed1 }

        let diff = RelayDirtyChecker.compute(
            loadedConfig: loadedConfig,
            loadedIcons: loadedIcons,
            loadedStyles: loadedStyles,
            initialFormChannels: initialFormChannels,
            initialFormLinkage: initialFormLinkage,
            currentChannels: channels,
            currentLinkage: linkage,
            currentIcons: (chIcons[0], chIcons[1]),
            currentStyles: (chStyles[0], chStyles[1])
        )
        guard diff.hasAnyChange else {
            setFeedback("未检测到修改", error: false)
            return
        }
        if diff.deviceAttemptedWhileUnsynced {
            HapticsManager.shared.errorThud()
            setFeedback("尚未从门控同步最新继电器配置，为防覆盖请先下拉刷新", error: true)
            return
        }
        if diff.ch1Changed, let err = RelayConfigValidator.validate(channels[0]) {
            setFeedback("CH1: \(err)", error: true); return
        }
        if diff.ch2Changed, let err = RelayConfigValidator.validate(channels[1]) {
            setFeedback("CH2: \(err)", error: true); return
        }
        if diff.linkageChanged, let err = RelayConfigValidator.validate(linkage) {
            setFeedback("联动: \(err)", error: true); return
        }

        saveResetTask?.cancel()
        saveState = .saving
        HapticsManager.shared.tapSending()

        if diff.iconChanged {
            appModel.store.updateDeviceProfile(id: dev.id) { p in
                p.ch1Icon = chIcons[0]
                p.ch2Icon = chIcons[1]
                p.ch1Style = chStyles[0]
                p.ch2Style = chStyles[1]
            }
            loadedIcons = (chIcons[0], chIcons[1])
            loadedStyles = (chStyles[0], chStyles[1])
        }

        let needHw = diff.ch1Changed || diff.ch2Changed || diff.linkageChanged
        guard needHw else {
            markSaved()
            syncState = .localSaved("已仅保存本机按钮样式")
            setFeedback("已仅保存本机按钮样式", error: false)
            return
        }

        do {
            var lastLink = ""
            var lastMs: Int64 = 0
            if diff.ch1Changed {
                let args1 = GateCommandCodec.buildRelayChannelArgs(channels[0], includeLinkage: false)
                let cur1 = appModel.store.device(matching: dev.id) ?? dev
                let res1 = try await appModel.router.executeCommand(profile: cur1, cmd: "relay_config_set", args: args1, allowSoftAp: false)
                lastLink = res1.link.shortCode
                lastMs = res1.latencyMs
                // Persist CH1 immediately so a failure on CH2/linkage never desyncs UI from hardware.
                if var lc = loadedConfig, !lc.channels.isEmpty {
                    lc.channels[0] = channels[0]
                    loadedConfig = lc
                }
                let savedCh1 = channels[0]
                appModel.store.updateDeviceProfile(id: dev.id) { p in
                    p.ch1Label = savedCh1.label
                    p.ch1Mode = savedCh1.mode
                    p.ch1InchingMs = savedCh1.inchingMs
                    p.ch1CooldownMs = savedCh1.cooldownMs
                    p.ch1CountdownSec = savedCh1.countdownSec
                }
            }
            if diff.ch2Changed || diff.linkageChanged {
                let args2 = GateCommandCodec.buildRelayChannelArgs(channels[1], includeLinkage: diff.linkageChanged, linkage: linkage)
                let cur2 = appModel.store.device(matching: dev.id) ?? dev
                let res2 = try await appModel.router.executeCommand(profile: cur2, cmd: "relay_config_set", args: args2, allowSoftAp: false)
                lastLink = res2.link.shortCode
                lastMs = res2.latencyMs
            }
            appModel.store.updateDeviceProfile(id: dev.id) { p in
                p.ch1Label = channels[0].label
                p.ch2Label = channels[1].label
                p.ch1Icon = chIcons[0]
                p.ch2Icon = chIcons[1]
                p.ch1Style = chStyles[0]
                p.ch2Style = chStyles[1]
                p.ch1Mode = channels[0].mode
                p.ch2Mode = channels[1].mode
                p.ch1InchingMs = channels[0].inchingMs
                p.ch2InchingMs = channels[1].inchingMs
                p.ch1CooldownMs = channels[0].cooldownMs
                p.ch2CooldownMs = channels[1].cooldownMs
                p.ch1CountdownSec = channels[0].countdownSec
                p.ch2CountdownSec = channels[1].countdownSec
            }
            loadedConfig = RelayAllConfig(channels: channels, linkage: linkage)
            initialFormChannels = channels
            initialFormLinkage = linkage
            markSaved()
            syncState = .synced(link: lastLink, latencyMs: lastMs, at: Date())
            setFeedback("已保存至门控设备 · \(lastLink) \(lastMs)ms", error: false)
        } catch is CancellationError {
            saveState = .idle
        } catch {
            saveState = .retry
            HapticsManager.shared.errorThud()
            setFeedback("保存失败：\(error.localizedDescription)", error: true)
        }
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
}
