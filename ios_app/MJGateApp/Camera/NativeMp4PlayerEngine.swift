import AVFoundation
import CoreMedia
import Foundation
import MJGateCore
import UIKit

/// Zero-dependency native low-latency fMP4 live player powered directly by:
/// - `URLSession` streaming `GET /api/stream.mp4` with native auth headers (no loopback proxy)
/// - `FragmentedMp4Demuxer` (supports `hev1`/`hvc1` HEVC, `avc1`/`avc3` H.264, `mp4a` AAC-LC)
/// - `AVSampleBufferDisplayLayer` (100% Apple VideoToolbox hardware decode)
/// - `AVSampleBufferAudioRenderer` + `AVSampleBufferRenderSynchronizer`
///
/// Latency policy (live chase):
/// - Waits for first sync keyframe (IDR) before feeding decoder
/// - Targets ~200ms live buffer when muted / ~300ms when unmuted
/// - Automatically flushes and snaps forward when drift exceeds 800ms
final class NativeMp4PlayerEngine: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Callbacks {
        let onBuffering: @Sendable (Bool) -> Void
        let onFirstFrame: @Sendable () -> Void
        let onError: @Sendable (String) -> Void
    }

    let displayLayer: AVSampleBufferDisplayLayer
    private let audioRenderer = AVSampleBufferAudioRenderer()
    private let synchronizer = AVSampleBufferRenderSynchronizer()

    private let demuxQueue = DispatchQueue(label: "com.mjgate.cam.demux")
    private let stateLock = NSLock()
    private let callbacks: Callbacks

    private var generation: UInt64 = 0
    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var demuxer = FragmentedMp4Demuxer()

    // Active stream format state (accessed exclusively on demuxQueue)
    private var videoTrack: Mp4VideoTrackInfo?
    private var audioTrack: Mp4AudioTrackInfo?
    private var activeVps: [Data] = []
    private var activeSps: [Data] = []
    private var activePps: [Data] = []
    private var videoFormatDesc: CMVideoFormatDescription?
    private var audioFormatDesc: CMAudioFormatDescription?
    private var hasSyncedKeyframe = false
    private var hasAnchoredClock = false
    private var hasReportedFirstFrame = false
    private var consecutiveDecodeFailures = 0
    private var httpStatusCode = 0
    private var bytesReceived: Int64 = 0
    private var audioAttached = false
    private var isMutedState = true
    private var audioSessionActive = false
    private var decodeFailObserver: NSObjectProtocol?
    private var timeoutWorkItem: DispatchWorkItem?
    private var postHeaderWorkItem: DispatchWorkItem?

    private static let totalConnectTimeoutSec: TimeInterval = 16.0
    private static let postHeaderFirstFrameTimeoutSec: TimeInterval = 8.0
    private static let mutedLeadSec: Double = 0.20
    private static let unmutedLeadSec: Double = 0.30
    private static let chaseDriftLimitSec: Double = 0.80
    private static let behindDriftLimitSec: Double = -0.35

    @MainActor
    init(callbacks: Callbacks) {
        self.callbacks = callbacks
        self.displayLayer = AVSampleBufferDisplayLayer()
        super.init()
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = UIColor.black.cgColor
        synchronizer.addRenderer(displayLayer)
        synchronizer.delaysRateChangeUntilHasSufficientMediaData = false

        decodeFailObserver = NotificationCenter.default.addObserver(
            forName: .AVSampleBufferDisplayLayerFailedToDecode,
            object: displayLayer,
            queue: nil
        ) { [weak self] note in
            let err = note.userInfo?[AVSampleBufferDisplayLayerFailedToDecodeNotificationErrorKey] as? Error
            self?.handleDecodeNotification(err)
        }
    }

    deinit {
        if let obs = decodeFailObserver {
            NotificationCenter.default.removeObserver(obs)
        }
        stop()
    }

    func start(url: URL, headers: [String: String], muted: Bool) {
        stop()

        let gen = nextGeneration()
        stateLock.lock()
        isMutedState = muted
        stateLock.unlock()

        demuxQueue.async { [weak self] in
            guard let self, self.isCurrent(gen) else { return }
            self.resetStreamStateLocked()
        }

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = Self.totalConnectTimeoutSec
        cfg.timeoutIntervalForResource = 0 // unbounded live stream
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false

        let s = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        headers.forEach { req.setValue($1, forHTTPHeaderField: $0) }
        let t = s.dataTask(with: req)

        stateLock.lock()
        guard generation == gen else {
            stateLock.unlock()
            s.invalidateAndCancel()
            return
        }
        session = s
        task = t
        stateLock.unlock()

        scheduleTotalConnectTimeout(gen: gen)
        callbacks.onBuffering(true)
        t.resume()
    }

    func setMuted(_ muted: Bool) {
        stateLock.lock()
        isMutedState = muted
        stateLock.unlock()

        demuxQueue.async { [weak self] in
            guard let self else { return }
            if muted {
                self.detachAudioRendererIfNeeded()
                self.deactivateAudioSessionIfNeeded()
            } else if self.audioFormatDesc != nil && self.hasAnchoredClock {
                self.attachAudioRendererIfNeeded()
            }
        }
    }

    func stop() {
        let stoppedGen = nextGeneration()
        cancelTimeouts()

        stateLock.lock()
        let t = task
        let s = session
        task = nil
        session = nil
        stateLock.unlock()

        t?.cancel()
        s?.invalidateAndCancel()

        demuxQueue.async { [weak self] in
            guard let self else { return }
            self.resetStreamStateLocked()
        }
        synchronizer.setRate(0, time: .zero)
        audioRenderer.flush()
        DispatchQueue.main.async { [weak self] in
            guard let self, self.isCurrent(stoppedGen) else { return }
            self.displayLayer.flushAndRemoveImage()
        }
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let gen = currentGenIfMatches(dataTask)
        guard let gen else {
            completionHandler(.cancel)
            return
        }
        cancelTotalConnectTimeout()

        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            fail(gen: gen, code: "ERR_CAM_BAD_RESP", detail: "服务器返回非 HTTP 响应")
            return
        }
        let status = http.statusCode
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""

        if (301...308).contains(status) || ctype.localizedCaseInsensitiveContains("text/html") {
            completionHandler(.cancel)
            fail(gen: gen, code: "ERR_CAM_ACCESS", detail: "被 Cloudflare Access 登录页拦截（HTTP \(status)），请检查 Service Auth 策略")
            return
        }
        guard (200...299).contains(status) else {
            completionHandler(.cancel)
            fail(gen: gen, code: mapHttpCode(status), detail: mapHttpDetail(status))
            return
        }

        demuxQueue.async { [weak self] in
            guard let self, self.isCurrent(gen) else { return }
            self.httpStatusCode = status
        }
        schedulePostHeaderFirstFrameTimeout(gen: gen)
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !data.isEmpty, let gen = currentGenIfMatches(dataTask) else { return }
        demuxQueue.async { [weak self] in
            guard let self, self.isCurrent(gen) else { return }
            self.bytesReceived += Int64(data.count)
            self.processIncomingData(data, gen: gen)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let gen = currentGenIfMatches(task) else { return }
        cancelTimeouts()
        if let nsErr = error as NSError? {
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
                return
            }
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorTimedOut {
                demuxQueue.async { [weak self] in
                    guard let self, self.isCurrent(gen) else { return }
                    let detail = "连接或唤醒超时（HTTP \(self.httpStatusCode)，已收 \(self.bytesReceived)B）"
                    self.fail(gen: gen, code: "ERR_CAM_TIMEOUT", detail: detail)
                }
                return
            }
            fail(gen: gen, code: "ERR_CAM_NETWORK", detail: nsErr.localizedDescription)
            return
        }
        demuxQueue.async { [weak self] in
            guard let self, self.isCurrent(gen) else { return }
            if !self.hasReportedFirstFrame {
                self.fail(gen: gen, code: "ERR_CAM_EOF", detail: "视频流提前结束，未收到首帧（HTTP \(self.httpStatusCode)，已收 \(self.bytesReceived)B）")
            } else {
                self.fail(gen: gen, code: "ERR_CAM_EOF", detail: "视频流已断开")
            }
        }
    }

    // MARK: - Demux & Decode Pipeline (runs strictly on demuxQueue)

    private func processIncomingData(_ data: Data, gen: UInt64) {
        do {
            let events = try demuxer.append(data)
            for ev in events {
                guard isCurrent(gen) else { return }
                switch ev {
                case .initSegment(let info):
                    try configureTracks(info)
                case .videoSample(let sample):
                    handleVideoSample(sample, gen: gen)
                case .audioSample(let sample):
                    handleAudioSample(sample)
                }
            }
        } catch {
            fail(gen: gen, code: "ERR_CAM_DEMUX", detail: error.localizedDescription)
        }
    }

    private func configureTracks(_ info: Mp4InitInfo) throws {
        guard let v = info.video else {
            throw Mp4DemuxError.noSupportedVideoTrack
        }
        videoTrack = v
        activeVps = v.vps
        activeSps = v.sps
        activePps = v.pps
        videoFormatDesc = try buildVideoFormatDescription(track: v, vps: v.vps, sps: v.sps, pps: v.pps)

        if let a = info.audio, a.codec == .aac {
            audioTrack = a
            audioFormatDesc = buildAudioFormatDescription(track: a)
        } else {
            audioTrack = nil
            audioFormatDesc = nil
            detachAudioRendererIfNeeded()
        }
    }

    private func handleVideoSample(_ sample: Mp4MediaSample, gen: UInt64) {
        guard let v = videoTrack, var vDesc = videoFormatDesc else { return }

        let nalResult = NalUnitParser.inspectAndFilter(
            sampleData: sample.data,
            codec: v.codec,
            lengthSize: v.nalLengthSize,
            activeVps: activeVps,
            activeSps: activeSps,
            activePps: activePps
        )
        let isKeyframe = sample.isSync || nalResult.containsKeyframe

        // Dynamically rebuild CMVideoFormatDescription if inline parameter sets changed mid-stream.
        let needsRebuild: Bool = {
            if let ns = nalResult.updatedSps, let np = nalResult.updatedPps {
                if v.codec == .h264 { return true }
                return (nalResult.updatedVps ?? activeVps).isEmpty == false && ns.isEmpty == false && np.isEmpty == false
            }
            return false
        }()
        if needsRebuild {
            let nextVps = nalResult.updatedVps ?? activeVps
            let nextSps = nalResult.updatedSps ?? activeSps
            let nextPps = nalResult.updatedPps ?? activePps
            if let rebuilt = try? buildVideoFormatDescription(track: v, vps: nextVps, sps: nextSps, pps: nextPps) {
                activeVps = nextVps
                activeSps = nextSps
                activePps = nextPps
                videoFormatDesc = rebuilt
                vDesc = rebuilt
            }
        }

        // Handle VideoToolbox / display layer recovery (e.g. after background interruption).
        if displayLayer.status == .failed || displayLayer.requiresFlushToResumeDecoding {
            displayLayer.flush()
            hasSyncedKeyframe = false
            hasAnchoredClock = false
        }

        // Wait for clean IDR keyframe before feeding decoder to prevent macroblock artifacts.
        if !hasSyncedKeyframe {
            guard isKeyframe else { return }
            hasSyncedKeyframe = true
        }

        let muted = isMuted()
        let leadSec = muted ? Self.mutedLeadSec : Self.unmutedLeadSec
        let ptsSec = sample.ptsSeconds

        if !hasAnchoredClock {
            let startSec = max(0, ptsSec - leadSec)
            synchronizer.setRate(1.0, time: CMTime(seconds: startSec, preferredTimescale: 90_000))
            hasAnchoredClock = true
            if !muted && audioFormatDesc != nil {
                attachAudioRendererIfNeeded()
            }
        } else {
            let clockSec = synchronizer.currentTime().seconds
            if clockSec.isFinite {
                let drift = ptsSec - clockSec
                if drift > Self.chaseDriftLimitSec {
                    if isKeyframe {
                        displayLayer.flush()
                        if audioAttached { audioRenderer.flush() }
                        synchronizer.setRate(1.0, time: CMTime(seconds: max(0, ptsSec - leadSec), preferredTimescale: 90_000))
                    } else {
                        // Drop stale P-frames and snap on next IDR keyframe.
                        hasSyncedKeyframe = false
                        return
                    }
                } else if drift < Self.behindDriftLimitSec {
                    synchronizer.setRate(1.0, time: CMTime(seconds: max(0, ptsSec - leadSec), preferredTimescale: 90_000))
                }
            }
        }

        let payload = nalResult.filteredData
        guard let sampleBuffer = createVideoSampleBuffer(
            data: payload,
            formatDescription: vDesc,
            pts: sample.pts,
            dts: sample.dts,
            duration: sample.duration,
            timescale: Int32(sample.timescale),
            isSync: isKeyframe
        ) else {
            fail(gen: gen, code: "ERR_CAM_SAMPLE", detail: "构造视频 CMSampleBuffer 失败")
            return
        }

        displayLayer.enqueue(sampleBuffer)
        consecutiveDecodeFailures = 0

        if !hasReportedFirstFrame {
            hasReportedFirstFrame = true
            cancelTimeouts()
            callbacks.onFirstFrame()
            callbacks.onBuffering(false)
        }
    }

    private func handleAudioSample(_ sample: Mp4MediaSample) {
        guard !isMuted(), hasAnchoredClock, let aDesc = audioFormatDesc else { return }
        if !audioAttached {
            attachAudioRendererIfNeeded()
        }
        guard audioAttached else { return }

        if audioRenderer.status == .failed {
            audioRenderer.flush()
        }

        let clockSec = synchronizer.currentTime().seconds
        if clockSec.isFinite && sample.ptsSeconds < (clockSec - 0.12) {
            return
        }
        // Ignore broken camera audio clock far away from video timeline instead of disrupting video.
        if clockSec.isFinite && abs(sample.ptsSeconds - clockSec) > 1.5 {
            return
        }
        guard audioRenderer.isReadyForMoreMediaData else { return }
        guard let sbuf = createAudioSampleBuffer(
            data: sample.data,
            formatDescription: aDesc,
            pts: sample.pts,
            duration: sample.duration,
            timescale: Int32(sample.timescale)
        ) else {
            return
        }
        audioRenderer.enqueue(sbuf)
    }

    // MARK: - CoreMedia Builders

    private func buildVideoFormatDescription(
        track: Mp4VideoTrackInfo,
        vps: [Data],
        sps: [Data],
        pps: [Data]
    ) throws -> CMVideoFormatDescription {
        var desc: CMFormatDescription?
        let sets: [Data] = (track.codec == .hevc) ? (vps + sps + pps) : (sps + pps)
        var allocated: [UnsafeMutablePointer<UInt8>] = []
        defer { allocated.forEach { $0.deallocate() } }

        var pointers: [UnsafePointer<UInt8>] = []
        var sizes: [Int] = []
        for s in sets {
            let ptr = UnsafeMutablePointer<UInt8>.allocate(capacity: max(s.count, 1))
            s.copyBytes(to: ptr, count: s.count)
            allocated.append(ptr)
            pointers.append(UnsafePointer(ptr))
            sizes.append(s.count)
        }

        let nalLen = Int32((track.nalLengthSize == 1 || track.nalLengthSize == 2 || track.nalLengthSize == 4) ? track.nalLengthSize : 4)
        let status: OSStatus
        if track.codec == .hevc {
            status = CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                allocator: kCFAllocatorDefault,
                parameterSetCount: pointers.count,
                parameterSetPointers: pointers,
                parameterSetSizes: sizes,
                nalUnitHeaderLength: nalLen,
                extensions: nil,
                formatDescriptionOut: &desc
            )
        } else {
            status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                allocator: kCFAllocatorDefault,
                parameterSetCount: pointers.count,
                parameterSetPointers: pointers,
                parameterSetSizes: sizes,
                nalUnitHeaderLength: nalLen,
                extensions: nil,
                formatDescriptionOut: &desc
            )
        }
        guard status == noErr, let valid = desc else {
            throw NSError(domain: NSOSStatusErrorDomain, code: Int(status), userInfo: [
                NSLocalizedDescriptionKey: "创建视频解码器描述失败（\(track.codec.rawValue), OSStatus \(status)）"
            ])
        }
        return valid
    }

    private func buildAudioFormatDescription(track: Mp4AudioTrackInfo) -> CMAudioFormatDescription? {
        var asbd = AudioStreamBasicDescription(
            mSampleRate: Double(track.sampleRate > 0 ? track.sampleRate : 48_000),
            mFormatID: kAudioFormatMPEG4AAC,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: 1024,
            mBytesPerFrame: 0,
            mChannelsPerFrame: UInt32(max(track.channels, 1)),
            mBitsPerChannel: 0,
            mReserved: 0
        )
        // Prefer full ES_Descriptor (tag 0x03...), fall back to raw AudioSpecificConfig if needed.
        for cookie in [track.esDescriptorBytes, track.audioSpecificConfig] where !cookie.isEmpty {
            var desc: CMAudioFormatDescription?
            let st = cookie.withUnsafeBytes { ptr in
                CMAudioFormatDescriptionCreate(
                    allocator: kCFAllocatorDefault,
                    asbd: &asbd,
                    layoutSize: 0,
                    layout: nil,
                    magicCookieSize: cookie.count,
                    magicCookie: ptr.baseAddress,
                    extensions: nil,
                    formatDescriptionOut: &desc
                )
            }
            if st == noErr, let valid = desc {
                return valid
            }
        }
        return nil
    }

    private func createVideoSampleBuffer(
        data: Data,
        formatDescription: CMVideoFormatDescription,
        pts: Int64,
        dts: Int64,
        duration: UInt32,
        timescale: Int32,
        isSync: Bool
    ) -> CMSampleBuffer? {
        var blockBuffer: CMBlockBuffer?
        let createBlock = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: data.count,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: data.count,
            flags: 0,
            bufferOut: &blockBuffer
        )
        guard createBlock == kCMBlockBufferNoErr, let block = blockBuffer else { return nil }
        let copyStatus = data.withUnsafeBytes { raw -> OSStatus in
            guard let base = raw.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(with: base, blockBuffer: block, offsetIntoDestination: 0, dataLength: data.count)
        }
        guard copyStatus == kCMBlockBufferNoErr else { return nil }

        var timing = CMSampleTimingInfo(
            duration: CMTime(value: CMTimeValue(duration), timescale: timescale),
            presentationTimeStamp: CMTime(value: CMTimeValue(pts), timescale: timescale),
            decodeTimeStamp: (dts == pts) ? .invalid : CMTime(value: CMTimeValue(dts), timescale: timescale)
        )
        var size = data.count
        var sampleBuffer: CMSampleBuffer?
        let st = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: block,
            formatDescription: formatDescription,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &size,
            sampleBufferOut: &sampleBuffer
        )
        guard st == noErr, let sbuf = sampleBuffer else { return nil }
        if let arr = CMSampleBufferGetSampleAttachmentsArray(sbuf, createIfNecessary: true),
           CFArrayGetCount(arr) > 0,
           let raw = CFArrayGetValueAtIndex(arr, 0) {
            let dict = unsafeBitCast(raw, to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                Unmanaged.passUnretained(isSync ? kCFBooleanFalse : kCFBooleanTrue).toOpaque()
            )
        }
        return sbuf
    }

    private func createAudioSampleBuffer(
        data: Data,
        formatDescription: CMAudioFormatDescription,
        pts: Int64,
        duration: UInt32,
        timescale: Int32
    ) -> CMSampleBuffer? {
        var blockBuffer: CMBlockBuffer?
        let createBlock = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: data.count,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: data.count,
            flags: 0,
            bufferOut: &blockBuffer
        )
        guard createBlock == kCMBlockBufferNoErr, let block = blockBuffer else { return nil }
        let copyStatus = data.withUnsafeBytes { raw -> OSStatus in
            guard let base = raw.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(with: base, blockBuffer: block, offsetIntoDestination: 0, dataLength: data.count)
        }
        guard copyStatus == kCMBlockBufferNoErr else { return nil }

        var packetDesc = AudioStreamPacketDescription(
            mStartOffset: 0,
            mVariableFramesInPacket: 0,
            mDataByteSize: UInt32(data.count)
        )
        var sbuf: CMSampleBuffer?
        let st = CMAudioSampleBufferCreateReadyWithPacketDescriptions(
            allocator: kCFAllocatorDefault,
            dataBuffer: block,
            formatDescription: formatDescription,
            sampleCount: 1,
            presentationTimeStamp: CMTime(value: CMTimeValue(pts), timescale: timescale),
            packetDescriptions: &packetDesc,
            sampleBufferOut: &sbuf
        )
        guard st == noErr else { return nil }
        return sbuf
    }

    // MARK: - Audio Renderer & Session

    private func attachAudioRendererIfNeeded() {
        guard !audioAttached, audioFormatDesc != nil else { return }
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try AVAudioSession.sharedInstance().setActive(true)
            audioSessionActive = true
        } catch {
            // Keep video playing silently if audio session cannot activate.
            return
        }
        audioRenderer.flush()
        audioRenderer.isMuted = false
        synchronizer.addRenderer(audioRenderer)
        audioAttached = true
    }

    private func detachAudioRendererIfNeeded() {
        guard audioAttached else { return }
        audioRenderer.flush()
        synchronizer.removeRenderer(audioRenderer, at: .invalid, completionHandler: nil)
        audioAttached = false
    }

    private func deactivateAudioSessionIfNeeded() {
        guard audioSessionActive else { return }
        audioSessionActive = false
        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
    }

    // MARK: - Timeouts & Error Handling

    private func scheduleTotalConnectTimeout(gen: UInt64) {
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.isCurrent(gen) else { return }
            self.fail(gen: gen, code: "ERR_CAM_TIMEOUT", detail: "连接或摄像头唤醒超时（16s 内未收到响应头）")
        }
        stateLock.lock()
        timeoutWorkItem?.cancel()
        timeoutWorkItem = item
        stateLock.unlock()
        demuxQueue.asyncAfter(deadline: .now() + Self.totalConnectTimeoutSec, execute: item)
    }

    private func schedulePostHeaderFirstFrameTimeout(gen: UInt64) {
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.isCurrent(gen), !self.hasReportedFirstFrame else { return }
            let detail = "收到 HTTP \(self.httpStatusCode) 后 8s 内未收到首帧视频（已收 \(self.bytesReceived)B）"
            self.fail(gen: gen, code: "ERR_CAM_TIMEOUT", detail: detail)
        }
        stateLock.lock()
        postHeaderWorkItem?.cancel()
        postHeaderWorkItem = item
        stateLock.unlock()
        demuxQueue.asyncAfter(deadline: .now() + Self.postHeaderFirstFrameTimeoutSec, execute: item)
    }

    private func cancelTotalConnectTimeout() {
        stateLock.lock()
        timeoutWorkItem?.cancel()
        timeoutWorkItem = nil
        stateLock.unlock()
    }

    private func cancelTimeouts() {
        stateLock.lock()
        timeoutWorkItem?.cancel()
        timeoutWorkItem = nil
        postHeaderWorkItem?.cancel()
        postHeaderWorkItem = nil
        stateLock.unlock()
    }

    private func handleDecodeNotification(_ err: Error?) {
        demuxQueue.async { [weak self] in
            guard let self else { return }
            let gen = self.currentGeneration()
            guard self.hasSyncedKeyframe else { return }
            self.consecutiveDecodeFailures += 1
            self.displayLayer.flush()
            self.hasSyncedKeyframe = false
            self.hasAnchoredClock = false
            if self.consecutiveDecodeFailures >= 3 {
                let msg = err?.localizedDescription ?? "VideoToolbox 硬件解码连续失败"
                self.fail(gen: gen, code: "ERR_CAM_DECODE", detail: msg)
            }
        }
    }

    private func fail(gen: UInt64, code: String, detail: String) {
        guard isCurrent(gen) else { return }
        stop()
        let formatted = CameraErrorFormatter.format(code: code, detail: detail)
        callbacks.onBuffering(false)
        callbacks.onError(formatted)
    }

    private func resetStreamStateLocked() {
        demuxer.reset()
        videoTrack = nil
        audioTrack = nil
        activeVps = []
        activeSps = []
        activePps = []
        videoFormatDesc = nil
        audioFormatDesc = nil
        hasSyncedKeyframe = false
        hasAnchoredClock = false
        hasReportedFirstFrame = false
        consecutiveDecodeFailures = 0
        httpStatusCode = 0
        bytesReceived = 0
        detachAudioRendererIfNeeded()
        deactivateAudioSessionIfNeeded()
    }

    private func nextGeneration() -> UInt64 {
        stateLock.lock()
        generation &+= 1
        let g = generation
        stateLock.unlock()
        return g
    }

    private func currentGeneration() -> UInt64 {
        stateLock.lock()
        let g = generation
        stateLock.unlock()
        return g
    }

    private func isCurrent(_ gen: UInt64) -> Bool {
        stateLock.lock()
        let ok = (generation == gen)
        stateLock.unlock()
        return ok
    }

    private func isMuted() -> Bool {
        stateLock.lock()
        let m = isMutedState
        stateLock.unlock()
        return m
    }

    private func currentGenIfMatches(_ t: URLSessionTask) -> UInt64? {
        stateLock.lock()
        let match = (task === t) ? generation : nil
        stateLock.unlock()
        return match
    }

    private func mapHttpCode(_ status: Int) -> String {
        switch status {
        case 401: return "ERR_CAM_AUTH"
        case 403: return "ERR_CAM_FORBIDDEN"
        case 404: return "ERR_CAM_NOT_FOUND"
        case 502, 522, 524, 530: return "ERR_CAM_OFFLINE"
        default: return "ERR_CAM_HTTP"
        }
    }

    private func mapHttpDetail(_ status: Int) -> String {
        switch status {
        case 401: return "go2rtc 账号或密码错误（401）"
        case 403: return "被 WAF 拦截（403），请检查 X-Gate-Key 与白名单"
        case 404: return "视频流不存在（404），请核对流名"
        case 502, 522, 524, 530: return "远程隧道在线，但 go2rtc 离线或超时（\(status)）"
        default: return "HTTP \(status)"
        }
    }
}
