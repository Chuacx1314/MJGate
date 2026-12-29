import MJGateCore
import SwiftUI

struct CameraPreviewCard: View {
    @Environment(AppModel.self) private var appModel
    let device: GateDeviceProfile
    let onOpenFullscreen: (_ preferHd: Bool, _ snapshot: UIImage?) -> Void
    let onZoomActiveChanged: (Bool) -> Void

    @State private var snapshotImage: UIImage?
    @State private var snapshotSubtitle = "点击播放实时画面"
    @State private var isRefreshingSnap = false
    @State private var snapError: String?
    @State private var isHd = false
    @State private var loadedDeviceId = ""

    // Zoom state (1x..4x)
    @State private var scale: CGFloat = 1.0
    @State private var baseScale: CGFloat = 1.0
    @State private var offset: CGSize = .zero
    @State private var lastOffset: CGSize = .zero

    private var isPlayingThisDevice: Bool {
        appModel.cameraSession.isPlaying && appModel.cameraSession.activeDeviceId == device.deviceId
    }

    var body: some View {
        let stream = device.resolveCameraStream(preferHd: isHd)
        GeometryReader { geo in
            ZStack {
                Color.black

                // Underlying video or cached/live snapshot
                Group {
                    if isPlayingThisDevice && appModel.cameraSession.surfaceOwner == .preview {
                        ZStack {
                            if let img = snapshotImage, !appModel.cameraSession.hasReceivedFirstFrame {
                                Image(uiImage: img)
                                    .resizable()
                                    .scaledToFit()
                            }
                            SampleBufferSurfaceView(
                                session: appModel.cameraSession,
                                owner: .preview,
                                reattachToken: appModel.cameraSession.surfaceGeneration
                            )
                            .opacity(appModel.cameraSession.hasReceivedFirstFrame ? 1 : 0.01)
                        }
                    } else if let img = snapshotImage {
                        Image(uiImage: img)
                            .resizable()
                            .scaledToFit()
                    } else {
                        VStack(spacing: 8) {
                            Image(systemName: "video.fill")
                                .font(.title2)
                                .foregroundStyle(.white.opacity(0.45))
                            Text(snapError ?? snapshotSubtitle)
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.7))
                                .multilineTextAlignment(.center)
                                .padding(.horizontal, 16)
                        }
                    }
                }
                .frame(width: geo.size.width, height: geo.size.height)
                .scaleEffect(scale)
                .offset(offset)
                .gesture(zoomGesture(in: geo.size))
                .simultaneousGesture(
                    TapGesture(count: 2).onEnded {
                        resetZoom()
                    }
                )

                let hasError = (appModel.cameraSession.errorDeviceId == device.deviceId && appModel.cameraSession.errorMessage != nil)
                // Center Play button ALWAYS visible & clickable during snapshot refresh!
                // Center spinner ONLY appears while live stream is buffering.
                if isPlayingThisDevice && appModel.cameraSession.isBuffering {
                    ProgressView()
                        .tint(.white)
                        .scaleEffect(1.2)
                        .padding(18)
                        .background(.ultraThinMaterial, in: Circle())
                } else if !isPlayingThisDevice {
                    Button {
                        Task { await startPlayback() }
                    } label: {
                        Image(systemName: hasError ? "arrow.clockwise" : "play.fill")
                            .font(.system(size: hasError ? 20 : 26, weight: .bold))
                            .foregroundStyle(.white)
                            .padding(hasError ? 13 : 20)
                            .background(.ultraThinMaterial, in: Circle())
                            .overlay {
                                Circle().strokeBorder(Color.white.opacity(0.28), lineWidth: 0.8)
                            }
                            .shadow(color: .black.opacity(0.35), radius: 10, y: 4)
                    }
                    .buttonStyle(.plain)
                    .padding(.bottom, hasError ? 78 : 0)
                    .accessibilityLabel(hasError ? "重试播放摄像头画面" : "播放摄像头画面")
                }

                // Live error overlay (persists even after playback stops on failure, copyable inside frame)
                if hasError, let err = appModel.cameraSession.errorMessage {
                    CameraErrorOverlay(message: err) {
                        appModel.cameraSession.clearError()
                    }
                    .padding(.horizontal, 10)
                    .padding(.bottom, 44)
                    .frame(maxHeight: .infinity, alignment: .bottom)
                }

                // Top overlay bar
                HStack(spacing: 8) {
                    HStack(spacing: 6) {
                        Circle()
                            .fill(isPlayingThisDevice ? (appModel.cameraSession.isRemote ? Color.mjRemoteBlue : Color.mjSage) : Color.white.opacity(0.5))
                            .frame(width: 7, height: 7)
                        Text(isPlayingThisDevice ? (appModel.cameraSession.isRemote ? "实时 · 远程" : "实时 · LAN") : snapshotSubtitle)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.white)
                            .lineLimit(1)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(.black.opacity(0.45), in: Capsule())

                    Spacer()

                    if scale > 1.05 {
                        Button {
                            resetZoom()
                        } label: {
                            Text(String(format: "%.1fx", scale))
                                .font(.caption2.weight(.bold))
                                .monospacedDigit()
                                .foregroundStyle(.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 5)
                                .background(.black.opacity(0.55), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }

                    // Independent refresh spinner in top-right (never hides Play button)
                    Button {
                        Task { await loadSnapshot(stream: stream, forceNetwork: true) }
                    } label: {
                        Group {
                            if isRefreshingSnap {
                                ProgressView().controlSize(.mini).tint(.white)
                            } else {
                                Image(systemName: "arrow.clockwise")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.white)
                            }
                        }
                        .frame(width: 30, height: 30)
                        .background(.black.opacity(0.45), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .disabled(isRefreshingSnap)
                    .accessibilityLabel("刷新快照")
                }
                .padding(10)
                .frame(maxHeight: .infinity, alignment: .top)

                // Bottom overlay bar
                HStack(spacing: 8) {
                    if isPlayingThisDevice {
                        Button {
                            appModel.cameraSession.stop()
                        } label: {
                            Image(systemName: "stop.fill")
                                .font(.caption.weight(.bold))
                                .foregroundStyle(.white)
                                .frame(width: 30, height: 30)
                                .background(.black.opacity(0.45), in: Circle())
                        }
                        .buttonStyle(.plain)

                        Button {
                            appModel.cameraSession.setMuted(!appModel.cameraSession.isMuted)
                        } label: {
                            Image(systemName: appModel.cameraSession.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.white)
                                .frame(width: 30, height: 30)
                                .background(.black.opacity(0.45), in: Circle())
                        }
                        .buttonStyle(.plain)
                    }

                    Spacer()

                    if device.hasDualCameraStreams {
                        Button {
                            isHd.toggle()
                            let nextStream = device.resolveCameraStream(preferHd: isHd)
                            if isPlayingThisDevice {
                                Task { await startPlayback() }
                            } else {
                                Task { await loadSnapshot(stream: nextStream, forceNetwork: true) }
                            }
                        } label: {
                            Text(isHd ? "高清" : "流畅")
                                .font(.caption2.weight(.semibold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 9)
                                .padding(.vertical, 5)
                                .background(.black.opacity(0.45), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }

                    Button {
                        if isPlayingThisDevice {
                            appModel.cameraSession.beginHandoff(snapshotBackdrop: snapshotImage)
                        }
                        onOpenFullscreen(isHd, snapshotImage)
                    } label: {
                        Image(systemName: "arrow.up.left.and.arrow.down.right")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.white)
                            .frame(width: 30, height: 30)
                            .background(.black.opacity(0.45), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("全屏查看")
                }
                .padding(10)
                .frame(maxHeight: .infinity, alignment: .bottom)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 24, style: .continuous)
                .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.7)
        }
        .shadow(color: .black.opacity(0.24), radius: 14, y: 6)
        .task(id: "\(device.id)|\(device.camLanUrl)|\(device.camRemoteUrl)|\(device.camStreamSd)|\(device.camStreamHd)|\(device.camReuseGateAuth)|\(device.camHeaderName)") {
            let key = "\(device.id)|\(device.camLanUrl)|\(device.camRemoteUrl)|\(device.camStreamSd)|\(device.camStreamHd)|\(device.camReuseGateAuth)|\(device.camHeaderName)"
            if loadedDeviceId != key {
                loadedDeviceId = key
                isHd = appModel.store.cameraDefaultHd
                let s = device.resolveCameraStream(preferHd: isHd)
                await loadSnapshot(stream: s, forceNetwork: true)
            }
        }
        .onChange(of: appModel.showCameraFullscreen) { _, showing in
            if !showing {
                // Keep HD/SD pill synced if user switched quality inside fullscreen.
                if appModel.cameraSession.isPlaying && appModel.cameraSession.activeDeviceId == device.deviceId {
                    isHd = appModel.cameraSession.isHd
                    if appModel.cameraSession.surfaceOwner != .preview {
                        appModel.cameraSession.returnToPreview(deviceId: device.deviceId)
                    }
                }
            }
        }
    }

    private func zoomGesture(in viewSize: CGSize) -> some Gesture {
        let magnify = MagnificationGesture()
            .onChanged { value in
                let next = CGFloat(ZoomMath.clampScale(Double(baseScale * value), minScale: 1.0, maxScale: 4.0))
                scale = next
                onZoomActiveChanged(scale > 1.02)
            }
            .onEnded { _ in
                baseScale = scale
                if scale <= 1.02 {
                    resetZoom()
                } else {
                    clampOffset(in: viewSize)
                }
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
            .onEnded { _ in
                lastOffset = offset
            }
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
            scale = 1.0
            baseScale = 1.0
            offset = .zero
            lastOffset = .zero
        }
        onZoomActiveChanged(false)
    }

    private func loadSnapshot(stream: String, forceNetwork: Bool) async {
        guard !stream.isEmpty else { return }
        // Show hashed disk cache immediately to prevent black screen on cold start.
        if let cached = SnapshotCache.shared.load(deviceId: device.deviceId, streamName: stream) {
            snapshotImage = cached.image
            let df = DateFormatter()
            df.dateFormat = "HH:mm"
            snapshotSubtitle = "更新中 · 上次 \(df.string(from: cached.savedAt))"
        } else {
            snapshotSubtitle = "正在获取快照..."
        }
        guard forceNetwork else { return }
        isRefreshingSnap = true
        snapError = nil
        defer { isRefreshingSnap = false }
        do {
            let res = try await appModel.router.go2rtc.fetchSnapshot(profile: device, streamName: stream)
            snapshotImage = res.image
            snapshotSubtitle = res.isRemote ? "快照 · 远程" : "快照 · LAN"
        } catch is CancellationError {
        } catch {
            snapError = error.localizedDescription
            if snapshotImage == nil {
                snapshotSubtitle = "快照暂不可用"
            }
        }
    }

    private func startPlayback() async {
        await appModel.cameraSession.start(
            profile: device,
            preferHd: isHd,
            muted: appModel.cameraSession.isMuted,
            go2rtc: appModel.router.go2rtc,
            owner: .preview
        )
    }
}
