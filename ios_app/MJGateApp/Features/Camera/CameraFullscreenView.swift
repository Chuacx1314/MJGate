import MJGateCore
import SwiftUI

struct CameraFullscreenView: View {
    @Environment(AppModel.self) private var appModel
    @Environment(\.dismiss) private var dismiss

    let device: GateDeviceProfile
    let initialPreferHd: Bool
    let initialBackdrop: UIImage?

    @State private var isHd = false
    @State private var backdrop: UIImage?
    @State private var overlayVisible = true
    @State private var hideTask: Task<Void, Never>?

    // Zoom (1x..5x)
    @State private var scale: CGFloat = 1.0
    @State private var baseScale: CGFloat = 1.0
    @State private var offset: CGSize = .zero
    @State private var lastOffset: CGSize = .zero

    // Draggable edge-snapping floating capsule
    @State private var capsuleExpanded = true
    @State private var dockedRight = true
    @State private var capsuleOffset: CGSize = .zero
    @State private var dragStartY: CGFloat?
    @State private var capsuleYFraction: CGFloat = 0.56

    private var isPlayingThisDevice: Bool {
        appModel.cameraSession.isPlaying && appModel.cameraSession.activeDeviceId == device.deviceId
    }

    var body: some View {
        GeometryReader { geo in
            let safe = geo.safeAreaInsets
            ZStack {
                Color.black.ignoresSafeArea()

                // Video or snapshot backdrop
                Group {
                    if isPlayingThisDevice {
                        ZStack {
                            if let img = backdrop ?? appModel.cameraSession.transitionFrame,
                               !appModel.cameraSession.hasReceivedFirstFrame {
                                Image(uiImage: img)
                                    .resizable()
                                    .scaledToFit()
                            }
                            SampleBufferSurfaceView(
                                displayLayer: appModel.cameraSession.displayLayer,
                                reattachToken: appModel.cameraSession.surfaceGeneration
                            )
                            .opacity(appModel.cameraSession.hasReceivedFirstFrame ? 1 : 0.01)
                        }
                    } else if let img = backdrop ?? appModel.cameraSession.transitionFrame {
                        Image(uiImage: img)
                            .resizable()
                            .scaledToFit()
                    } else {
                        Image(systemName: "video.fill")
                            .font(.largeTitle)
                            .foregroundStyle(.white.opacity(0.35))
                    }
                }
                .frame(width: geo.size.width, height: geo.size.height)
                .scaleEffect(scale)
                .offset(offset)
                .contentShape(Rectangle())
                .onTapGesture {
                    withAnimation(.easeInOut(duration: 0.2)) { overlayVisible.toggle() }
                    if overlayVisible { scheduleAutoHide() }
                }
                .simultaneousGesture(
                    TapGesture(count: 2).onEnded { resetZoom() }
                )
                .gesture(zoomGesture(in: geo.size))

                if isPlayingThisDevice && appModel.cameraSession.isBuffering {
                    ProgressView()
                        .tint(.white)
                        .scaleEffect(1.3)
                        .padding(20)
                        .background(.ultraThinMaterial, in: Circle())
                } else if !isPlayingThisDevice {
                    Button {
                        Task { await startOrRestartStream() }
                    } label: {
                        Image(systemName: "play.fill")
                            .font(.system(size: 30, weight: .bold))
                            .foregroundStyle(.white)
                            .padding(22)
                            .background(.ultraThinMaterial, in: Circle())
                    }
                    .buttonStyle(.plain)
                }

                if appModel.cameraSession.errorDeviceId == device.deviceId,
                   let err = appModel.cameraSession.errorMessage {
                    CameraErrorOverlay(message: err) {
                        appModel.cameraSession.clearError()
                    }
                    .padding(.horizontal, max(max(safe.leading, safe.trailing), 18))
                    .padding(.bottom, max(safe.bottom, 16) + 64)
                    .frame(maxWidth: 520)
                    .frame(maxHeight: .infinity, alignment: .bottom)
                }

                // Auto-hiding top & bottom bars
                if overlayVisible {
                    topBar
                        .padding(.top, max(safe.top, 12))
                        .padding(.horizontal, max(max(safe.leading, safe.trailing), 16))
                        .frame(maxHeight: .infinity, alignment: .top)
                        .transition(.opacity)

                    bottomBar
                        .padding(.bottom, max(safe.bottom, 16))
                        .padding(.horizontal, max(max(safe.leading, safe.trailing), 16))
                        .frame(maxHeight: .infinity, alignment: .bottom)
                        .transition(.opacity)
                }

                // Draggable edge-snapping floating gate capsule
                floatingCapsule(in: geo)
            }
        }
        .ignoresSafeArea()
        .statusBarHidden(true)
        .onAppear {
            isHd = initialPreferHd
            backdrop = initialBackdrop
            let stream = device.resolveCameraStream(preferHd: isHd)
            if !appModel.cameraSession.claimHandoff(deviceId: device.deviceId, streamName: stream) {
                Task { await startOrRestartStream() }
            }
            scheduleAutoHide()
        }
        .onDisappear {
            hideTask?.cancel()
            // Hand back gracefully if still playing; AppModel stops immediately on app backgrounding.
            if isPlayingThisDevice {
                appModel.cameraSession.beginHandoff(snapshotBackdrop: backdrop)
            }
        }
    }

    private var topBar: some View {
        HStack(spacing: 10) {
            Button {
                dismiss()
            } label: {
                Image(systemName: "chevron.left")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 38, height: 38)
                    .background(.ultraThinMaterial, in: Circle())
            }
            .buttonStyle(.plain)

            HStack(spacing: 7) {
                Circle()
                    .fill(isPlayingThisDevice ? (appModel.cameraSession.isRemote ? Color.mjRemoteBlue : Color.mjSage) : Color.white.opacity(0.5))
                    .frame(width: 8, height: 8)
                Text(device.displayName)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.ultraThinMaterial, in: Capsule())

            Spacer()

            if scale > 1.05 {
                Button {
                    resetZoom()
                } label: {
                    Text(String(format: "%.1fx", scale))
                        .font(.caption.weight(.bold))
                        .monospacedDigit()
                        .foregroundStyle(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 7)
                        .background(.ultraThinMaterial, in: Capsule())
                }
                .buttonStyle(.plain)
            }
        }
    }

    private var bottomBar: some View {
        HStack(spacing: 12) {
            Button {
                if isPlayingThisDevice {
                    appModel.cameraSession.stop()
                } else {
                    Task { await startOrRestartStream() }
                }
                scheduleAutoHide()
            } label: {
                Image(systemName: isPlayingThisDevice ? "pause.fill" : "play.fill")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 42, height: 42)
                    .background(.ultraThinMaterial, in: Circle())
            }
            .buttonStyle(.plain)

            Button {
                appModel.cameraSession.setMuted(!appModel.cameraSession.isMuted)
                scheduleAutoHide()
            } label: {
                Image(systemName: appModel.cameraSession.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 42, height: 42)
                    .background(.ultraThinMaterial, in: Circle())
            }
            .buttonStyle(.plain)

            Spacer()

            if device.hasDualCameraStreams {
                Button {
                    isHd.toggle()
                    Task { await startOrRestartStream() }
                    scheduleAutoHide()
                } label: {
                    Text(isHd ? "高清" : "流畅")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 9)
                        .background(.ultraThinMaterial, in: Capsule())
                }
                .buttonStyle(.plain)
            }

            Button {
                dismiss()
            } label: {
                Image(systemName: "arrow.down.right.and.arrow.up.left")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 42, height: 42)
                    .background(.ultraThinMaterial, in: Circle())
            }
            .buttonStyle(.plain)
        }
    }

    private func floatingCapsule(in geo: GeometryProxy) -> some View {
        let safe = geo.safeAreaInsets
        let minY = safe.top + 86
        let maxY = max(minY + 40, geo.size.height - safe.bottom - 110)
        let posY = min(max(geo.size.height * capsuleYFraction + capsuleOffset.height, minY), maxY)
        let edgePad: CGFloat = 12

        return HStack(spacing: 8) {
            if dockedRight {
                capsuleToggleArrow
                if capsuleExpanded { capsuleGateButtons }
            } else {
                if capsuleExpanded { capsuleGateButtons }
                capsuleToggleArrow
            }
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 7)
        .adaptiveGlassCapsule(interactive: true)
        .animation(.easeInOut(duration: capsuleExpanded ? 0.22 : 0.18), value: capsuleExpanded)
        .frame(maxWidth: .infinity, alignment: dockedRight ? .trailing : .leading)
        .padding(.leading, dockedRight ? 0 : safe.leading + edgePad)
        .padding(.trailing, dockedRight ? safe.trailing + edgePad : 0)
        .offset(x: capsuleOffset.width)
        .position(x: geo.size.width / 2, y: posY)
        .gesture(
            DragGesture(minimumDistance: 8)
                .onChanged { value in
                    if dragStartY == nil { dragStartY = geo.size.height * capsuleYFraction }
                    capsuleOffset = value.translation
                }
                .onEnded { value in
                    let finalX = (dockedRight ? geo.size.width : 0) + value.translation.width
                    let snapRight = finalX > (geo.size.width / 2)
                    let base = dragStartY ?? (geo.size.height * capsuleYFraction)
                    let clampedY = min(max(base + value.translation.height, minY), maxY)
                    dragStartY = nil
                    withAnimation(.spring(response: 0.28, dampingFraction: 0.78)) {
                        dockedRight = snapRight
                        capsuleYFraction = clampedY / max(1, geo.size.height)
                        capsuleOffset = .zero
                    }
                }
        )
    }

    private var capsuleToggleArrow: some View {
        Button {
            HapticsManager.shared.selection()
            withAnimation(.easeInOut(duration: capsuleExpanded ? 0.18 : 0.22)) {
                capsuleExpanded.toggle()
            }
        } label: {
            Image(systemName: "chevron.right")
                .font(.caption.weight(.bold))
                .foregroundStyle(.white)
                .rotationEffect(.degrees(dockedRight ? (capsuleExpanded ? 0 : 180) : (capsuleExpanded ? 180 : 0)))
                .frame(width: 28, height: 40)
        }
        .buttonStyle(.plain)
    }

    private var capsuleGateButtons: some View {
        HStack(spacing: 8) {
            capsuleButton(ch: 1, visual: appModel.ch1Visual)
            capsuleButton(ch: 2, visual: appModel.ch2Visual)
        }
        .transition(.scale(scale: 0.85, anchor: dockedRight ? .trailing : .leading).combined(with: .opacity))
    }

    private func capsuleButton(ch: Int, visual: GateButtonVisualState) -> some View {
        let style = device.channelStyle(ch)
        let bg: Color = {
            switch visual {
            case .success: return .mjSage
            case .error: return .mjCoral
            case .cooldown: return Color(hex: 0x3C3F43)
            default: return style == .white ? .white : Color(hex: 0x282A2C)
            }
        }()
        let fg: Color = {
            switch visual {
            case .success: return .mjCharcoal
            case .error: return .white
            case .cooldown: return Color(hex: 0x9AA0A6)
            default: return style == .white ? .mjCharcoal : Color(hex: 0xE3E3E3)
            }
        }()
        return Button {
            appModel.requestTrigger(ch)
        } label: {
            GateIconView(iconId: device.channelIcon(ch), channel: ch, size: 20)
                .foregroundStyle(fg)
                .frame(width: 44, height: 44)
                .background(bg, in: Circle())
                .shadow(color: .black.opacity(0.28), radius: 5, y: 2)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(device.channelLabel(ch))
    }

    private func zoomGesture(in viewSize: CGSize) -> some Gesture {
        let magnify = MagnificationGesture()
            .onChanged { value in
                scale = CGFloat(ZoomMath.clampScale(Double(baseScale * value), minScale: 1.0, maxScale: 5.0))
            }
            .onEnded { _ in
                baseScale = scale
                if scale <= 1.02 { resetZoom() } else { clampOffset(in: viewSize) }
            }
        let pan = DragGesture()
            .onChanged { value in
                guard scale > 1.02 else { return }
                let rawW = lastOffset.width + value.translation.width
                let rawH = lastOffset.height + value.translation.height
                offset = CGSize(
                    width: CGFloat(ZoomMath.clampTranslation(offset: Double(rawW), contentSize: Double(viewSize.width * scale), viewSize: Double(viewSize.width))),
                    height: CGFloat(ZoomMath.clampTranslation(offset: Double(rawH), contentSize: Double(viewSize.height * scale), viewSize: Double(viewSize.height)))
                )
            }
            .onEnded { _ in lastOffset = offset }
        return magnify.simultaneously(with: pan)
    }

    private func clampOffset(in viewSize: CGSize) {
        offset = CGSize(
            width: CGFloat(ZoomMath.clampTranslation(offset: Double(offset.width), contentSize: Double(viewSize.width * scale), viewSize: Double(viewSize.width))),
            height: CGFloat(ZoomMath.clampTranslation(offset: Double(offset.height), contentSize: Double(viewSize.height * scale), viewSize: Double(viewSize.height)))
        )
        lastOffset = offset
    }

    private func resetZoom() {
        withAnimation(.spring(response: 0.25, dampingFraction: 0.8)) {
            scale = 1.0; baseScale = 1.0; offset = .zero; lastOffset = .zero
        }
    }

    private func scheduleAutoHide() {
        hideTask?.cancel()
        hideTask = Task {
            try? await Task.sleep(for: .milliseconds(3500))
            guard !Task.isCancelled else { return }
            if isPlayingThisDevice {
                withAnimation(.easeInOut(duration: 0.25)) { overlayVisible = false }
            }
        }
    }

    private func startOrRestartStream() async {
        await appModel.cameraSession.start(
            profile: device,
            preferHd: isHd,
            muted: appModel.cameraSession.isMuted,
            go2rtc: appModel.router.go2rtc
        )
    }
}
