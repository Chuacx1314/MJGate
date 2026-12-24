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

    private let canvasCoordSpace = "fsCanvas"

    private var isPlayingThisDevice: Bool {
        appModel.cameraSession.isPlaying && appModel.cameraSession.activeDeviceId == device.deviceId
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            // Outer GeometryReader stays INSIDE safe area so `realSafe` reflects true Dynamic Island / notch / Home bar insets.
            GeometryReader { safeGeo in
                let realSafe = safeGeo.safeAreaInsets
                GeometryReader { geo in
                    ZStack {
                        // Video or snapshot backdrop
                        Group {
                            if isPlayingThisDevice && appModel.cameraSession.surfaceOwner == .fullscreen {
                                ZStack {
                                    if let img = backdrop ?? appModel.cameraSession.transitionFrame,
                                       !appModel.cameraSession.hasReceivedFirstFrame {
                                        Image(uiImage: img)
                                            .resizable()
                                            .scaledToFit()
                                    }
                                    SampleBufferSurfaceView(
                                        displayLayer: appModel.cameraSession.displayLayer,
                                        reattachToken: appModel.cameraSession.surfaceGeneration,
                                        isActiveOwner: appModel.cameraSession.surfaceOwner == .fullscreen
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
                            .padding(.horizontal, max(max(realSafe.leading, realSafe.trailing), 18))
                            .padding(.bottom, max(realSafe.bottom, 16) + 64)
                            .frame(maxWidth: 520)
                            .frame(maxHeight: .infinity, alignment: .bottom)
                        }

                        // Auto-hiding top & bottom bars
                        if overlayVisible {
                            topBar
                                .padding(.top, max(realSafe.top, 12))
                                .padding(.horizontal, max(max(realSafe.leading, realSafe.trailing), 16))
                                .frame(maxHeight: .infinity, alignment: .top)
                                .transition(.opacity)

                            bottomBar
                                .padding(.bottom, max(realSafe.bottom, 16))
                                .padding(.horizontal, max(max(realSafe.leading, realSafe.trailing), 16))
                                .frame(maxHeight: .infinity, alignment: .bottom)
                                .transition(.opacity)
                        }

                        // Calm top-center trigger feedback toast (visible only during active gate triggers)
                        if appModel.bannerTone != .idle && !appModel.bannerText.isEmpty {
                            Text(appModel.bannerText)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(triggerToastColor)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 7)
                                .background(.black.opacity(0.68), in: Capsule())
                                .overlay {
                                    Capsule().strokeBorder(Color.white.opacity(0.16), lineWidth: 0.6)
                                }
                                .padding(.top, max(realSafe.top, 12) + 48)
                                .frame(maxHeight: .infinity, alignment: .top)
                                .allowsHitTesting(false)
                                .transition(.opacity)
                        }

                        // Smart magnetic floating gate dock (1:1 drag, flush edge-peek tab, idle dim)
                        FloatingGateDock(
                            device: device,
                            canvasSize: geo.size,
                            safeInsets: realSafe,
                            coordinateSpaceName: canvasCoordSpace,
                            isIdleDimmed: !overlayVisible,
                            onInteract: {
                                if overlayVisible { scheduleAutoHide() }
                            }
                        )
                        .environment(appModel)
                    }
                    .coordinateSpace(name: canvasCoordSpace)
                }
                .ignoresSafeArea()
            }
        }
        .statusBarHidden(true)
        .onAppear {
            isHd = initialPreferHd
            backdrop = initialBackdrop
            let stream = device.resolveCameraStream(preferHd: isHd)
            if !appModel.cameraSession.claimHandoff(deviceId: device.deviceId, streamName: stream, targetOwner: .fullscreen) {
                Task { await startOrRestartStream() }
            }
            scheduleAutoHide()
        }
        .onDisappear {
            hideTask?.cancel()
            // Keep video live in Fullscreen during the dismiss slide-down; transfer ownership
            // back to Home preview atomically once dismissed (no reload, no 4s watchdog kill).
            let canReturnToPreview = appModel.store.cameraPreviewEnabled &&
                appModel.store.activeDevice?.deviceId == device.deviceId &&
                isPlayingThisDevice
            if canReturnToPreview {
                appModel.cameraSession.returnToPreview(deviceId: device.deviceId)
            } else if isPlayingThisDevice {
                appModel.cameraSession.stop(clearError: false)
            }
        }
    }

    private var triggerToastColor: Color {
        switch appModel.bannerTone {
        case .success: return .mjSage
        case .error: return .mjCoral
        default: return .white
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
            go2rtc: appModel.router.go2rtc,
            owner: .fullscreen
        )
    }
}
