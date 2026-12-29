import AVFoundation
import CoreMedia
import Foundation
import MJGateCore
import UIKit
import VideoToolbox

/// Zero-dependency native low-latency fMP4 live player powered by:
/// - `URLSession` streaming `GET /api/stream.mp4` with native auth headers
/// - `FragmentedMp4Demuxer` (`hev1`/`hvc1` HEVC, `avc1`/`avc3` H.264, `mp4a` AAC-LC)
/// - `VTDecompressionSession` (100% Apple hardware decode -> zero-copy `CVPixelBuffer`)
/// - Independent per-view `AVSampleBufferDisplayLayer` sinks (NEVER reparents a layer across modal covers!)
/// - `AVSampleBufferAudioRenderer` + `AVSampleBufferRenderSynchronizer` for unmuted audio sync
final class NativeMp4PlayerEngine: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Callbacks {
        let onBuffering: @Sendable (Bool) -> Void
        let onFirstFrame: @Sendable () -> Void
        let onError: @Sendable (String) -> Void
    }

    private let audioRenderer = AVSampleBufferAudioRenderer()
    private let synchronizer = AVSampleBufferRenderSynchronizer()

    private let demuxQueue = DispatchQueue(label: "com.mjgate.cam.demux")
    private let stateLock = NSLock()
    private let callbacks: Callbacks

    private var generation: UInt64 = 0
    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var demuxer = FragmentedMp4Demuxer()

    // Active independent display layer (never moved between views/windows)
    private weak var activeDisplayLayer: AVSampleBufferDisplayLayer?
    private var displayLayerAttachedToSync = false
    private var lastPixelBuffer: CVPixelBuffer?
    private var lastPts: CMTime = .invalid
    private var lastDuration: CMTime = .invalid

    // Active stream & VideoToolbox decoder state (exclusively on demuxQueue)
    private var videoTrack: Mp4VideoTrackInfo?
    private var audioTrack: Mp4AudioTrackInfo?
    private var activeVps: [Data] = []
    private var activeSps: [Data] = []
    private var activePps: [Data] = []
    private var videoFormatDesc: CMVideoFormatDescription?
    private var audioFormatDesc: CMAudioFormatDescription?
    private var cachedImageFormat: CMVideoFormatDescription?
    private var vtSession: VTDecompressionSession?
    private var hasSyncedKeyframe = false
    private var hasAnchoredClock = false
    private var hasReportedFirstFrame = false
    private var consecutiveDecodeFailures = 0
    private var httpStatusCode = 0
    private var bytesReceived: Int64 = 0
    private var audioAttached = false
    private var audioSessionFailedUntilMs: Int64 = 0
    private var isMutedState = true
    private var audioSessionActive = false
    private var timeoutWorkItem: DispatchWorkItem?
    private var postHeaderWorkItem: DispatchWorkItem?

    private static let totalConnectTimeoutSec: TimeInterval = 16.0
    private static let postHeaderFirstFrameTimeoutSec: TimeInterval = 8.0
    private static let unmutedLeadSec: Double = 0.28
    private static let chaseDriftLimitSec: Double = 0.80
    private static let behindDriftLimitSec: Double = -0.35

    init(callbacks: Callbacks) {
        self.callbacks = callbacks
        super.init()
        synchronizer.delaysRateChangeUntilHasSufficientMediaData = false
    }

    deinit {
        stop()
    }

    // MARK: - Independent Display Layer Binding (zero CALayer reparenting!)

    func attachDisplayLayer(_ layer: AVSampleBufferDisplayLayer) {
        demuxQueue.async { [weak self] in
            guard let self else { return }
            if self.activeDisplayLayer === layer {
                return
            }
            self.detachActiveDisplayLayerLocked()
            self.activeDisplayLayer = layer
            if !self.isMuted() && self.hasAnchoredClock {
                self.synchronizer.addRenderer(layer)
                self.displayLayerAttachedToSync = true
            }
            // Immediately paint cached last decoded frame so Home <-> Fullscreen has 0ms black flash.
            if let pb = self.lastPixelBuffer {
                let snapPts = self.lastPts
                let snapDur = self.lastDuration
                let bindGen = self.currentGeneration()
                DispatchQueue.main.async { [weak self, weak layer] in
                    guard let self, let layer, self.isCurrent(bindGen) else { return }
                    guard self.isActiveDisplayLayer(layer) else { return }
                    self.enqueuePixelBuffer(pb, pts: snapPts, duration: snapDur, to: layer, displayImmediately: true)
                }
            }
        }
    }

    func detachDisplayLayer(_ layer: AVSampleBufferDisplayLayer) {
        demuxQueue.async { [weak self] in
            guard let self, self.activeDisplayLayer === layer else { return }
            self.detachActiveDisplayLayerLocked()
        }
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
        cfg.timeoutIntervalForResource = 0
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
                if self.displayLayerAttachedToSync, let layer = self.activeDisplayLayer {
                    self.synchronizer.removeRenderer(layer, at: .invalid, completionHandler: nil)
                    self.displayLayerAttachedToSync = false
                }
                self.synchronizer.setRate(0, time: .zero)
                self.hasAnchoredClock = false
            } else if self.audioFormatDesc != nil && self.lastPts.isValid {
                self.anchorUnmutedClock(ptsSec: self.lastPts.seconds)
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
            let layerToClear = self.activeDisplayLayer
            self.synchronizer.setRate(0, time: .zero)
            self.audioRenderer.flush()
            self.resetStreamStateLocked()
            if let layer = layerToClear {
                DispatchQueue.main.async {
                    guard self.isCurrent(stoppedGen) else { return }
                    layer.flushAndRemoveImage()
                }
            }
        }
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let gen = currentGenIfMatches(dataTask) else {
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
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled { return }
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorTimedOut {
                demuxQueue.async { [weak self] in
                    guard let self, self.isCurrent(gen) else { return }
                    self.fail(gen: gen, code: "ERR_CAM_TIMEOUT", detail: "连接或唤醒超时（HTTP \(self.httpStatusCode)，已收 \(self.bytesReceived)B）")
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

    // MARK: - Demux & VideoToolbox Decode Pipeline (demuxQueue)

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
        let fd = try buildVideoFormatDescription(track: v, vps: v.vps, sps: v.sps, pps: v.pps)
        videoFormatDesc = fd
        try rebuildVtSession(formatDescription: fd)

        if let a = info.audio, a.codec == .aac {
            audioTrack = a
            audioFormatDesc = buildAudioFormatDescription(track: a)
        } else {
            audioTrack = nil
            audioFormatDesc = nil
            detachAudioRendererIfNeeded()
        }
    }

    private func rebuildVtSession(formatDescription: CMVideoFormatDescription) throws {
        if let old = vtSession {
            VTDecompressionSessionInvalidate(old)
            vtSession = nil
        }
        let attrs: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]
        ]
        var next: VTDecompressionSession?
        let status = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: formatDescription,
            decoderSpecification: nil,
            imageBufferAttributes: attrs as CFDictionary,
            outputCallback: nil,
            decompressionSessionOut: &next
        )
        guard status == noErr, let valid = next else {
            throw NSError(domain: NSOSStatusErrorDomain, code: Int(status), userInfo: [
                NSLocalizedDescriptionKey: "创建 VideoToolbox 硬件解码器失败（OSStatus \(status)）"
            ])
        }
        VTSessionSetProperty(valid, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        vtSession = valid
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

        // Dynamically rebuild format description & VT session if inline VPS/SPS/PPS changed.
        if let ns = nalResult.updatedSps, let np = nalResult.updatedPps {
            let nextVps = nalResult.updatedVps ?? activeVps
            let validSet = (v.codec == .h264) || (!nextVps.isEmpty && !ns.isEmpty && !np.isEmpty)
            if validSet,
               let rebuilt = try? buildVideoFormatDescription(track: v, vps: nextVps, sps: ns, pps: np),
               (try? rebuildVtSession(formatDescription: rebuilt)) != nil {
                activeVps = nextVps
                activeSps = ns
                activePps = np
                videoFormatDesc = rebuilt
                vDesc = rebuilt
                hasSyncedKeyframe = false
            }
        }

        if vtSession == nil {
            if (try? rebuildVtSession(formatDescription: vDesc)) == nil {
                return
            }
        }

        guard let decoder = vtSession else { return }

        if !hasSyncedKeyframe {
            guard isKeyframe else { return }
            hasSyncedKeyframe = true
        }

        guard let encodedSample = createVideoSampleBuffer(
            data: nalResult.filteredData,
            formatDescription: vDesc,
            pts: sample.pts,
            dts: sample.dts,
            duration: sample.duration,
            timescale: Int32(sample.timescale),
            isSync: isKeyframe
        ) else {
            return
        }

        var decodedBuffer: CVPixelBuffer?
        var outPts = CMTime(value: CMTimeValue(sample.pts), timescale: Int32(sample.timescale))
        var outDur = CMTime(value: CMTimeValue(sample.duration), timescale: Int32(sample.timescale))
        var decodeStatus: OSStatus = noErr
        var infoFlags = VTDecodeInfoFlags()

        let callStatus = VTDecompressionSessionDecodeFrame(
            decoder,
            sampleBuffer: encodedSample,
            flags: [], // synchronous in-order delivery, zero pointer/reorder complexity
            infoFlagsOut: &infoFlags
        ) { status, _, imageBuffer, pts, duration in
            decodeStatus = status
            decodedBuffer = imageBuffer
            if pts.isValid { outPts = pts }
            if duration.isValid { outDur = duration }
        }

        let effectiveStatus = (callStatus != noErr) ? callStatus : decodeStatus
        guard effectiveStatus == noErr, let pixelBuffer = decodedBuffer else {
            consecutiveDecodeFailures += 1
            if effectiveStatus == kVTInvalidSessionErr || effectiveStatus == kVTVideoDecoderMalfunctionErr {
                try? rebuildVtSession(formatDescription: vDesc)
                hasSyncedKeyframe = false
            }
            if consecutiveDecodeFailures >= 3 {
                fail(gen: gen, code: "ERR_CAM_DECODE", detail: "VideoToolbox 硬件解码失败（OSStatus \(effectiveStatus)）")
            }
            return
        }

        consecutiveDecodeFailures = 0
        lastPixelBuffer = pixelBuffer
        lastPts = outPts
        lastDuration = outDur

        let muted = isMuted()
        var displayImmediately = muted

        if !muted && audioFormatDesc != nil {
            let ptsSec = outPts.seconds
            if !hasAnchoredClock {
                anchorUnmutedClock(ptsSec: ptsSec)
            } else {
                let clockSec = synchronizer.currentTime().seconds
                if clockSec.isFinite {
                    let drift = ptsSec - clockSec
                    if drift > Self.chaseDriftLimitSec {
                        if isKeyframe {
                            if audioAttached { audioRenderer.flush() }
                            synchronizer.setRate(1.0, time: CMTime(seconds: max(0, ptsSec - Self.unmutedLeadSec), preferredTimescale: 90_000))
                        } else {
                            displayImmediately = true
                        }
                    } else if drift < Self.behindDriftLimitSec {
                        if audioAttached { audioRenderer.flush() }
                        synchronizer.setRate(1.0, time: CMTime(seconds: max(0, ptsSec - Self.unmutedLeadSec), preferredTimescale: 90_000))
                    }
                }
            }
        }

        if let targetLayer = activeDisplayLayer {
            DispatchQueue.main.async { [weak self, weak targetLayer] in
                guard let self, let layer = targetLayer, self.isCurrent(gen) else { return }
                self.enqueuePixelBuffer(pixelBuffer, pts: outPts, duration: outDur, to: layer, displayImmediately: displayImmediately)
            }
        }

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
        if clockSec.isFinite && sample.ptsSeconds < (clockSec - 0.12) { return }
        if clockSec.isFinite && abs(sample.ptsSeconds - clockSec) > 1.5 { return }
        guard audioRenderer.isReadyForMoreMediaData else { return }
        guard let sbuf = createAudioSampleBuffer(
            data: sample.data,
            formatDescription: aDesc,
            pts: sample.pts,
            duration: sample.duration,
            timescale: Int32(sample.timescale)
        ) else { return }
        audioRenderer.enqueue(sbuf)
    }

    // MARK: - CoreMedia & Rendering Helpers

    private func enqueuePixelBuffer(
        _ pixelBuffer: CVPixelBuffer,
        pts: CMTime,
        duration: CMTime,
        to layer: AVSampleBufferDisplayLayer,
        displayImmediately: Bool
    ) {
        let pbW = CVPixelBufferGetWidth(pixelBuffer)
        let pbH = CVPixelBufferGetHeight(pixelBuffer)
        var fd = cachedImageFormat
        if let existing = fd {
            let dims = CMVideoFormatDescriptionGetDimensions(existing)
            if Int(dims.width) != pbW || Int(dims.height) != pbH {
                fd = nil
            }
        }
        if fd == nil {
            var created: CMVideoFormatDescription?
            let fmtSt = CMVideoFormatDescriptionCreateForImageBuffer(
                allocator: kCFAllocatorDefault,
                imageBuffer: pixelBuffer,
                formatDescriptionOut: &created
            )
            guard fmtSt == noErr, let validFd = created else { return }
            cachedImageFormat = validFd
            fd = validFd
        }
        guard let fd else { return }
        var timing = CMSampleTimingInfo(
            duration: duration.isValid ? duration : .invalid,
            presentationTimeStamp: displayImmediately ? .invalid : pts,
            decodeTimeStamp: .invalid
        )
        var sbuf: CMSampleBuffer?
        let st = CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescription: fd,
            sampleTiming: &timing,
            sampleBufferOut: &sbuf
        )
        guard st == noErr, let valid = sbuf else { return }
        if displayImmediately,
           let arr = CMSampleBufferGetSampleAttachmentsArray(valid, createIfNecessary: true),
           CFArrayGetCount(arr) > 0,
           let raw = CFArrayGetValueAtIndex(arr, 0) {
            let dict = unsafeBitCast(raw, to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
            )
        }
        if layer.status == .failed || layer.requiresFlushToResumeDecoding {
            layer.flush()
        }
        layer.enqueue(valid)
    }

    private func anchorUnmutedClock(ptsSec: Double) {
        let startSec = max(0, ptsSec - Self.unmutedLeadSec)
        if let layer = activeDisplayLayer, !displayLayerAttachedToSync {
            synchronizer.addRenderer(layer)
            displayLayerAttachedToSync = true
        }
        synchronizer.setRate(1.0, time: CMTime(seconds: startSec, preferredTimescale: 90_000))
        hasAnchoredClock = true
        attachAudioRendererIfNeeded()
    }

    private func detachActiveDisplayLayerLocked() {
        if displayLayerAttachedToSync, let layer = activeDisplayLayer {
            synchronizer.removeRenderer(layer, at: .invalid, completionHandler: nil)
            displayLayerAttachedToSync = false
        }
        activeDisplayLayer = nil
    }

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
            blockBufferOut: &blockBuffer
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
            blockBufferOut: &blockBuffer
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
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        guard nowMs >= audioSessionFailedUntilMs else { return }
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try AVAudioSession.sharedInstance().setActive(true)
            audioSessionActive = true
        } catch {
            audioSessionFailedUntilMs = nowMs + 2_000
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

    // MARK: - Timeouts & State Helpers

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
            self.fail(gen: gen, code: "ERR_CAM_TIMEOUT", detail: "收到 HTTP \(self.httpStatusCode) 后 8s 内未收到首帧视频（已收 \(self.bytesReceived)B）")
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

    private func fail(gen: UInt64, code: String, detail: String) {
        stateLock.lock()
        guard generation == gen else {
            stateLock.unlock()
            return
        }
        stateLock.unlock()
        stop()
        let formatted = CameraErrorFormatter.format(code: code, detail: detail)
        callbacks.onBuffering(false)
        callbacks.onError(formatted)
    }

    private func resetStreamStateLocked() {
        if let vt = vtSession {
            VTDecompressionSessionInvalidate(vt)
            vtSession = nil
        }
        demuxer.reset()
        videoTrack = nil
        audioTrack = nil
        activeVps = []
        activeSps = []
        activePps = []
        videoFormatDesc = nil
        audioFormatDesc = nil
        cachedImageFormat = nil
        audioSessionFailedUntilMs = 0
        lastPixelBuffer = nil
        lastPts = .invalid
        lastDuration = .invalid
        hasSyncedKeyframe = false
        hasAnchoredClock = false
        hasReportedFirstFrame = false
        consecutiveDecodeFailures = 0
        httpStatusCode = 0
        bytesReceived = 0
        detachAudioRendererIfNeeded()
        deactivateAudioSessionIfNeeded()
        if displayLayerAttachedToSync, let layer = activeDisplayLayer {
            synchronizer.removeRenderer(layer, at: .invalid, completionHandler: nil)
            displayLayerAttachedToSync = false
        }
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
        defer { stateLock.unlock() }
        return generation
    }

    private func isActiveDisplayLayer(_ layer: AVSampleBufferDisplayLayer) -> Bool {
        activeDisplayLayer === layer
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
        case 401: return "缺少监控令牌或令牌无效/已吊销（401）"
        case 403: return "被 WAF 拦截或监控令牌无效/已吊销（403），请检查 X-Gate-Key 与 X-Cam-Token"
        case 404: return "视频流不存在（404），请核对流名"
        case 502, 522, 524, 530: return "远程隧道在线，但 go2rtc 离线或超时（\(status)）"
        default: return "HTTP \(status)"
        }
    }
}
