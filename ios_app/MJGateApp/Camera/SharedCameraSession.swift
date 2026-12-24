import AVFoundation
import MJGateCore
import Observation
import SwiftUI
import UIKit

/// Abstract video backend so AVPlayer can be swapped for a soft decoder later without touching UI.
protocol CameraStreamBackend: AnyObject {
    var avPlayer: AVPlayer { get }
    func play(url: URL, muted: Bool)
    func setMuted(_ muted: Bool)
    func stop()
}

final class AVPlayerBackend: CameraStreamBackend {
    let avPlayer = AVPlayer()

    init() {
        avPlayer.automaticallyWaitsToMinimizeStalling = false
    }

    func play(url: URL, muted: Bool) {
        let item = AVPlayerItem(url: url)
        item.preferredForwardBufferDuration = 1.0
        avPlayer.replaceCurrentItem(with: item)
        avPlayer.isMuted = muted
        avPlayer.play()
    }

    func setMuted(_ muted: Bool) {
        avPlayer.isMuted = muted
    }

    func stop() {
        avPlayer.pause()
        avPlayer.replaceCurrentItem(with: nil)
    }
}

/// Application-scoped live camera session enabling seamless Home <-> Fullscreen handoff
/// with a 4s auto-release watchdog and instant background disconnect.
@MainActor
@Observable
final class SharedCameraSession {
    let backend: CameraStreamBackend = AVPlayerBackend()
    private let proxy = LoopbackStreamProxy()

    var isPlaying = false
    var isBuffering = false
    var isHd = false
    var isMuted = true
    var isRemote = false
    var activeDeviceId: String = ""
    var activeStreamName: String = ""
    var errorMessage: String?
    var transitionFrame: UIImage?

    private var handoffTicket: CameraHandoffTicket?
    private var watchdogTask: Task<Void, Never>?
    private var statusObservation: NSKeyValueObservation?
    private var timeControlObservation: NSKeyValueObservation?
    private var failObserver: NSObjectProtocol?

    var player: AVPlayer { backend.avPlayer }

    func start(
        profile: GateDeviceProfile,
        preferHd: Bool,
        muted: Bool,
        go2rtc: Go2RtcClient
    ) async {
        stop()
        let stream = profile.resolveCameraStream(preferHd: preferHd)
        guard !stream.isEmpty else {
            errorMessage = "未配置视频流名"
            return
        }
        activeDeviceId = profile.deviceId
        activeStreamName = stream
        isHd = preferHd
        isMuted = muted
        isBuffering = true
        errorMessage = nil

        do {
            let ep = try await go2rtc.resolveEndpoint(for: profile)
            guard let upstreamUrl = URL(string: Go2RtcUrlBuilder.buildMp4StreamUrl(baseUrl: ep.baseUrl, streamName: stream)) else {
                throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "视频流地址无效")
            }
            isRemote = ep.isRemote
            let localUrl = try await proxy.start(upstreamUrl: upstreamUrl, headers: ep.headers)
            observePlayer()
            backend.play(url: localUrl, muted: muted)
            isPlaying = true
        } catch is CancellationError {
            stop()
        } catch {
            isBuffering = false
            isPlaying = false
            errorMessage = error.localizedDescription
            proxy.stop()
        }
    }

    func setMuted(_ muted: Bool) {
        isMuted = muted
        backend.setMuted(muted)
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
                self.stop()
            }
        }
    }

    @discardableResult
    func claimHandoff(deviceId: String, streamName: String) -> Bool {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        guard CameraHandoffMatcher.canReuse(ticket: handoffTicket, deviceId: deviceId, streamName: streamName, nowMs: nowMs) else {
            return false
        }
        watchdogTask?.cancel()
        watchdogTask = nil
        handoffTicket = nil
        transitionFrame = nil
        return isPlaying
    }

    func stop() {
        watchdogTask?.cancel()
        watchdogTask = nil
        handoffTicket = nil
        statusObservation?.invalidate()
        statusObservation = nil
        timeControlObservation?.invalidate()
        timeControlObservation = nil
        if let failObserver {
            NotificationCenter.default.removeObserver(failObserver)
            self.failObserver = nil
        }
        backend.stop()
        proxy.stop()
        isPlaying = false
        isBuffering = false
        transitionFrame = nil
        activeDeviceId = ""
        activeStreamName = ""
    }

    private func observePlayer() {
        let p = backend.avPlayer
        timeControlObservation = p.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                switch player.timeControlStatus {
                case .playing:
                    self.isBuffering = false
                    self.errorMessage = nil
                case .waitingToPlayAtSpecifiedRate:
                    self.isBuffering = true
                case .paused:
                    self.isBuffering = false
                @unknown default:
                    break
                }
            }
        }
        if let item = p.currentItem {
            statusObservation = item.observe(\.status, options: [.new]) { [weak self] item, _ in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    if item.status == .failed {
                        let msg = item.error?.localizedDescription ?? "AVPlayer 无法解析 Chunked fMP4 视频流"
                        self.errorMessage = msg
                        self.isBuffering = false
                        self.isPlaying = false
                        self.proxy.stop()
                    }
                }
            }
            failObserver = NotificationCenter.default.addObserver(
                forName: .AVPlayerItemFailedToPlayToEndTime,
                object: item,
                queue: .main
            ) { [weak self] note in
                Task { @MainActor [weak self] in
                    let err = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                    self?.errorMessage = err?.localizedDescription ?? "视频流意外中断"
                    self?.isPlaying = false
                    self?.isBuffering = false
                }
            }
        }
    }
}

/// Zero-chrome AVPlayerLayer surface for preview & fullscreen views.
struct PlayerSurfaceView: UIViewRepresentable {
    let player: AVPlayer

    func makeUIView(context: Context) -> PlayerContainerView {
        let view = PlayerContainerView()
        view.playerLayer.player = player
        view.playerLayer.videoGravity = .resizeAspect
        return view
    }

    func updateUIView(_ uiView: PlayerContainerView, context: Context) {
        if uiView.playerLayer.player !== player {
            uiView.playerLayer.player = player
        }
    }
}

final class PlayerContainerView: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }
    var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
}
