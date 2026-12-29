import Foundation

// MARK: - Error & Diagnostics Sanitizer

public enum CameraErrorFormatter {
    public static func format(code: String, detail: String) -> String {
        let cleanCode = code.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanDetail = sanitize(detail)
        if cleanCode.isEmpty { return cleanDetail }
        if cleanDetail.isEmpty { return cleanCode }
        return "\(cleanCode): \(cleanDetail)"
    }

    /// Strips any accidental header values, credentials, or RTSP userinfo before UI display / clipboard copy.
    public static func sanitize(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return "" }

        // Redact userinfo in rtsp:// / http:// / https:// URLs.
        if let rx = try? NSRegularExpression(pattern: #"(?i)(rtsp|rtsps|http|https)://[^/\s@]+@"#) {
            text = rx.stringByReplacingMatches(
                in: text,
                range: NSRange(text.startIndex..., in: text),
                withTemplate: "$1://***@"
            )
        }
        // Redact sensitive key/header assignments & query/token secrets (incl. X-Cam-Token, X-MJGate-Auth, Basic/Bearer, MJG1:/MJGR1:).
        if let rx = try? NSRegularExpression(pattern: #"(?i)(x-gate-key|x-cam-token|x-mjgate-auth|cam_token|cf-access-client-secret|cf-access-client-id|authorization)\s*[:=]\s*((?:basic|bearer)\s+)?[^\s,;]+"#) {
            text = rx.stringByReplacingMatches(
                in: text,
                range: NSRange(text.startIndex..., in: text),
                withTemplate: "$1: ***"
            )
        }
        if let rx = try? NSRegularExpression(pattern: #"(?i)([?&](?:t|token|cam_token)=)[^&\s,;]+"#) {
            text = rx.stringByReplacingMatches(
                in: text,
                range: NSRange(text.startIndex..., in: text),
                withTemplate: "$1***"
            )
        }
        if let rx = try? NSRegularExpression(pattern: #"(?i)(MJG1:|MJGR1:)[A-Za-z0-9_\-+=]+"#) {
            text = rx.stringByReplacingMatches(
                in: text,
                range: NSRange(text.startIndex..., in: text),
                withTemplate: "$1***"
            )
        }
        if text.count > 600 {
            text = String(text.prefix(600)) + "..."
        }
        return text
    }
}

// MARK: - Demuxer Models

public enum Mp4VideoCodec: String, Equatable, Sendable {
    case hevc
    case h264
}

public enum Mp4AudioCodec: String, Equatable, Sendable {
    case aac
    case unsupported
}

public struct Mp4VideoTrackInfo: Equatable, Sendable {
    public let trackId: UInt32
    public let codec: Mp4VideoCodec
    public let sampleEntryFourCC: String
    public let timescale: UInt32
    public let width: Int
    public let height: Int
    public let nalLengthSize: Int
    public let vps: [Data]
    public let sps: [Data]
    public let pps: [Data]
    public let defaultDuration: UInt32
    public let defaultSize: UInt32
    public let defaultFlags: UInt32
}

public struct Mp4AudioTrackInfo: Equatable, Sendable {
    public let trackId: UInt32
    public let codec: Mp4AudioCodec
    public let sampleEntryFourCC: String
    public let timescale: UInt32
    public let sampleRate: Int
    public let channels: Int
    public let objectTypeIndication: UInt8
    public let audioSpecificConfig: Data
    public let esDescriptorBytes: Data
    public let defaultDuration: UInt32
    public let defaultSize: UInt32
    public let defaultFlags: UInt32
}

public struct Mp4InitInfo: Equatable, Sendable {
    public let video: Mp4VideoTrackInfo?
    public let audio: Mp4AudioTrackInfo?
}

public struct Mp4MediaSample: Equatable, Sendable {
    public let trackId: UInt32
    public let data: Data
    public let dts: Int64
    public let pts: Int64
    public let duration: UInt32
    public let timescale: UInt32
    public let isSync: Bool

    public var ptsSeconds: Double {
        guard timescale > 0 else { return 0 }
        return Double(pts) / Double(timescale)
    }

    public var durationSeconds: Double {
        guard timescale > 0 else { return 0 }
        return Double(duration) / Double(timescale)
    }
}

public enum Mp4DemuxEvent: Equatable, Sendable {
    case initSegment(Mp4InitInfo)
    case videoSample(Mp4MediaSample)
    case audioSample(Mp4MediaSample)
}

public enum Mp4DemuxError: Error, LocalizedError, Equatable, Sendable {
    case corruptBox(String)
    case boxTooLarge(String, Int)
    case missingMoov
    case noSupportedVideoTrack

    public var errorDescription: String? {
        switch self {
        case .corruptBox(let detail): return "fMP4 容器损坏（\(detail)）"
        case .boxTooLarge(let type, let size): return "fMP4 Box 异常过大（\(type), \(size)B）"
        case .missingMoov: return "未收到视频初始化段（moov）"
        case .noSupportedVideoTrack: return "未检测到受支持的视频轨（需 H.265 或 H.264）"
        }
    }
}

// MARK: - AudioSpecificConfig Helper

public struct AudioSpecificConfigInfo: Equatable, Sendable {
    public let audioObjectType: Int
    public let sampleRate: Int
    public let channels: Int

    private static let sampleRateTable: [Int] = [
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    ]

    public static func parse(_ data: Data) -> AudioSpecificConfigInfo? {
        let bytes = [UInt8](data)
        guard bytes.count >= 2 else { return nil }
        var bitPos = 0
        func readBits(_ count: Int) -> Int? {
            guard bitPos + count <= bytes.count * 8 else { return nil }
            var val = 0
            for _ in 0..<count {
                let byteIdx = bitPos >> 3
                let bitIdx = 7 - (bitPos & 7)
                val = (val << 1) | Int((bytes[byteIdx] >> bitIdx) & 1)
                bitPos += 1
            }
            return val
        }
        guard var aot = readBits(5) else { return nil }
        if aot == 31 {
            guard let ext = readBits(6) else { return nil }
            aot = 32 + ext
        }
        guard let freqIdx = readBits(4) else { return nil }
        let sampleRate: Int
        if freqIdx == 15 {
            guard let custom = readBits(24) else { return nil }
            sampleRate = custom
        } else if freqIdx >= 0 && freqIdx < sampleRateTable.count {
            sampleRate = sampleRateTable[freqIdx]
        } else {
            sampleRate = 0
        }
        guard let channels = readBits(4) else { return nil }
        return AudioSpecificConfigInfo(audioObjectType: aot, sampleRate: sampleRate, channels: channels)
    }
}

// MARK: - NAL Unit Parser (HVCC / AVCC length-prefixed samples)

public struct NalFilterResult: Equatable, Sendable {
    public let filteredData: Data
    public let containsKeyframe: Bool
    public let updatedVps: [Data]?
    public let updatedSps: [Data]?
    public let updatedPps: [Data]?
}

public enum NalUnitParser {
    public static func isKeyframeNal(firstByte: UInt8, codec: Mp4VideoCodec) -> Bool {
        switch codec {
        case .hevc:
            let nalType = (firstByte >> 1) & 0x3F
            return (16...21).contains(nalType)
        case .h264:
            let nalType = firstByte & 0x1F
            return nalType == 5
        }
    }

    /// Walks length-prefixed NAL units inside one sample, detects keyframes, strips inline
    /// parameter sets identical to the active format description, and surfaces updated ones.
    public static func inspectAndFilter(
        sampleData: Data,
        codec: Mp4VideoCodec,
        lengthSize: Int,
        activeVps: [Data],
        activeSps: [Data],
        activePps: [Data]
    ) -> NalFilterResult {
        guard lengthSize == 1 || lengthSize == 2 || lengthSize == 4 else {
            return NalFilterResult(filteredData: sampleData, containsKeyframe: false, updatedVps: nil, updatedSps: nil, updatedPps: nil)
        }
        let bytes = [UInt8](sampleData)
        var pos = 0
        var hasKeyframe = false
        var newVps: [Data] = []
        var newSps: [Data] = []
        var newPps: [Data] = []
        var didStripAny = false
        var keptChunks: [Range<Int>] = []

        while pos + lengthSize <= bytes.count {
            var nalLen = 0
            for i in 0..<lengthSize {
                nalLen = (nalLen << 8) | Int(bytes[pos + i])
            }
            let nalStart = pos + lengthSize
            let nalEnd = nalStart + nalLen
            guard nalLen > 0, nalEnd <= bytes.count else {
                // Malformed length prefix — pass original buffer untouched so decoder can report/skip cleanly.
                return NalFilterResult(filteredData: sampleData, containsKeyframe: hasKeyframe, updatedVps: nil, updatedSps: nil, updatedPps: nil)
            }
            let first = bytes[nalStart]
            if isKeyframeNal(firstByte: first, codec: codec) {
                hasKeyframe = true
            }
            var isParamSet = false
            switch codec {
            case .hevc:
                let nt = (first >> 1) & 0x3F
                if nt == 32 {
                    isParamSet = true
                    newVps.append(Data(bytes[nalStart..<nalEnd]))
                } else if nt == 33 {
                    isParamSet = true
                    newSps.append(Data(bytes[nalStart..<nalEnd]))
                } else if nt == 34 {
                    isParamSet = true
                    newPps.append(Data(bytes[nalStart..<nalEnd]))
                }
            case .h264:
                let nt = first & 0x1F
                if nt == 7 {
                    isParamSet = true
                    newSps.append(Data(bytes[nalStart..<nalEnd]))
                } else if nt == 8 {
                    isParamSet = true
                    newPps.append(Data(bytes[nalStart..<nalEnd]))
                }
            }
            if isParamSet {
                didStripAny = true
            } else {
                keptChunks.append(pos..<nalEnd)
            }
            pos = nalEnd
        }

        let vpsUpdate: [Data]? = (!newVps.isEmpty && newVps != activeVps) ? newVps : nil
        let spsUpdate: [Data]? = (!newSps.isEmpty && newSps != activeSps) ? newSps : nil
        let ppsUpdate: [Data]? = (!newPps.isEmpty && newPps != activePps) ? newPps : nil

        // Only emit filtered buffer when we stripped param sets AND kept actual slice data.
        let filtered: Data
        if didStripAny && !keptChunks.isEmpty && pos == bytes.count {
            var out = Data()
            out.reserveCapacity(sampleData.count)
            for r in keptChunks {
                out.append(contentsOf: bytes[r])
            }
            filtered = out
        } else {
            filtered = sampleData
        }

        return NalFilterResult(
            filteredData: filtered,
            containsKeyframe: hasKeyframe,
            updatedVps: vpsUpdate,
            updatedSps: spsUpdate,
            updatedPps: ppsUpdate
        )
    }
}

// MARK: - Streaming Fragmented MP4 Demuxer

public final class FragmentedMp4Demuxer: @unchecked Sendable {
    private static let maxBoxBytes = 32 * 1024 * 1024
    private static let compactThreshold = 65536

    private struct TrackDefaults {
        var defaultDuration: UInt32 = 0
        var defaultSize: UInt32 = 0
        var defaultFlags: UInt32 = 0
    }

    private struct PendingSampleSpec {
        let trackId: UInt32
        let byteOffsetInMoofSpace: Int64
        let size: UInt32
        let dts: Int64
        let pts: Int64
        let duration: UInt32
        let flags: UInt32
    }

    private struct PendingMoof {
        let moofSize: Int64
        var bytesAfterMoof: Int64
        let samples: [PendingSampleSpec]
    }

    private var buffer = Data()
    private var readCursor = 0
    private var videoTrack: Mp4VideoTrackInfo?
    private var audioTrack: Mp4AudioTrackInfo?
    private var pendingMoof: PendingMoof?
    private var nextDtsByTrack: [UInt32: Int64] = [:]

    public init() {}

    public func reset() {
        buffer.removeAll(keepingCapacity: false)
        readCursor = 0
        videoTrack = nil
        audioTrack = nil
        pendingMoof = nil
        nextDtsByTrack.removeAll()
    }

    public func append(_ chunk: Data) throws -> [Mp4DemuxEvent] {
        guard !chunk.isEmpty else { return [] }
        buffer.append(chunk)
        var events: [Mp4DemuxEvent] = []

        while true {
            let available = buffer.count - readCursor
            guard available >= 8 else { break }

            let headerBytes = [UInt8](buffer[buffer.index(buffer.startIndex, offsetBy: readCursor)..<buffer.index(buffer.startIndex, offsetBy: readCursor + 8)])
            let size32 = readU32(headerBytes, at: 0)
            let type = String(bytes: headerBytes[4..<8], encoding: .isoLatin1) ?? "????"
            var boxHeaderSize = 8
            var boxSize64 = UInt64(size32)

            if size32 == 1 {
                guard available >= 16 else { break }
                let extStart = buffer.index(buffer.startIndex, offsetBy: readCursor + 8)
                let extBytes = [UInt8](buffer[extStart..<buffer.index(extStart, offsetBy: 8)])
                boxSize64 = readU64(extBytes, at: 0)
                boxHeaderSize = 16
            } else if size32 == 0 {
                throw Mp4DemuxError.corruptBox("不支持无长度顶层 Box \(type)")
            }

            if boxSize64 < UInt64(boxHeaderSize) {
                throw Mp4DemuxError.corruptBox("Box \(type) 长度非法 (\(boxSize64))")
            }
            if boxSize64 > UInt64(Self.maxBoxBytes) {
                throw Mp4DemuxError.boxTooLarge(type, Int(min(boxSize64, UInt64(Int.max))))
            }
            let boxSize = Int(boxSize64)
            guard available >= boxSize else { break }

            let payloadStart = buffer.index(buffer.startIndex, offsetBy: readCursor + boxHeaderSize)
            let payloadEnd = buffer.index(buffer.startIndex, offsetBy: readCursor + boxSize)
            let payload = Data(buffer[payloadStart..<payloadEnd])

            readCursor += boxSize
            if readCursor >= buffer.count {
                buffer.removeAll(keepingCapacity: true)
                readCursor = 0
            } else if readCursor >= Self.compactThreshold {
                buffer.removeSubrange(buffer.startIndex..<buffer.index(buffer.startIndex, offsetBy: readCursor))
                readCursor = 0
            }

            switch type {
            case "ftyp":
                pendingMoof = nil
            case "moov":
                let initInfo = try parseMoov(payload)
                self.videoTrack = initInfo.video
                self.audioTrack = initInfo.audio
                self.pendingMoof = nil
                self.nextDtsByTrack.removeAll()
                events.append(.initSegment(initInfo))
            case "moof":
                guard videoTrack != nil || audioTrack != nil else {
                    throw Mp4DemuxError.missingMoov
                }
                pendingMoof = try parseMoof(payload, moofBoxSize: Int64(boxSize))
            case "mdat":
                if let moof = pendingMoof {
                    let mdatSamples = try extractSamples(fromMdatPayload: payload, mdatHeaderSize: Int64(boxHeaderSize), moof: moof)
                    events.append(contentsOf: mdatSamples)
                    pendingMoof = nil
                }
            default:
                if var moof = pendingMoof {
                    moof.bytesAfterMoof += Int64(boxSize)
                    pendingMoof = moof
                }
            }
        }
        return events
    }

    // MARK: - moov Parsing

    private func parseMoov(_ payload: Data) throws -> Mp4InitInfo {
        let bytes = [UInt8](payload)
        let children = try parseBoxes(bytes, range: 0..<bytes.count)
        var trexByTrack: [UInt32: TrackDefaults] = [:]

        for box in children where box.type == "mvex" {
            let mvexChildren = try parseBoxes(bytes, range: box.payloadRange)
            for c in mvexChildren where c.type == "trex" {
                let p = c.payloadRange
                if p.count >= 24 {
                    let tid = readU32(bytes, at: p.lowerBound + 4)
                    let defDur = readU32(bytes, at: p.lowerBound + 12)
                    let defSz = readU32(bytes, at: p.lowerBound + 16)
                    let defFl = readU32(bytes, at: p.lowerBound + 20)
                    trexByTrack[tid] = TrackDefaults(defaultDuration: defDur, defaultSize: defSz, defaultFlags: defFl)
                }
            }
        }

        var foundVideo: Mp4VideoTrackInfo?
        var foundAudio: Mp4AudioTrackInfo?

        for box in children where box.type == "trak" {
            let trakChildren = try parseBoxes(bytes, range: box.payloadRange)
            var trackId: UInt32 = 0
            var tkhdW = 0
            var tkhdH = 0
            var mdiaBox: BoxSlice?

            for c in trakChildren {
                if c.type == "tkhd" {
                    let p = c.payloadRange
                    guard p.count >= 84 else { continue }
                    let ver = bytes[p.lowerBound]
                    let idOff = p.lowerBound + (ver == 0 ? 12 : 20)
                    let wOff = p.lowerBound + (ver == 0 ? 76 : 88)
                    guard wOff + 8 <= p.upperBound else { continue }
                    trackId = readU32(bytes, at: idOff)
                    tkhdW = Int(readU32(bytes, at: wOff) >> 16)
                    tkhdH = Int(readU32(bytes, at: wOff + 4) >> 16)
                } else if c.type == "mdia" {
                    mdiaBox = c
                }
            }
            guard let mdia = mdiaBox, trackId != 0 else { continue }
            let mdiaChildren = try parseBoxes(bytes, range: mdia.payloadRange)
            var timescale: UInt32 = 0
            var handlerType = ""
            var minfBox: BoxSlice?

            for c in mdiaChildren {
                if c.type == "mdhd" {
                    let p = c.payloadRange
                    guard p.count >= 24 else { continue }
                    let ver = bytes[p.lowerBound]
                    let tsOff = p.lowerBound + (ver == 0 ? 12 : 20)
                    guard tsOff + 4 <= p.upperBound else { continue }
                    timescale = readU32(bytes, at: tsOff)
                } else if c.type == "hdlr" {
                    let p = c.payloadRange
                    guard p.count >= 12 else { continue }
                    handlerType = String(bytes: bytes[(p.lowerBound + 8)..<(p.lowerBound + 12)], encoding: .isoLatin1) ?? ""
                } else if c.type == "minf" {
                    minfBox = c
                }
            }
            guard let minf = minfBox else { continue }
            let stblBox = try parseBoxes(bytes, range: minf.payloadRange).first { $0.type == "stbl" }
            guard let stbl = stblBox else { continue }
            let stsdBox = try parseBoxes(bytes, range: stbl.payloadRange).first { $0.type == "stsd" }
            guard let stsd = stsdBox, stsd.payloadRange.count >= 8 else { continue }

            let entryCount = Int(readU32(bytes, at: stsd.payloadRange.lowerBound + 4))
            guard entryCount >= 1 else { continue }
            let entries = try parseBoxes(bytes, range: (stsd.payloadRange.lowerBound + 8)..<stsd.payloadRange.upperBound)
            guard !entries.isEmpty else { continue }

            let defaults = trexByTrack[trackId] ?? TrackDefaults()

            if handlerType == "vide", foundVideo == nil {
                for entry in entries {
                    if let v = try parseVideoEntry(bytes, entry: entry, trackId: trackId, timescale: timescale, tkhdW: tkhdW, tkhdH: tkhdH, defaults: defaults) {
                        foundVideo = v
                        break
                    }
                }
            } else if handlerType == "soun", foundAudio == nil {
                for entry in entries {
                    if let a = try parseAudioEntry(bytes, entry: entry, trackId: trackId, timescale: timescale, defaults: defaults) {
                        foundAudio = a
                        break
                    }
                }
            }
        }

        guard foundVideo != nil else {
            throw Mp4DemuxError.noSupportedVideoTrack
        }
        return Mp4InitInfo(video: foundVideo, audio: foundAudio)
    }

    private func parseVideoEntry(
        _ bytes: [UInt8],
        entry: BoxSlice,
        trackId: UInt32,
        timescale: UInt32,
        tkhdW: Int,
        tkhdH: Int,
        defaults: TrackDefaults
    ) throws -> Mp4VideoTrackInfo? {
        let p = entry.payloadRange
        guard p.count >= 78 else { return nil }
        let width = Int(readU16(bytes, at: p.lowerBound + 24))
        let height = Int(readU16(bytes, at: p.lowerBound + 26))
        let childBoxes = try parseBoxes(bytes, range: (p.lowerBound + 78)..<p.upperBound)

        if entry.type == "hev1" || entry.type == "hvc1" {
            guard let hvcc = childBoxes.first(where: { $0.type == "hvcC" }) else { return nil }
            let hp = hvcc.payloadRange
            guard hp.count >= 23 else { return nil }
            let nalLenSize = Int(bytes[hp.lowerBound + 21] & 0x03) + 1
            let numArrays = Int(bytes[hp.lowerBound + 22])
            var ap = hp.lowerBound + 23
            var vps: [Data] = []
            var sps: [Data] = []
            var pps: [Data] = []

            for _ in 0..<numArrays {
                guard ap + 3 <= hp.upperBound else { break }
                let nalType = bytes[ap] & 0x3F
                let numNalus = Int(readU16(bytes, at: ap + 1))
                ap += 3
                for _ in 0..<numNalus {
                    guard ap + 2 <= hp.upperBound else { break }
                    let nlen = Int(readU16(bytes, at: ap))
                    ap += 2
                    guard ap + nlen <= hp.upperBound else { break }
                    let nData = Data(bytes[ap..<(ap + nlen)])
                    ap += nlen
                    if nalType == 32 { vps.append(nData) }
                    else if nalType == 33 { sps.append(nData) }
                    else if nalType == 34 { pps.append(nData) }
                }
            }
            guard !sps.isEmpty && !pps.isEmpty else { return nil }
            return Mp4VideoTrackInfo(
                trackId: trackId,
                codec: .hevc,
                sampleEntryFourCC: entry.type,
                timescale: timescale > 0 ? timescale : 90000,
                width: width > 0 ? width : tkhdW,
                height: height > 0 ? height : tkhdH,
                nalLengthSize: nalLenSize,
                vps: vps,
                sps: sps,
                pps: pps,
                defaultDuration: defaults.defaultDuration,
                defaultSize: defaults.defaultSize,
                defaultFlags: defaults.defaultFlags
            )
        }

        if entry.type == "avc1" || entry.type == "avc3" {
            guard let avcc = childBoxes.first(where: { $0.type == "avcC" }) else { return nil }
            let ap0 = avcc.payloadRange
            guard ap0.count >= 7 else { return nil }
            let nalLenSize = Int(bytes[ap0.lowerBound + 4] & 0x03) + 1
            let numSps = Int(bytes[ap0.lowerBound + 5] & 0x1F)
            var ap = ap0.lowerBound + 6
            var sps: [Data] = []
            for _ in 0..<numSps {
                guard ap + 2 <= ap0.upperBound else { break }
                let sl = Int(readU16(bytes, at: ap))
                ap += 2
                guard ap + sl <= ap0.upperBound else { break }
                sps.append(Data(bytes[ap..<(ap + sl)]))
                ap += sl
            }
            guard ap + 1 <= ap0.upperBound else { return nil }
            let numPps = Int(bytes[ap])
            ap += 1
            var pps: [Data] = []
            for _ in 0..<numPps {
                guard ap + 2 <= ap0.upperBound else { break }
                let pl = Int(readU16(bytes, at: ap))
                ap += 2
                guard ap + pl <= ap0.upperBound else { break }
                pps.append(Data(bytes[ap..<(ap + pl)]))
                ap += pl
            }
            guard !sps.isEmpty && !pps.isEmpty else { return nil }
            return Mp4VideoTrackInfo(
                trackId: trackId,
                codec: .h264,
                sampleEntryFourCC: entry.type,
                timescale: timescale > 0 ? timescale : 90000,
                width: width > 0 ? width : tkhdW,
                height: height > 0 ? height : tkhdH,
                nalLengthSize: nalLenSize,
                vps: [],
                sps: sps,
                pps: pps,
                defaultDuration: defaults.defaultDuration,
                defaultSize: defaults.defaultSize,
                defaultFlags: defaults.defaultFlags
            )
        }

        return nil
    }

    private func parseAudioEntry(
        _ bytes: [UInt8],
        entry: BoxSlice,
        trackId: UInt32,
        timescale: UInt32,
        defaults: TrackDefaults
    ) throws -> Mp4AudioTrackInfo? {
        let p = entry.payloadRange
        guard p.count >= 28 else { return nil }
        let version = readU16(bytes, at: p.lowerBound + 8)
        let channelsFromEntry = Int(readU16(bytes, at: p.lowerBound + 16))
        let sampleRateFixed = readU32(bytes, at: p.lowerBound + 24)
        let sampleRateFromEntry = Int(sampleRateFixed >> 16)
        let childOffset: Int
        switch version {
        case 1: childOffset = 44
        case 2: childOffset = 64
        default: childOffset = 28
        }
        guard p.lowerBound + childOffset <= p.upperBound else { return nil }
        let children = try parseBoxes(bytes, range: (p.lowerBound + childOffset)..<p.upperBound)

        guard entry.type == "mp4a", let esds = children.first(where: { $0.type == "esds" }), esds.payloadRange.count >= 5 else {
            return Mp4AudioTrackInfo(
                trackId: trackId,
                codec: .unsupported,
                sampleEntryFourCC: entry.type,
                timescale: timescale,
                sampleRate: sampleRateFromEntry > 0 ? sampleRateFromEntry : Int(timescale),
                channels: max(channelsFromEntry, 1),
                objectTypeIndication: 0,
                audioSpecificConfig: Data(),
                esDescriptorBytes: Data(),
                defaultDuration: defaults.defaultDuration,
                defaultSize: defaults.defaultSize,
                defaultFlags: defaults.defaultFlags
            )
        }

        let ep = (esds.payloadRange.lowerBound + 4)..<esds.payloadRange.upperBound // skip version + flags
        let esDescBytes = Data(bytes[ep])
        let parsedEsds = parseEsdsDescriptor(bytes, range: ep)
        let ascInfo = AudioSpecificConfigInfo.parse(parsedEsds.asc)
        let isAac = parsedEsds.oti == 0x40 || parsedEsds.oti == 0x66 || parsedEsds.oti == 0x67 || parsedEsds.oti == 0x68

        // go2rtc frequently writes sample_rate=0 in mp4a entry — fall back to ASC then mdhd.timescale.
        let resolvedRate: Int = {
            if sampleRateFromEntry > 0 { return sampleRateFromEntry }
            if let r = ascInfo?.sampleRate, r > 0 { return r }
            return Int(timescale)
        }()
        let resolvedChannels: Int = {
            if let c = ascInfo?.channels, c > 0 { return c }
            return max(channelsFromEntry, 1)
        }()

        return Mp4AudioTrackInfo(
            trackId: trackId,
            codec: (isAac && !parsedEsds.asc.isEmpty) ? .aac : .unsupported,
            sampleEntryFourCC: entry.type,
            timescale: timescale > 0 ? timescale : UInt32(max(resolvedRate, 1)),
            sampleRate: resolvedRate,
            channels: resolvedChannels,
            objectTypeIndication: parsedEsds.oti,
            audioSpecificConfig: parsedEsds.asc,
            esDescriptorBytes: esDescBytes,
            defaultDuration: defaults.defaultDuration,
            defaultSize: defaults.defaultSize,
            defaultFlags: defaults.defaultFlags
        )
    }

    private func parseEsdsDescriptor(_ bytes: [UInt8], range: Range<Int>) -> (oti: UInt8, asc: Data) {
        var pos = range.lowerBound
        var oti: UInt8 = 0
        var asc = Data()

        func readDescriptorLength(_ idx: inout Int, end: Int) -> Int? {
            var length = 0
            for _ in 0..<4 {
                guard idx < end else { return nil }
                let b = bytes[idx]
                idx += 1
                length = (length << 7) | Int(b & 0x7F)
                if (b & 0x80) == 0 { return length }
            }
            return length
        }

        while pos < range.upperBound {
            let tag = bytes[pos]
            pos += 1
            guard let len = readDescriptorLength(&pos, end: range.upperBound) else { break }
            let end = min(pos + len, range.upperBound)

            if tag == 0x03 { // ES_Descriptor
                guard pos + 3 <= end else { pos = end; continue }
                let flags = bytes[pos + 2]
                pos += 3
                if (flags & 0x80) != 0 { pos += 2 } // streamDependenceFlag
                if (flags & 0x40) != 0 && pos < end { pos += 1 + Int(bytes[pos]) } // URL_Flag
                if (flags & 0x20) != 0 { pos += 2 } // OCRstreamFlag
                let inner = parseEsdsDescriptor(bytes, range: min(pos, end)..<end)
                if inner.oti != 0 { oti = inner.oti }
                if !inner.asc.isEmpty { asc = inner.asc }
            } else if tag == 0x04 { // DecoderConfigDescriptor
                guard pos + 13 <= end else { pos = end; continue }
                oti = bytes[pos]
                let inner = parseEsdsDescriptor(bytes, range: (pos + 13)..<end)
                if !inner.asc.isEmpty { asc = inner.asc }
            } else if tag == 0x05 { // DecoderSpecificInfo == AudioSpecificConfig
                asc = Data(bytes[pos..<end])
            }
            pos = end
        }
        return (oti, asc)
    }

    // MARK: - moof / mdat Parsing

    private func parseMoof(_ payload: Data, moofBoxSize: Int64) throws -> PendingMoof {
        let bytes = [UInt8](payload)
        let children = try parseBoxes(bytes, range: 0..<bytes.count)
        var specs: [PendingSampleSpec] = []

        for traf in children where traf.type == "traf" {
            let trafChildren = try parseBoxes(bytes, range: traf.payloadRange)
            guard let tfhd = trafChildren.first(where: { $0.type == "tfhd" }), tfhd.payloadRange.count >= 8 else {
                continue
            }
            let fp = tfhd.payloadRange
            let tfhdFlags = readU32(bytes, at: fp.lowerBound) & 0x00FF_FFFF
            let trackId = readU32(bytes, at: fp.lowerBound + 4)

            let defDurInit: UInt32
            let defSzInit: UInt32
            let defFlInit: UInt32
            if let v = videoTrack, v.trackId == trackId {
                defDurInit = v.defaultDuration; defSzInit = v.defaultSize; defFlInit = v.defaultFlags
            } else if let a = audioTrack, a.trackId == trackId {
                defDurInit = a.defaultDuration; defSzInit = a.defaultSize; defFlInit = a.defaultFlags
            } else {
                defDurInit = 0; defSzInit = 0; defFlInit = 0
            }

            var off = fp.lowerBound + 8
            var baseDataOffset: Int64 = 0 // default-base-is-moof relative to moof start
            var hasExplicitBase = false
            var defDur = defDurInit
            var defSize = defSzInit
            var defFlags = defFlInit

            if (tfhdFlags & 0x000001) != 0, off + 8 <= fp.upperBound {
                baseDataOffset = Int64(bitPattern: readU64(bytes, at: off))
                hasExplicitBase = true
                off += 8
            }
            if (tfhdFlags & 0x000002) != 0, off + 4 <= fp.upperBound { off += 4 } // sample_description_index
            if (tfhdFlags & 0x000008) != 0, off + 4 <= fp.upperBound { defDur = readU32(bytes, at: off); off += 4 }
            if (tfhdFlags & 0x000010) != 0, off + 4 <= fp.upperBound { defSize = readU32(bytes, at: off); off += 4 }
            if (tfhdFlags & 0x000020) != 0, off + 4 <= fp.upperBound { defFlags = readU32(bytes, at: off); off += 4 }

            var dtsCursor = nextDtsByTrack[trackId] ?? 0
            if let tfdt = trafChildren.first(where: { $0.type == "tfdt" }), tfdt.payloadRange.count >= 8 {
                let tp = tfdt.payloadRange
                let ver = bytes[tp.lowerBound]
                if ver == 1, tp.count >= 12 {
                    dtsCursor = Int64(bitPattern: readU64(bytes, at: tp.lowerBound + 4))
                } else {
                    dtsCursor = Int64(readU32(bytes, at: tp.lowerBound + 4))
                }
            }

            var runningOffset = hasExplicitBase ? baseDataOffset : 0

            for trun in trafChildren where trun.type == "trun" {
                let rp = trun.payloadRange
                guard rp.count >= 8 else { continue }
                let ver = bytes[rp.lowerBound]
                let trunFlags = readU32(bytes, at: rp.lowerBound) & 0x00FF_FFFF
                let rawSampleCount = readU32(bytes, at: rp.lowerBound + 4)
                guard rawSampleCount <= 100_000 else {
                    throw Mp4DemuxError.corruptBox("trun sampleCount 过大 (\(rawSampleCount))")
                }
                let sampleCount = Int(rawSampleCount)
                var p = rp.lowerBound + 8

                if (trunFlags & 0x000001) != 0 {
                    guard p + 4 <= rp.upperBound else {
                        throw Mp4DemuxError.corruptBox("trun data_offset 截断")
                    }
                    let dataOffset = Int64(readI32(bytes, at: p))
                    let base = hasExplicitBase ? baseDataOffset : 0
                    let (newOff, overflow) = base.addingReportingOverflow(dataOffset)
                    guard !overflow else { throw Mp4DemuxError.corruptBox("trun data_offset 溢出") }
                    runningOffset = newOff
                    p += 4
                }
                var firstSampleFlags: UInt32?
                if (trunFlags & 0x000004) != 0 {
                    guard p + 4 <= rp.upperBound else {
                        throw Mp4DemuxError.corruptBox("trun first_sample_flags 截断")
                    }
                    firstSampleFlags = readU32(bytes, at: p)
                    p += 4
                }

                var stride = 0
                if (trunFlags & 0x000100) != 0 { stride += 4 }
                if (trunFlags & 0x000200) != 0 { stride += 4 }
                if (trunFlags & 0x000400) != 0 { stride += 4 }
                if (trunFlags & 0x000800) != 0 { stride += 4 }
                if stride > 0 {
                    let available = max(0, rp.upperBound - p)
                    guard sampleCount <= available / stride else {
                        throw Mp4DemuxError.corruptBox("trun 样本数据截断 (count=\(sampleCount), avail=\(available))")
                    }
                }

                for i in 0..<sampleCount {
                    var dur = defDur
                    var sz = defSize
                    var sFlags = (i == 0 && firstSampleFlags != nil) ? firstSampleFlags! : defFlags
                    var ctsOffset: Int64 = 0

                    if (trunFlags & 0x000100) != 0, p + 4 <= rp.upperBound {
                        dur = readU32(bytes, at: p); p += 4
                    }
                    if (trunFlags & 0x000200) != 0, p + 4 <= rp.upperBound {
                        sz = readU32(bytes, at: p); p += 4
                    }
                    if (trunFlags & 0x000400) != 0, p + 4 <= rp.upperBound {
                        sFlags = readU32(bytes, at: p); p += 4
                    }
                    if (trunFlags & 0x000800) != 0, p + 4 <= rp.upperBound {
                        if ver == 1 {
                            ctsOffset = Int64(readI32(bytes, at: p))
                        } else {
                            ctsOffset = Int64(readU32(bytes, at: p))
                        }
                        p += 4
                    }

                    let (pts, ptsOverflow) = dtsCursor.addingReportingOverflow(ctsOffset)
                    guard !ptsOverflow else { throw Mp4DemuxError.corruptBox("样本 PTS 溢出") }
                    specs.append(PendingSampleSpec(
                        trackId: trackId,
                        byteOffsetInMoofSpace: runningOffset,
                        size: sz,
                        dts: dtsCursor,
                        pts: pts,
                        duration: dur,
                        flags: sFlags
                    ))
                    let (nextRun, runOverflow) = runningOffset.addingReportingOverflow(Int64(sz))
                    guard !runOverflow else { throw Mp4DemuxError.corruptBox("样本偏移溢出") }
                    runningOffset = nextRun
                    let (nextDts, dtsOverflow) = dtsCursor.addingReportingOverflow(Int64(dur))
                    guard !dtsOverflow else { throw Mp4DemuxError.corruptBox("样本 DTS 溢出") }
                    dtsCursor = nextDts
                }
            }
            nextDtsByTrack[trackId] = dtsCursor
        }

        return PendingMoof(moofSize: moofBoxSize, bytesAfterMoof: 0, samples: specs)
    }

    private func extractSamples(
        fromMdatPayload payload: Data,
        mdatHeaderSize: Int64,
        moof: PendingMoof
    ) throws -> [Mp4DemuxEvent] {
        let mdatPayloadOffsetFromMoof = moof.moofSize + moof.bytesAfterMoof + mdatHeaderSize
        let payloadBytes = [UInt8](payload)
        var events: [Mp4DemuxEvent] = []
        events.reserveCapacity(moof.samples.count)

        for spec in moof.samples {
            let (localStart, startOverflow) = spec.byteOffsetInMoofSpace.subtractingReportingOverflow(mdatPayloadOffsetFromMoof)
            let (localEnd, endOverflow) = localStart.addingReportingOverflow(Int64(spec.size))
            guard !startOverflow, !endOverflow, localStart >= 0, localEnd <= Int64(payloadBytes.count), spec.size > 0 else {
                // Skip out-of-range sample cleanly if trun had missing default size, else throw on clear corruption.
                if spec.size == 0 { continue }
                throw Mp4DemuxError.corruptBox("样本偏移越界 (start=\(localStart), len=\(spec.size), mdat=\(payloadBytes.count))")
            }
            let sampleData = Data(payloadBytes[Int(localStart)..<Int(localEnd)])
            let isNonSync = (spec.flags & 0x0001_0000) != 0

            if let v = videoTrack, v.trackId == spec.trackId {
                events.append(.videoSample(Mp4MediaSample(
                    trackId: spec.trackId,
                    data: sampleData,
                    dts: spec.dts,
                    pts: spec.pts,
                    duration: spec.duration > 0 ? spec.duration : max(1, v.timescale / 20),
                    timescale: v.timescale,
                    isSync: !isNonSync
                )))
            } else if let a = audioTrack, a.trackId == spec.trackId, a.codec == .aac {
                events.append(.audioSample(Mp4MediaSample(
                    trackId: spec.trackId,
                    data: sampleData,
                    dts: spec.dts,
                    pts: spec.pts,
                    duration: spec.duration > 0 ? spec.duration : 1024,
                    timescale: a.timescale,
                    isSync: true
                )))
            }
        }
        return events
    }

    // MARK: - Box & Integer Readers

    private struct BoxSlice {
        let type: String
        let payloadRange: Range<Int>
    }

    private func parseBoxes(_ bytes: [UInt8], range: Range<Int>) throws -> [BoxSlice] {
        var out: [BoxSlice] = []
        var pos = range.lowerBound
        while pos + 8 <= range.upperBound {
            let sz32 = readU32(bytes, at: pos)
            let type = String(bytes: bytes[(pos + 4)..<(pos + 8)], encoding: .isoLatin1) ?? "????"
            var hdr = 8
            var sz64 = UInt64(sz32)
            if sz32 == 1 {
                guard pos + 16 <= range.upperBound else { break }
                sz64 = readU64(bytes, at: pos + 8)
                hdr = 16
            } else if sz32 == 0 {
                sz64 = UInt64(range.upperBound - pos)
            }
            guard sz64 >= UInt64(hdr) else {
                throw Mp4DemuxError.corruptBox("子 Box \(type) 长度非法")
            }
            let end = min(pos + Int(min(sz64, UInt64(range.upperBound - pos))), range.upperBound)
            out.append(BoxSlice(type: type, payloadRange: (pos + hdr)..<end))
            pos = end
        }
        return out
    }

    private func readU16(_ b: [UInt8], at i: Int) -> UInt16 {
        (UInt16(b[i]) << 8) | UInt16(b[i + 1])
    }

    private func readU32(_ b: [UInt8], at i: Int) -> UInt32 {
        (UInt32(b[i]) << 24) | (UInt32(b[i + 1]) << 16) | (UInt32(b[i + 2]) << 8) | UInt32(b[i + 3])
    }

    private func readI32(_ b: [UInt8], at i: Int) -> Int32 {
        Int32(bitPattern: readU32(b, at: i))
    }

    private func readU64(_ b: [UInt8], at i: Int) -> UInt64 {
        (UInt64(readU32(b, at: i)) << 32) | UInt64(readU32(b, at: i + 4))
    }
}
