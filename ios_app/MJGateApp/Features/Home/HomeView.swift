import MJGateCore
import SwiftUI

struct HomeView: View {
    @Environment(AppModel.self) private var appModel
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.openURL) private var openURL
    @State private var cameraZoomActive = false

    var body: some View {
        @Bindable var model = appModel
        ZStack {
            AmbientCanvasBackground()

            VStack(spacing: 0) {
                topBar
                    .padding(.horizontal, 16)
                    .padding(.top, 10)
                    .padding(.bottom, 8)

                if let device = appModel.store.activeDevice {
                    let showCamera = appModel.store.cameraPreviewEnabled && device.hasCameraConfig
                    GeometryReader { geo in
                        let useSideBySide = geo.size.width > geo.size.height
                        let landscapeCardHeight = min(max(geo.size.height - 32, 260), 560)
                        let portraitCardHeight = min(max((geo.size.height - 52) * 0.44, 210), 320)
                        ScrollView(.vertical, showsIndicators: false) {
                            Group {
                                if showCamera {
                                    if useSideBySide {
                                        // Landscape: 62% camera + 38% stacked gate cards
                                        HStack(spacing: 16) {
                                            CameraPreviewCard(
                                                device: device,
                                                onOpenFullscreen: { hd, snap in
                                                    appModel.fullscreenPreferHd = hd
                                                    appModel.fullscreenBackdrop = snap
                                                    appModel.showCameraFullscreen = true
                                                },
                                                onZoomActiveChanged: { active in cameraZoomActive = active }
                                            )
                                            .frame(width: max(280, (geo.size.width - 48) * 0.62))
                                            .frame(height: max(260, geo.size.height - 28))

                                            VStack(spacing: 14) {
                                                channelCard(device: device, ch: 1)
                                                channelCard(device: device, ch: 2)
                                            }
                                            .frame(maxWidth: .infinity)
                                            .frame(height: max(260, geo.size.height - 28))
                                        }
                                    } else {
                                        // Portrait / narrow window: 16:9 preview + side-by-side compact gate cards (capped <= 680pt)
                                        VStack(spacing: 14) {
                                            CameraPreviewCard(
                                                device: device,
                                                onOpenFullscreen: { hd, snap in
                                                    appModel.fullscreenPreferHd = hd
                                                    appModel.fullscreenBackdrop = snap
                                                    appModel.showCameraFullscreen = true
                                                },
                                                onZoomActiveChanged: { active in cameraZoomActive = active }
                                            )
                                            .aspectRatio(16.0 / 9.0, contentMode: .fit)

                                            HStack(spacing: 14) {
                                                channelCard(device: device, ch: 1)
                                                    .frame(minHeight: 196, maxHeight: 248)
                                                channelCard(device: device, ch: 2)
                                                    .frame(minHeight: 196, maxHeight: 248)
                                            }
                                        }
                                        .frame(maxWidth: 680)
                                        .padding(.vertical, 12)
                                    }
                                } else if useSideBySide {
                                    HStack(spacing: 18) {
                                        channelCard(device: device, ch: 1)
                                        channelCard(device: device, ch: 2)
                                    }
                                    .frame(height: landscapeCardHeight)
                                } else {
                                    // Portrait / narrow window: vertically stacked cards (capped <= 680pt)
                                    VStack(spacing: 16) {
                                        channelCard(device: device, ch: 1)
                                            .frame(height: portraitCardHeight)
                                        channelCard(device: device, ch: 2)
                                            .frame(height: portraitCardHeight)
                                    }
                                    .frame(maxWidth: 680)
                                    .padding(.vertical, 12)
                                }
                            }
                            .padding(.horizontal, 16)
                            .frame(maxWidth: .infinity, minHeight: geo.size.height, alignment: .center)
                        }
                        .scrollDisabled(cameraZoomActive)
                        .refreshable {
                            guard !cameraZoomActive else { return }
                            await appModel.refreshStatus(silent: false)
                        }
                    }
                } else {
                    emptyStateView
                }

                bottomStatusBar
                    .padding(.horizontal, 16)
                    .padding(.bottom, 6)
            }

            // Hidden keyboard shortcut buttons for iPadOS Magic Keyboard / Mac
            if !appModel.showAddDevice && !appModel.showSettings {
                keyboardShortcuts
            }
        }
        .sheet(isPresented: $model.showAddDevice) {
            AddDeviceView()
                .environment(appModel)
        }
        .sheet(isPresented: $model.showSettings) {
            SettingsRootView()
                .environment(appModel)
        }
        .fullScreenCover(isPresented: $model.showCameraFullscreen) {
            if let dev = appModel.store.activeDevice, dev.hasCameraConfig {
                CameraFullscreenView(
                    device: dev,
                    initialPreferHd: appModel.fullscreenPreferHd,
                    initialBackdrop: appModel.fullscreenBackdrop
                )
                .environment(appModel)
            }
        }
        .alert("需要手动连接门控热点", isPresented: $model.showManualApPrompt) {
            Button("打开系统设置") {
                if let url = URL(string: UIApplication.openSettingsURLString) {
                    openURL(url)
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("免费个人签名无法自动切换 Wi-Fi。请前往「系统设置 → 无线局域网」手动连接热点 \(model.manualApSsidHint)，返回应用后会自动通过 192.168.4.1 连接。")
        }
        .confirmationDialog(
            "确认触发门控？",
            isPresented: Binding(
                get: { appModel.pendingConfirmChannel != nil },
                set: { if !$0 { appModel.pendingConfirmChannel = nil } }
            ),
            titleVisibility: .visible
        ) {
            if let ch = appModel.pendingConfirmChannel, let dev = appModel.store.activeDevice {
                Button("触发「\(dev.channelLabel(ch))」") {
                    appModel.pendingConfirmChannel = nil
                    Task { await appModel.triggerChannel(ch, bypassConfirm: true) }
                }
            }
            Button("取消", role: .cancel) {
                appModel.pendingConfirmChannel = nil
            }
        }
    }

    private var topBar: some View {
        AdaptiveGlassContainer(spacing: 10) {
            HStack(spacing: 10) {
                deviceSwitcherMenu
                Spacer(minLength: 8)
                linkModeMenu
                settingsButton
            }
        }
    }

    private var deviceSwitcherMenu: some View {
        Menu {
            ForEach(appModel.store.devices) { dev in
                Button {
                    appModel.switchDevice(to: dev)
                } label: {
                    if dev.id == appModel.store.activeDevice?.id {
                        Label(dev.displayName, systemImage: "checkmark")
                    } else {
                        Text(dev.displayName)
                    }
                }
            }
            Divider()
            Button {
                appModel.showAddDevice = true
            } label: {
                Label("添加 / 导入设备", systemImage: "plus")
            }
        } label: {
            HStack(spacing: 8) {
                Circle()
                    .fill(statusDotColor)
                    .frame(width: 8, height: 8)
                    .shadow(color: statusDotColor.opacity(0.6), radius: 4)
                Text(appModel.store.activeDevice?.displayName ?? "MJGate")
                    .font(.headline.weight(.semibold))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                Image(systemName: "chevron.down")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 9)
            .adaptiveGlassCapsule(interactive: true)
        }
        .hoverEffect(.highlight)
    }

    private var linkModeMenu: some View {
        Menu {
            ForEach(TransportMode.allCases) { mode in
                Button {
                    appModel.switchTransportMode(mode)
                } label: {
                    if appModel.store.transportMode == mode {
                        Label(mode.fullLabel, systemImage: "checkmark")
                    } else {
                        Text(mode.fullLabel)
                    }
                }
            }
        } label: {
            HStack(spacing: 6) {
                if appModel.isRefreshingStatus {
                    ProgressView()
                        .controlSize(.mini)
                } else {
                    Image(systemName: linkSymbolName)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(linkAccentColor)
                }
                Text(appModel.store.transportMode.shortLabel)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.primary)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 9)
            .adaptiveGlassCapsule(interactive: true)
        }
        .hoverEffect(.highlight)
    }

    private var settingsButton: some View {
        Button {
            appModel.showSettings = true
        } label: {
            Image(systemName: "gearshape.fill")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(.primary)
                .frame(width: 38, height: 38)
                .adaptiveGlassCapsule(interactive: true)
        }
        .buttonStyle(.plain)
        .hoverEffect(.highlight)
        .accessibilityLabel("设置")
    }

    private func channelCard(device: GateDeviceProfile, ch: Int) -> some View {
        GateControlCard(
            channel: ch,
            title: device.channelLabel(ch),
            iconId: device.channelIcon(ch),
            circleStyle: device.channelStyle(ch),
            mode: device.channelMode(ch),
            visualState: ch == 1 ? appModel.ch1Visual : appModel.ch2Visual,
            badgeText: ch == 1 ? appModel.ch1Badge : appModel.ch2Badge,
            onTap: { appModel.requestTrigger(ch) },
            onHoldStart: { appModel.holdStart(ch) },
            onHoldStop: { appModel.holdStop(ch) }
        )
    }

    private var bottomStatusBar: some View {
        HStack {
            Text(appModel.bannerText)
                .font(.caption.weight(.medium))
                .monospacedDigit()
                .foregroundStyle(bannerColor)
                .lineLimit(1)
                .truncationMode(.tail)
                .contentTransition(.opacity)
        }
        .frame(maxWidth: .infinity)
        .frame(height: 26)
    }

    private var emptyStateView: some View {
        ContentUnavailableView {
            Label("还没有门控设备", systemImage: "door.garage.closed")
        } description: {
            Text("扫描或粘贴管理员分享的 MJG1: 钥匙、近场接收，或恢复 .mjgbak 加密备份。")
        } actions: {
            PrimaryGlassButton {
                appModel.showAddDevice = true
            } label: {
                Text("添加 / 导入设备")
            }

            Button("从备份恢复") {
                appModel.showSettings = true
            }
            .adaptiveGlassButton()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var keyboardShortcuts: some View {
        Group {
            Button("") { appModel.requestTrigger(1) }
                .keyboardShortcut("1", modifiers: [])
            Button("") { appModel.requestTrigger(2) }
                .keyboardShortcut("2", modifiers: [])
            Button("") { Task { await appModel.refreshStatus(silent: false) } }
                .keyboardShortcut("r", modifiers: [])
            Button("") { appModel.showSettings = true }
                .keyboardShortcut(",", modifiers: .command)
        }
        .frame(width: 0, height: 0)
        .opacity(0.001)
        .accessibilityHidden(true)
    }

    private var statusDotColor: Color {
        switch appModel.activeLink {
        case .lan: return .mjSage
        case .remote: return .mjRemoteBlue
        case .ble: return Color.primary.opacity(0.75)
        case .ap: return .mjAmber
        case .offline: return .secondary.opacity(0.55)
        }
    }

    private var linkAccentColor: Color {
        switch appModel.activeLink {
        case .lan: return .mjSage
        case .remote: return .mjRemoteBlue
        case .ap: return .mjAmber
        default: return .secondary
        }
    }

    private var linkSymbolName: String {
        switch appModel.store.transportMode {
        case .ble: return "dot.radiowaves.left.and.right"
        case .lan: return "wifi"
        case .ap: return "antenna.radiowaves.left.and.right"
        case .remote: return "globe"
        case .auto:
            switch appModel.activeLink {
            case .lan: return "wifi"
            case .remote: return "globe"
            case .ble: return "dot.radiowaves.left.and.right"
            case .ap: return "antenna.radiowaves.left.and.right"
            case .offline: return "bolt.horizontal.circle"
            }
        }
    }

    private var bannerColor: Color {
        switch appModel.bannerTone {
        case .idle: return .secondary
        case .sending: return .primary
        case .success: return .mjSage
        case .error: return .mjCoral
        }
    }
}
