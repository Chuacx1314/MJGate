import AVFoundation
import MJGateCore
import Observation
import SwiftUI
import UIKit

enum CameraSurfaceOwner: Equatable {
    case preview
    case fullscreen
}

/// Application-scoped native low-latency live camera session enabling seamless Home <-> Fullscreen
/// handoff by reparenting the single `AVSampleBufferDisplayLayer` under strict single-owner control,
/// with a 4s auto-release watchdog and instant background disconnect.
@MainActor
@Observable
final class SharedCameraSession {
    private var engine: NativeMp4PlayerEngine!

    var isPlaying = false
    var isBuffering = false
    var hasReceivedFirstFrame = false
    var isHd = false
    var isMuted = true
    var isRemote = false
    var activeDeviceId: String = ""
    var activeStreamName: String = ""
    var errorMessage: String?
    var errorDeviceId: String = ""
    var transitionFrame: UIImage?
    var surfaceOwner: CameraSurfaceOwner = .preview
    var surfaceGeneration: Int = 0

    private var handoffTicket: CameraHandoffTicket?
    private var watchdogTask: Task<Void, Never>?

    var displayLayer: AVSampleBufferDisplayLayer {
        engine.displayLayer
    }

    init() {
        self.engine = NativeMp4PlayerEngine(
            callbacks: .init(
                onBuffering: { [weak self] buffering in
                    Task { @MainActor [weak self] in
                        guard let self else { return }
                        self.isBuffering = buffering
                    }
                },
                onFirstFrame: { [weak self] in
                    Task { @MainActor [weak self] in
                        guard let self else { return }
                        self.hasReceivedFirstFrame = true
                        self.isBuffering = false
                        self.errorMessage = nil
                        self.errorDeviceId = ""
                    }
                },
                onError: { [weak self] message in
                    Task { @MainActor [weak self] in
                        guard let self else { return }
                        let failedDevId = self.activeDeviceId.isEmpty ? self.errorDeviceId : self.activeDeviceId
                        self.engine.stop()
                        self.isPlaying = false
                        self.isBuffering = false
                        self.hasReceivedFirstFrame = false
                        self.errorDeviceId = failedDevId
                        self.errorMessage = message
                        self.transitionFrame = nil
                        self.activeDeviceId = ""
                        self.activeStreamName = ""
                    }
                }
            )
        )
    }

    func start(
        profile: GateDeviceProfile,
        preferHd: Bool,
        muted: Bool,
        go2rtc: Go2RtcClient,
        owner: CameraSurfaceOwner = .preview
    ) async {
        stop(clearError: true)
        let stream = profile.resolveCameraStream(preferHd: preferHd)
        guard !stream.isEmpty else {
            errorDeviceId = profile.deviceId
            errorMessage = "ERR_CAM_BAD_STREAM: 未配置视频流名"
            return
        }
        activeDeviceId = profile.deviceId
        errorDeviceId = profile.deviceId
        activeStreamName = stream
        isHd = preferHd
        isMuted = muted
        isBuffering = true
        hasReceivedFirstFrame = false
        errorMessage = nil
        surfaceOwner = owner
        surfaceGeneration &+= 1

        do {
            let ep = try await go2rtc.resolveEndpoint(for: profile)
            guard let upstreamUrl = URL(string: Go2RtcUrlBuilder.buildMp4StreamUrl(baseUrl: ep.baseUrl, streamName: stream)) else {
                throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "视频流地址无效")
            }
            guard !Task.isCancelled else {
                stop(clearError: true)
                return
            }
            isRemote = ep.isRemote
            isPlaying = true
            engine.start(url: upstreamUrl, headers: ep.headers, muted: muted)
        } catch is CancellationError {
            stop(clearError: true)
        } catch let apiErr as GateApiError {
            isBuffering = false
            isPlaying = false
            hasReceivedFirstFrame = false
            errorDeviceId = profile.deviceId
            errorMessage = CameraErrorFormatter.format(code: apiErr.code, detail: apiErr.detail)
            activeDeviceId = ""
            activeStreamName = ""
        } catch {
            isBuffering = false
            isPlaying = false
            hasReceivedFirstFrame = false
            errorDeviceId = profile.deviceId
            errorMessage = CameraErrorFormatter.format(code: "ERR_CAM_START", detail: error.localizedDescription)
            activeDeviceId = ""
            activeStreamName = ""
        }
    }

    func setMuted(_ muted: Bool) {
        isMuted = muted
        engine.setMuted(muted)
    }

    func clearError() {
        errorMessage = nil
        errorDeviceId = ""
    }

    func requestSurfaceReattach() {
        surfaceGeneration &+= 1
    }

    func beginHandoff(snapshotBackdrop: UIImage?) {
        guard isPlaying, !activeDeviceId.isEmpty else { return }
        transitionFrame = snapshotBackdrop
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        handoffTicket = CameraHandoffTicket(deviceId: activeDeviceId, streamName: activeStreamName, createdAtMs: nowMs)
        watchdogTask?.cancel()
        watchdogTask = Task {
            try? await Task.sleep(for: .milliseconds(Int(CameraHandoffMatcher.watchdogMs)))
            guard !Task.isCancelled else { return }
            if self.handoffTicket != nil {
                self.stop(clearError: false)
            }
        }
    }

    @discardableResult
    func claimHandoff(deviceId: String, streamName: String?, targetOwner: CameraSurfaceOwner) -> Bool {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let ticket = handoffTicket
        let canReuse: Bool
        if let ticket {
            if let streamName {
                canReuse = CameraHandoffMatcher.canReuse(ticket: ticket, deviceId: deviceId, streamName: streamName, nowMs: nowMs)
            } else {
                let age = nowMs - ticket.createdAtMs
                canReuse = age >= 0 && age <= CameraHandoffMatcher.watchdogMs &&
                    ticket.deviceId.caseInsensitiveCompare(deviceId) == .orderedSame
            }
        } else {
            // Also allow direct reuse if already actively playing the same device/stream without needing a restart.
            canReuse = isPlaying &&
                activeDeviceId.caseInsensitiveCompare(deviceId) == .orderedSame &&
                (streamName == nil || activeStreamName == streamName)
        }
        guard canReuse, isPlaying else { return false }
        watchdogTask?.cancel()
        watchdogTask = nil
        handoffTicket = nil
        transitionFrame = nil
        surfaceOwner = targetOwner
        surfaceGeneration &+= 1
        return true
    }

    /// Atomically returns the active live layer back to Home preview without stopping or reloading.
    func returnToPreview(deviceId: String) {
        guard isPlaying, activeDeviceId.caseInsensitiveCompare(deviceId) == .orderedSame else {
            stop(clearError: false)
            return
        }
        watchdogTask?.cancel()
        watchdogTask = nil
        handoffTicket = nil
        transitionFrame = nil
        surfaceOwner = .preview
        surfaceGeneration &+= 1
    }

    func stop(clearError: Bool = true) {
        watchdogTask?.cancel()
        watchdogTask = nil
        handoffTicket = nil
        engine.stop()
        isPlaying = false
        isBuffering = false
        hasReceivedFirstFrame = false
        transitionFrame = nil
        activeDeviceId = ""
        activeStreamName = ""
        surfaceOwner = .preview
        if clearError {
            errorMessage = nil
            errorDeviceId = ""
        }
    }
}

// MARK: - Zero-Chrome AVSampleBufferDisplayLayer Surface (reparentable across Home <-> Fullscreen)

struct SampleBufferSurfaceView: UIViewRepresentable {
    let displayLayer: AVSampleBufferDisplayLayer
    let reattachToken: Int
    let isActiveOwner: Bool

    func makeUIView(context: Context) -> SampleBufferContainerView {
        let view = SampleBufferContainerView()
        if isActiveOwner {
            view.attach(displayLayer)
        }
        return view
    }

    func updateUIView(_ uiView: SampleBufferContainerView, context: Context) {
        if isActiveOwner {
            uiView.attach(displayLayer)
        }
    }
}

final class SampleBufferContainerView: UIView {
    private weak var attachedLayer: AVSampleBufferDisplayLayer?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        clipsToBounds = true
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        backgroundColor = .black
        clipsToBounds = true
    }

    func attach(_ target: AVSampleBufferDisplayLayer) {
        attachedLayer = target
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if target.superlayer !== layer {
            target.removeFromSuperlayer()
            layer.addSublayer(target)
        }
        target.frame = bounds
        if let scale = window?.screen.scale {
            target.contentsScale = scale
        }
        CATransaction.commit()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        guard let target = attachedLayer, target.superlayer === layer else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        target.frame = bounds
        if let scale = window?.screen.scale {
            target.contentsScale = scale
        }
        CATransaction.commit()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let target = attachedLayer, target.superlayer === layer else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        target.frame = bounds
        CATransaction.commit()
    }
}

// MARK: - Reusable Copyable In-Frame Camera Error Overlay

struct CameraErrorOverlay: View {
    let message: String
    let onDismiss: () -> Void
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.white)
                    .padding(.top, 1)
                Text(message)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.white)
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Button(action: onDismiss) {
                    Image(systemName: "xmark")
                        .font(.caption2.weight(.bold))
                        .foregroundStyle(.white.opacity(0.85))
                        .padding(4)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("关闭错误提示")
            }

            HStack(spacing: 8) {
                Button {
                    UIPasteboard.general.string = message
                    copied = true
                    HapticsManager.shared.successDoublePulse()
                    Task {
                        try? await Task.sleep(for: .milliseconds(1600))
                        copied = false
                    }
                } label: {
                    Label(copied ? "已复制" : "复制错误", systemImage: copied ? "checkmark" : "doc.on.doc")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(Color.mjCharcoal)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Color.white, in: Capsule())
                }
                .buttonStyle(.plain)
                Spacer()
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(Color.mjCoral.opacity(0.92), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .strokeBorder(Color.white.opacity(0.22), lineWidth: 0.7)
        }
        .shadow(color: .black.opacity(0.35), radius: 10, y: 4)
    }
}
