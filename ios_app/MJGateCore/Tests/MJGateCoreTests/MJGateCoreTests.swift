import XCTest
#if canImport(CoreMedia) && canImport(CoreAudio)
import CoreAudio
import CoreMedia
#endif
@testable import MJGateCore

final class MJGateCoreTests: XCTestCase {

    // MARK: - KAT 1: Cmd (0x01)

    func testKat1CmdFrameByteExact() throws {
        let key = try GateCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        let nonce = try GateCrypto.hexToBytes("a1b2c3d4e5f60718293a4b5c")
        let plaintext = Data(#"{"cmd":"relay_trigger","args":{"ch":1}}"#.utf8)
        XCTAssertEqual(plaintext.count, 39)

        let frame = try GateCrypto.sealFrame(
            key: key,
            dirFlags: GateCrypto.dirClientCmd,
            slotId: 1,
            counter: 42,
            nonce: nonce,
            plaintext: plaintext
        )
        XCTAssertEqual(frame.count, 75)
        XCTAssertEqual(
            GateCrypto.bytesToHex(frame),
            "010101002a000000a1b2c3d4e5f60718293a4b5c3d95c3ccd2b4fe439009ccd82747510214c881876382d8bdfb5bd0e971c9879c9faba5ee19ff302ea8cbd983af923a3590b12855c9248b"
        )
        XCTAssertEqual(
            Base64Codec.encode(frame),
            "AQEBACoAAAChssPU5fYHGCk6S1w9lcPM0rT+Q5AJzNgnR1ECFMiBh2OC2L37W9DpccmHnJ+rpe4Z/zAuqMvZg6+SOjWQsShVySSL"
        )
    }

    // MARK: - KAT 2: CmdResp (0x02)

    func testKat2CmdRespFrameByteExact() throws {
        let key = try GateCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        let reqNonce = try GateCrypto.hexToBytes("a1b2c3d4e5f60718293a4b5c")
        let respNonce = try GateCrypto.makeResponseNonce(from: reqNonce)
        XCTAssertEqual(GateCrypto.bytesToHex(respNonce), "a1b2c3d4e5f60718293a4ba3")

        let expectedFrame = try GateCrypto.hexToBytes(
            "010201002a000000a1b2c3d4e5f60718293a4ba3e95d2cd0f3bc0bf6dd9dacf19df5472953948f2cb81e99a6861448067248aaeb7ec3"
        )
        let plaintext = Data(#"{"ok":true,"ch":1}"#.utf8)
        let sealed = try GateCrypto.sealFrame(
            key: key,
            dirFlags: GateCrypto.dirEspResp,
            slotId: 1,
            counter: 42,
            nonce: respNonce,
            plaintext: plaintext
        )
        XCTAssertEqual(sealed, expectedFrame)
        XCTAssertEqual(
            Base64Codec.encode(sealed),
            "AQIBACoAAAChssPU5fYHGCk6S6PpXSzQ87wL9t2drPGd9UcpU5SPLLgemaaGFEgGckiq637D"
        )

        let opened = try GateCrypto.openVerifiedResponse(
            key: key,
            frame: expectedFrame,
            expectedDirFlags: GateCrypto.dirEspResp,
            expectedSlotId: 1,
            expectedCounter: 42,
            requestNonce: reqNonce
        )
        XCTAssertEqual(opened, #"{"ok":true,"ch":1}"#)
    }

    // MARK: - KAT 3: PairBind (0x03)

    func testKat3PairBindFrameByteExact() throws {
        let nonce = try GateCrypto.hexToBytes("102132435465768798a9bacb")
        let pairKey = try GateCrypto.derivePairKey(setupPin: "48291736", nonce: nonce)
        XCTAssertEqual(GateCrypto.bytesToHex(pairKey), "349c9d70ebfa80000c2f90d76aa4f414")

        let plaintext = Data(#"{"cmd":"pair_bind","args":{"name":"OwnerPhone"}}"#.utf8)
        let frame = try GateCrypto.sealFrame(
            key: pairKey,
            dirFlags: GateCrypto.dirPairBind,
            slotId: 0,
            counter: 1,
            nonce: nonce,
            plaintext: plaintext
        )
        XCTAssertEqual(frame.count, 84)
        XCTAssertEqual(
            GateCrypto.bytesToHex(frame),
            "0103000001000000102132435465768798a9bacbab0a6f3546db5b14e782f62338b81a78123c6b583e9267c58933984a99c1458c4587b6ff190935fe8224ecc754567daa27230743111a3d7cbaf56d31de95b1d0"
        )
        XCTAssertEqual(
            Base64Codec.encode(frame),
            "AQMAAAEAAAAQITJDVGV2h5ipusurCm81RttbFOeC9iM4uBp4EjxrWD6SZ8WJM5hKmcFFjEWHtv8ZCTX+giTsx1RWfaonIwdDERo9fLr1bTHelbHQ"
        )
    }

    // MARK: - KAT 4: BLE MTU=23 Chunking

    func testKat4BleChunkingAndReassembly() throws {
        let payload = Data(0x00...0x2C)
        XCTAssertEqual(payload.count, 45)
        let chunks = BleChunker.chunk(payload, mtu: 23)
        XCTAssertEqual(chunks.count, 3)
        XCTAssertEqual(GateCrypto.bytesToHex(chunks[0]), "010011000102030405060708090a0b0c0d0e0f10")
        XCTAssertEqual(GateCrypto.bytesToHex(chunks[1]), "0001111112131415161718191a1b1c1d1e1f2021")
        XCTAssertEqual(GateCrypto.bytesToHex(chunks[2]), "02020b22232425262728292a2b2c")

        let reassembler = BleChunker.Reassembler()
        XCTAssertNil(reassembler.feed(chunks[0]))
        XCTAssertNil(reassembler.feed(chunks[1]))
        XCTAssertEqual(reassembler.feed(chunks[2]), payload)
    }

    // MARK: - PBKDF2 & .mjgbak BackupCrypto

    func testPbkdf2RfcVectors() throws {
        let dk1 = try BackupCrypto.pbkdf2HmacSha256(password: "password", salt: Data("salt".utf8), iterations: 1, dkLen: 32)
        XCTAssertEqual(
            GateCrypto.bytesToHex(dk1),
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b"
        )
        let dk2 = try BackupCrypto.pbkdf2HmacSha256(password: "password", salt: Data("salt".utf8), iterations: 2, dkLen: 32)
        XCTAssertEqual(
            GateCrypto.bytesToHex(dk2),
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43"
        )
    }

    func testBackupEnvelopeRoundTripAndTamperRejection() throws {
        let sample = GateDeviceProfile(
            id: "844693E6F7E0_0",
            displayName: "测试门控",
            deviceId: "844693E6F7E0",
            slotId: 0,
            role: .admin,
            keyB64: Base64Codec.encode(Data(repeating: 0xAB, count: 16)),
            lastSentCounter: 123456,
            staticIp: "192.168.1.50",
            ch1Style: .dark,
            homeWifis: [HomeWifiEntry(ssid: "HomeWiFi", bssid: "AA:BB:CC:DD:EE:FF")]
        )
        let plain = try BackupPayload(activeDeviceId: sample.id, devices: [sample], exportedAtMs: 1_735_000_000_000).encodePlaintextJson()
        let enc = try BackupCrypto.encryptBackup(plaintextJson: plain, password: "StrongPassword123", iterations: 1_000)

        let dec = try BackupCrypto.decryptBackup(envelopeJson: enc, password: "StrongPassword123")
        let restored = try BackupPayload.decodePlaintextJson(dec)
        XCTAssertEqual(restored.activeDeviceId, sample.id)
        XCTAssertEqual(restored.devices.first, sample)

        XCTAssertThrowsError(try BackupCrypto.decryptBackup(envelopeJson: enc, password: "WrongPassword"))

        var obj = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(enc.utf8)) as? [String: Any])
        var ct = Array(try Base64Codec.decode(try XCTUnwrap(obj["ct"] as? String)))
        ct[0] ^= 0xFF
        obj["ct"] = Base64Codec.encode(Data(ct))
        let tampered = String(data: try JSONSerialization.data(withJSONObject: obj), encoding: .utf8)!
        XCTAssertThrowsError(try BackupCrypto.decryptBackup(envelopeJson: tampered, password: "StrongPassword123"))
    }

    // MARK: - ShareToken (MJG1:) Full & Legacy Minimal

    func testShareTokenFullAndLegacyMinimal() throws {
        let keyB64 = Base64Codec.encode(Data(0..<16))
        let full = ShareToken(
            deviceId: "844693E6F7E0",
            slotId: 3,
            role: .user,
            name: "FamilyPhone",
            keyB64: keyB64,
            ip: "192.168.1.50",
            host: "mjgate.local",
            apSsid: "MJGate-F7E0",
            apPass: "12345678",
            displayName: "南门",
            ch1Label: "主门",
            ch2Label: "边门",
            ch1Icon: "gate_iron",
            ch2Icon: "garage",
            ch1Style: .dark,
            ch2Style: .white,
            ch1Mode: .inching,
            ch2Mode: .countdown,
            ch1InchingMs: 600,
            ch2InchingMs: 500,
            remoteUrl: "https://gate.example.com",
            remoteHeaderName: "X-Custom-Key",
            remoteHeaderValue: "secret-val",
            cfAccessClientId: "cf-id",
            cfAccessClientSecret: "cf-sec",
            gateLat: 31.230416,
            gateLng: 121.473701,
            geofenceRadiusM: 450,
            camLanUrl: "http://192.168.1.250:1984",
            camRemoteUrl: "https://cam.example.com",
            camStreamSd: "sd",
            camStreamHd: "hd",
            camHeaderName: "X-Cam-Key",
            camHeaderValue: "cam-sec",
            camReuseGateAuth: false,
            camBasicUser: "viewer",
            camBasicPass: "pass",
            homeWifis: [HomeWifiEntry(ssid: "MyHome", bssid: "11:22:33:44:55:66")],
            updateUrl: "https://github.com/Chuacx1314/MJGate"
        )
        let encoded = try full.encode()
        XCTAssertTrue(encoded.hasPrefix("MJG1:"))
        let decoded = try ShareToken.decode(encoded)
        XCTAssertEqual(decoded.deviceId, "844693E6F7E0")
        XCTAssertEqual(decoded.slotId, 3)
        XCTAssertEqual(decoded.role, .user)
        XCTAssertEqual(decoded.ch1Style, .dark)
        XCTAssertNil(decoded.ch2Style) // WHITE omitted per spec
        XCTAssertEqual(decoded.remoteHeaderName, "X-Custom-Key")
        XCTAssertFalse(decoded.camReuseGateAuth)
        XCTAssertEqual(decoded.homeWifis?.first?.bssid, "11:22:33:44:55:66")

        let legacyJson = Data(#"{"v":1,"id":"844693e6f7e0","s":1,"r":"U","n":"Legacy","k":"\#(keyB64)"}"#.utf8)
        let legacyDecoded = try ShareToken.decode("MJG1:" + Base64Codec.encodeURLNoPad(legacyJson))
        XCTAssertEqual(legacyDecoded.toDeviceProfile().displayName, "MJGate")
        XCTAssertEqual(legacyDecoded.toDeviceProfile().ch1Style, .white)
    }

    // MARK: - ReverseShare (MJGR1:) & BLE Share

    func testReverseSharePushAckAndBadSid() throws {
        let session = ReverseSharePayload.createSession(port: 49152, candidateIps: ["127.0.0.1", "10.0.0.5", "192.168.1.9"])
        XCTAssertEqual(session.ips.first, "192.168.1.9")
        let qr = try session.encode()
        let parsed = try ReverseSharePayload.decode(qr)
        XCTAssertEqual(parsed, session)

        let fakeTok = "MJG1:testpayload"
        let nonce = GateCrypto.randomBytes(count: 12)
        let push = try ReverseSharePayload.sealPushFrame(session: parsed, shareToken: fakeTok, nonce: nonce)
        let opened = try ReverseSharePayload.openPushFrame(session: session, frame: push)
        XCTAssertEqual(opened.shareToken, fakeTok)
        XCTAssertEqual(opened.reqNonce, nonce)

        let ack = try ReverseSharePayload.sealAckFrame(session: session, reqNonce: opened.reqNonce)
        XCTAssertTrue(try ReverseSharePayload.verifyAckFrame(session: parsed, ackFrame: ack, reqNonce: nonce))

        let wrongSession = ReverseSharePayload.createSession(port: 49152, candidateIps: ["192.168.1.9"])
        XCTAssertThrowsError(try ReverseSharePayload.openPushFrame(session: wrongSession, frame: push))
    }

    func testBleSharePinExchangeAndMarkers() throws {
        let pin = BleShareProtocol.generateSessionPin()
        XCTAssertEqual(pin.count, 6)
        let nonce = BleShareProtocol.generateNonce()
        let pkt = try BleShareProtocol.buildNoncePacket(nonce)
        XCTAssertEqual(try BleShareProtocol.parseNoncePacket(pkt), nonce)

        let req = try BleShareProtocol.sealPullRequest(pin: pin, sessionNonce: nonce)
        XCTAssertTrue(BleShareProtocol.verifyPullRequest(pin: pin, expectedNonce: nonce, reqFrame: req))
        XCTAssertFalse(BleShareProtocol.verifyPullRequest(pin: "000000", expectedNonce: nonce, reqFrame: req))

        let resp = try BleShareProtocol.sealTokenResponse(pin: pin, reqNonce: nonce, shareToken: "MJG1:abc")
        XCTAssertEqual(try BleShareProtocol.openVerifiedTokenResponse(pin: pin, reqNonce: nonce, respFrame: resp), "MJG1:abc")
        XCTAssertEqual(Array(BleShareProtocol.makeAuthFailedMarker(remainingAttempts: 3)), [0xFE, 0x03])
        XCTAssertEqual(Array(BleShareProtocol.makeLockedMarker()), [0xFD, 0x00])
    }

    // MARK: - Dispatch, RBAC (v1.0.11), Dirty Checkers, Feedback, Evaluators

    func testLinkDispatchPlannerPriorityAndGrace() {
        let ble = ProbedLink(link: .ble, state: .ready, latencyMs: 1900, timestampMs: 100)
        let remote = ProbedLink(link: .remote, state: .ready, latencyMs: 280, timestampMs: 100)
        let lan = ProbedLink(link: .lan, state: .ready, latencyMs: 42, timestampMs: 100)
        let sorted = LinkDispatchPlanner.sortReadyLinks([ble, remote, lan], preferHttp: true)
        XCTAssertEqual(sorted.map(\.link), [.lan, .remote, .ble])

        XCTAssertTrue(LinkDispatchPlanner.shouldWaitForHttpGrace(winner: ble, pendingLinks: [.lan]))
        XCTAssertFalse(LinkDispatchPlanner.shouldWaitForHttpGrace(winner: ble, pendingLinks: []))
        XCTAssertFalse(LinkDispatchPlanner.shouldWaitForHttpGrace(winner: lan, pendingLinks: [.remote]))
    }

    func testRbacAndV1011StatusParsing() throws {
        XCTAssertTrue(RbacGuard.isAdminCommand("key_reset_counts"))
        XCTAssertTrue(RbacGuard.isAdminCommand("led_demo"))
        XCTAssertThrowsError(try RbacGuard.requireAdmin(role: .user, cmd: "key_reset_counts"))
        XCTAssertNoThrow(try RbacGuard.requireAdmin(role: .admin, cmd: "key_reset_counts"))
        XCTAssertNoThrow(try RbacGuard.requireAdmin(role: .user, cmd: "relay_trigger"))

        let status = GateCommandCodec.parseStatus([
            "fw": "1.0.11",
            "proto": 1,
            "uptime_s": 99,
            "ch1": false,
            "ch2": true,
            "ble_tx_dbm": 9
        ])
        XCTAssertEqual(status.fw, "1.0.11")
        XCTAssertEqual(status.bleTxDbm, 9)
    }

    func testDirtyCheckersProtectUnsyncedAndEmptyPasswords() {
        let profile = GateDeviceProfile(id: "A_0", deviceId: "844693E6F7E0", slotId: 0, role: .admin, keyB64: Base64Codec.encode(Data(repeating: 1, count: 16)))
        let initForm = NetworkFormState()
        var cur = NetworkFormState()
        cur.wifiSsid = "NewWifi"
        let diffUnsynced = NetworkDirtyChecker.compute(initialProfile: profile, loadedNet: nil, loadedMqtt: nil, initialFormSnapshot: initForm, current: cur)
        XCTAssertTrue(diffUnsynced.deviceAttemptedWhileUnsynced)
        XCTAssertFalse(diffUnsynced.netDeviceChanged)

        let loadedNet = NetConfigModel(wifiEnabled: true, staSsid: "Home", staIp: "192.168.1.5", useStaticIp: false, staticIp: "", staticGw: "", staticMask: "255.255.255.0", staticDns: "", apSsid: "MJGate-F7E0", apAlwaysOn: false, apOfflineDelaySec: 60, mdnsHost: "mjgate.local", bleName: "")
        let loadedMqtt = MqttConfigModel(enabled: false, connected: false, host: "", port: 1883, user: "", topicPrefix: "mjgate")
        var sameForm = NetworkFormState()
        sameForm.wifiSsid = "Home"
        sameForm.apSsid = "MJGate-F7E0"
        sameForm.mask = "255.255.255.0"
        sameForm.wifiPass = ""
        let diffEmptyPw = NetworkDirtyChecker.compute(initialProfile: profile, loadedNet: loadedNet, loadedMqtt: loadedMqtt, initialFormSnapshot: sameForm, current: sameForm)
        XCTAssertFalse(diffEmptyPw.netDeviceChanged)

        let relayDiff = RelayDirtyChecker.compute(
            loadedConfig: nil,
            loadedIcons: ("gate_double", "gate_single"),
            loadedStyles: (.white, .white),
            initialFormChannels: [],
            initialFormLinkage: LinkageConfig(enabled: false, triggerCh: 1, targetCh: 2, delayMs: 1500, targetOffSec: 30),
            currentChannels: [],
            currentLinkage: LinkageConfig(enabled: false, triggerCh: 1, targetCh: 2, delayMs: 1500, targetOffSec: 30),
            currentIcons: ("garage", "gate_single"),
            currentStyles: (.white, .white)
        )
        XCTAssertTrue(relayDiff.iconChanged)
        XCTAssertFalse(relayDiff.deviceAttemptedWhileUnsynced)
    }

    func testFeedbackContrastOtaGeoUpdateAndShortcutAuth() throws {
        XCTAssertGreaterThan(GateFeedbackPalette.contrastRatio(fg: GateFeedbackPalette.success.iconHex, bg: GateFeedbackPalette.success.bgHex), 9.0)
        XCTAssertEqual(OtaPollEvaluator.evaluate(OtaStatusModel(fw: "1.0.11", part: "ota_0", pendingVerify: false, state: "DOWNLOAD", progress: 45, err: "")).action, .continue)
        XCTAssertEqual(OtaPollEvaluator.evaluate(OtaStatusModel(fw: "1.0.11", part: "ota_0", pendingVerify: false, state: "FAIL", progress: 45, err: "bad sha")).action, .failed)
        XCTAssertTrue(OtaPollEvaluator.shouldTreatDisconnectAsReboot(lastProgress: 82))

        let far = GeoMath.evaluateZone(phoneLat: 31.25, phoneLng: 121.49, accuracyM: 20, ageMs: 1000, gateLat: 31.23, gateLng: 121.47, radiusM: 300)
        XCTAssertEqual(far.zone, .far)
        let near = GeoMath.evaluateZone(phoneLat: 31.2301, phoneLng: 121.4701, accuracyM: 20, ageMs: 1000, gateLat: 31.23, gateLng: 121.47, radiusM: 300)
        XCTAssertEqual(near.zone, .near)

        XCTAssertEqual(AppUpdateParser.normalizeCheckUrl("https://github.com/Chuacx1314/MJGate"), "https://api.github.com/repos/Chuacx1314/MJGate/releases/latest")
        XCTAssertFalse(AppUpdateParser.isSameOrigin("https://api.github.com/repos/Chuacx1314/MJGate", "https://gate.example.com"))
        let ghJson = #"{"tag_name":"ios-v1.1.0","body":"SHA256: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","assets":[{"name":"MJGate-android.apk","browser_download_url":"https://example.com/a.apk"},{"name":"MJGate-unsigned.ipa","browser_download_url":"https://example.com/a.ipa"}]}"#
        let rel = try AppUpdateParser.parseReleaseJson(sourceUrl: "https://api.github.com/repos/Chuacx1314/MJGate/releases/latest", body: ghJson)
        XCTAssertEqual(rel.versionName, "1.1.0")
        XCTAssertTrue(rel.downloadUrl.hasSuffix(".ipa"))
        XCTAssertTrue(AppUpdateParser.compareSemVer("1.1.0", "1.0.0") > 0)

        XCTAssertTrue(CameraHandoffMatcher.canReuse(ticket: CameraHandoffTicket(deviceId: "844693E6F7E0", streamName: "sd", createdAtMs: 1000), deviceId: "844693e6f7e0", streamName: "sd", nowMs: 4999))
        XCTAssertFalse(CameraHandoffMatcher.canReuse(ticket: CameraHandoffTicket(deviceId: "844693E6F7E0", streamName: "sd", createdAtMs: 1000), deviceId: "844693E6F7E0", streamName: "sd", nowMs: 5001))

        XCTAssertFalse(ShortcutAuth.isAuthorized(configuredToken: "", providedToken: ""))
        let tok = ShortcutAuth.generateToken()
        XCTAssertTrue(ShortcutAuth.isAuthorized(configuredToken: tok, providedToken: tok))
        let req = ShortcutAuth.parseTriggerURL(URL(string: "mjgate://trigger?ch=2&dev=844693E6F7E0&t=\(tok)")!)
        XCTAssertEqual(req?.channel, 2)
        XCTAssertEqual(req?.token, tok)

        XCTAssertEqual(GateCrypto.computeNextCounter(lastSentCounter: 10, nowEpochSec: 1_700_000_000), 1_700_000_000)
        XCTAssertEqual(GateCrypto.computeNextCounter(lastSentCounter: 1_700_000_050, nowEpochSec: 1_700_000_000), 1_700_000_051)
    }

    // MARK: - M2 Codecs, Validators & Multi-Release Update Parsing

    func testM2CommandCodecsAndValidators() throws {
        let relayJson: [String: Any] = [
            "channels": [
                ["ch": 1, "label": "主门", "mode": "LATCH", "inching_ms": 600, "cooldown_ms": 500, "max_on_sec": 120, "interlock_dead_ms": 300, "countdown_sec": 90, "power_policy": "RESTORE"],
                ["ch": 2, "label": "侧门", "mode": "COUNTDOWN", "inching_ms": 500, "cooldown_ms": 800, "max_on_sec": 0, "interlock_dead_ms": 250, "countdown_sec": 45, "power_policy": "FORCE_OFF"]
            ],
            "linkage": ["enabled": true, "trigger_ch": 1, "target_ch": 2, "delay_ms": 1200, "target_off_sec": 20]
        ]
        let parsedRelay = try GateCommandCodec.parseRelayConfig(relayJson)
        XCTAssertEqual(parsedRelay.channels.count, 2)
        XCTAssertEqual(parsedRelay.channels[0].mode, .latch)
        XCTAssertEqual(parsedRelay.channels[0].powerPolicy, .restore)
        XCTAssertTrue(parsedRelay.linkage.enabled)
        let args = GateCommandCodec.buildRelayChannelArgs(parsedRelay.channels[0], includeLinkage: true, linkage: parsedRelay.linkage)
        XCTAssertEqual(args["mode"] as? String, "LATCH")
        XCTAssertNotNil(args["linkage"])

        let net = GateCommandCodec.parseNetConfig([
            "wifi_enabled": true, "sta_ssid": "Home", "sta_ip": "192.168.1.20",
            "use_static_ip": true, "static_ip": "192.168.1.20", "static_gw": "192.168.1.1",
            "static_mask": "255.255.255.0", "static_dns": "192.168.1.1", "ap_ssid": "MJGate-F7E0",
            "ap_always_on": false, "ap_offline_delay_sec": 60, "mdns_host": "mjgate", "ble_name": "NorthGate"
        ])
        XCTAssertEqual(net.bleName, "NorthGate")
        XCTAssertTrue(net.useStaticIp)

        let logs = GateCommandCodec.parseAuditLogs([
            "logs": [["seq": 10, "uptime_s": 55, "src": "BLE", "ch": 1, "slot_id": 2, "actor": "iPad", "action": "OPEN", "detail": "ok"]],
            "has_more": true,
            "next_before_seq": 9
        ])
        XCTAssertEqual(logs.entries.count, 1)
        XCTAssertTrue(logs.hasMore)
        XCTAssertEqual(logs.nextBeforeSeq, 9)

        let issued = try GateCommandCodec.parseIssuedKey(["slot_id": 4, "role": "USER", "name": "Guest", "key_b64": "AAAAAAAAAAAAAAAAAAAAAA=="])
        XCTAssertEqual(issued.slotId, 4)
        XCTAssertEqual(issued.role, .user)

        XCTAssertNil(BleNameValidator.validate(""))
        XCTAssertNil(BleNameValidator.validate("MJGate-Test123"))
        XCTAssertNotNil(BleNameValidator.validate("这是一个超过二十三个字节的蓝牙广播名称"))
        XCTAssertNotNil(BleNameValidator.validate("bad\nname"))

        XCTAssertNotNil(RelayConfigValidator.validate(LinkageConfig(enabled: true, triggerCh: 1, targetCh: 1, delayMs: 500, targetOffSec: 10)))
        XCTAssertNil(RelayConfigValidator.validate(LinkageConfig(enabled: true, triggerCh: 1, targetCh: 2, delayMs: 500, targetOffSec: 10)))
    }

    func testAppUpdateParserSelectsHighestIosRelease() throws {
        let listUrl = AppUpdateParser.normalizeReleasesListUrl("https://github.com/Chuacx1314/MJGate")
        XCTAssertEqual(listUrl, "https://api.github.com/repos/Chuacx1314/MJGate/releases?per_page=15")

        let payload = #"""
        [
          {"tag_name":"v2.3.5","draft":false,"body":"android","assets":[{"name":"MJGate-v2.3.5.apk","browser_download_url":"https://example.com/a.apk"}]},
          {"tag_name":"ios-v1.0.0","draft":false,"body":"first","assets":[{"name":"MJGate-iOS-1.0.0-unsigned.ipa","browser_download_url":"https://example.com/1.0.0.ipa"}]},
          {"tag_name":"ios-v1.2.0","draft":false,"body":"SHA-256: bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","assets":[{"name":"MJGate-iOS-1.2.0-unsigned.ipa","browser_download_url":"https://example.com/1.2.0.ipa"}]},
          {"tag_name":"ios-v2.0.0","draft":true,"body":"draft","assets":[{"name":"MJGate-iOS-2.0.0-unsigned.ipa","browser_download_url":"https://example.com/2.0.0.ipa"}]}
        ]
        """#
        let picked = try AppUpdateParser.parseReleasesArray(sourceUrl: listUrl, body: payload)
        XCTAssertEqual(picked.versionName, "1.2.0")
        XCTAssertTrue(picked.isIpaAsset)
        XCTAssertTrue(picked.downloadUrl.hasSuffix("1.2.0.ipa"))
        XCTAssertEqual(picked.sha256, String(repeating: "b", count: 64))
        XCTAssertTrue(AppUpdateParser.isNewerThan(picked, currentVersion: "1.0.0"))
        XCTAssertFalse(AppUpdateParser.isNewerThan(picked, currentVersion: "1.2.0"))
    }

    // MARK: - M3 Camera Models, Safe Streams Parser & ZoomMath

    func testM3CameraModelsAndSafety() throws {
        XCTAssertEqual(Go2RtcUrlBuilder.cleanBaseUrl("192.168.0.250:1984/", defaultScheme: "http"), "http://192.168.0.250:1984")
        XCTAssertEqual(Go2RtcUrlBuilder.cleanBaseUrl("cam.example.com/", defaultScheme: "https"), "https://cam.example.com")
        XCTAssertEqual(Go2RtcUrlBuilder.buildFrameUrl(baseUrl: "http://192.168.0.250:1984/", streamName: "cw500 sub"), "http://192.168.0.250:1984/api/frame.jpeg?src=cw500%20sub")
        XCTAssertEqual(Go2RtcUrlBuilder.buildMp4StreamUrl(baseUrl: "https://cam.example.com", streamName: "a&b"), "https://cam.example.com/api/stream.mp4?src=a%26b")

        let profReuse = GateDeviceProfile(
            id: "D_0", deviceId: "844693E6F7E0", slotId: 0, role: .admin,
            keyB64: Base64Codec.encode(Data(repeating: 2, count: 16)),
            remoteUrl: "https://gate.example.com",
            remoteHeaderName: "X-Gate-Key",
            remoteHeaderValue: "gate-tok",
            cfAccessClientId: "cf-id",
            cfAccessClientSecret: "cf-sec",
            camReuseGateAuth: true,
            camBasicUser: "camuser",
            camBasicPass: "campass"
        )
        let remHdrs = Go2RtcUrlBuilder.buildHeaders(profile: profReuse, isRemote: true)
        XCTAssertEqual(remHdrs["X-Gate-Key"], "gate-tok")
        XCTAssertEqual(remHdrs["CF-Access-Client-Id"], "cf-id")
        XCTAssertTrue(remHdrs["Authorization"]?.hasPrefix("Basic ") == true)

        var profCustom = profReuse
        profCustom.camReuseGateAuth = false
        profCustom.camHeaderName = "X-Cam-Token"
        profCustom.camHeaderValue = "cam-only"
        let customHdrs = Go2RtcUrlBuilder.buildHeaders(profile: profCustom, isRemote: true)
        // Remote HTTPS ALWAYS keeps Cloudflare WAF X-Gate-Key + CF-Access-* alongside X-Cam-Token!
        XCTAssertEqual(customHdrs["X-Gate-Key"], "gate-tok")
        XCTAssertEqual(customHdrs["CF-Access-Client-Id"], "cf-id")
        XCTAssertEqual(customHdrs["X-Cam-Token"], "cam-only")

        var profFallback = profReuse
        profFallback.camReuseGateAuth = false
        profFallback.camHeaderName = "X-Cam-Token"
        profFallback.camHeaderValue = ""
        let lanFallbackHdrs = Go2RtcUrlBuilder.buildHeaders(profile: profFallback, isRemote: false, fallbackCamToken: "admin-tok")
        XCTAssertNil(lanFallbackHdrs["X-Gate-Key"])
        XCTAssertEqual(lanFallbackHdrs["X-Cam-Token"], "admin-tok")
        let remFallbackHdrs = Go2RtcUrlBuilder.buildHeaders(profile: profFallback, isRemote: true, fallbackCamToken: "admin-tok")
        XCTAssertEqual(remFallbackHdrs["X-Gate-Key"], "gate-tok")
        XCTAssertEqual(remFallbackHdrs["X-Cam-Token"], "admin-tok")

        // Ensure RTSP credentials inside producers[].url are NEVER returned.
        let streamsJson = Data(#"{"cw500":{"producers":[{"url":"rtsp://admin:SUPERSECRET@192.168.0.10:554/stream"}]},"cw500_sub":{"producers":[]}}"#.utf8)
        let names = try Go2RtcStreamsParser.parseTopLevelStreamNames(jsonData: streamsJson)
        XCTAssertEqual(names, ["cw500", "cw500_sub"])
        XCTAssertFalse(names.joined().contains("SUPERSECRET"))

        let key = SnapshotCacheKey.key(deviceId: "844693E6F7E0", streamName: "cw500_sub")
        XCTAssertEqual(key.count, 24)
        XCTAssertTrue(key.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) })
        XCTAssertFalse(key.contains("cw500"))

        XCTAssertEqual(ZoomMath.clampScale(0.5, minScale: 1, maxScale: 4), 1)
        XCTAssertEqual(ZoomMath.clampScale(9.0, minScale: 1, maxScale: 4), 4)
        XCTAssertEqual(ZoomMath.clampTranslation(offset: 100, contentSize: 400, viewSize: 400), 0)
        XCTAssertEqual(ZoomMath.clampTranslation(offset: 300, contentSize: 800, viewSize: 400), 200)
        let fit = ZoomMath.computeFitDimensions(videoW: 0, videoH: 0, viewW: 1600, viewH: 1000)
        XCTAssertEqual(fit.width, 1600, accuracy: 0.1)
        XCTAssertEqual(fit.height, 900, accuracy: 0.1)
    }

    // MARK: - M3.1 Native Streaming fMP4 Demuxer (real cw500_sub fixture + CoreMedia validation)

    func testRealCw500SubDemuxerAndChunkInvariance() throws {
        // Real sanitized ftyp+moov (1207B) and moof headers from go2rtc v1.11.0 cw500_sub (zero secrets/IPs).
        let initSeg = Data(base64Encoded: "AAAAHGZ0eXBpc281AAACAGlzbzVpc282bXA0MQAABJttb292AAAAbG12aGQAAAAAAAAAAAAAAAAAAAPoAAAAAAABAAABAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/////AAACNHRyYWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAFAAAAAtAAAAAAAdBtZGlhAAAAIG1kaGQAAAAAAAAAAAAAAAAAAV+QAAAAAFXEAAAAAAAtaGRscgAAAAAAAAAAdmlkZQAAAAAAAAAAAAAAAFZpZGVvSGFuZGxlcgAAAAF7bWluZgAAABR2bWhkAAAAAQAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAABO3N0YmwAAADvc3RzZAAAAAAAAAABAAAA32hldjEAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAFAALQAEgAAABIAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAY//8AAAB5aHZjQwEBYAAAAAAAAAAAAAAAAAAAAAAAAAMDIAABABhAAQwB//8BYAAAAwAAAwAAAwAAAwBdrAkhAAEAKUIBAQFgAAADAAADAAADAAADAF2gAoCALRY2uSTJrljAIAAAfSAACcaBIgABAApEAeB2ho0DDGZAAAAAEHBhc3AAAAABAAAAAQAAABBzdHRzAAAAAAAAAAAAAAAQc3RzYwAAAAAAAAAAAAAAFHN0c3oAAAAAAAAAAAAAAAAAAAAQc3RjbwAAAAAAAAAAAAABq3RyYWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAQEAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAUdtZGlhAAAAIG1kaGQAAAAAAAAAAAAAAAAAALuAAAAAAFXEAAAAAAAtaGRscgAAAAAAAAAAc291bgAAAAAAAAAAAAAAAFNvdW5kSGFuZGxlcgAAAADybWluZgAAABBzbWhkAAAAAAAAAAAAAAAkZGluZgAAABxkcmVmAAAAAAAAAAEAAAAMdXJsIAAAAAEAAAC2c3RibAAAAGpzdHNkAAAAAAAAAAEAAABabXA0YQAAAAAAAAABAAAAAAAAAAAAAgAQAAAAALuAAAAAAAA2ZXNkcwAAAAADgICAJQAAAASAgIAXQBUAAAAAAAAAAAAAAAWAgIAFEZBW5QAGgICAAQIAAAAQc3R0cwAAAAAAAAAAAAAAEHN0c2MAAAAAAAAAAAAAABRzdHN6AAAAAAAAAAAAAAAAAAAAEHN0Y28AAAAAAAAAAAAAAEhtdmV4AAAAIHRyZXgAAAAAAAAAAQAAAAEAAAAAAAAAAAAAAAAAAAAgdHJleAAAAAAAAAACAAAAAQAAAAAAAAAAAAAAAA==")!
        let moof1 = Data(base64Encoded: "AAAAZG1vb2YAAAAQbWZoZAAAAAAAAAABAAAATHRyYWYAAAAcdGZoZAACADgAAAABAAAAWwADKWsCAAAAAAAAFHRmZHQBAAAAAAAAAAAAAAAAAAAUdHJ1bgAAAAEAAAABAAAAbA==")!
        let moof2 = Data(base64Encoded: "AAAAZG1vb2YAAAAQbWZoZAAAAAAAAAACAAAATHRyYWYAAAAcdGZoZAACADgAAAABAAAROQAAEucBAQAAAAAAFHRmZHQBAAAAAAAAAAAAAFsAAAAUdHJ1bgAAAAEAAAABAAAAbA==")!
        let moof4 = Data(base64Encoded: "AAAAZG1vb2YAAAAQbWZoZAAAAAAAAAAEAAAATHRyYWYAAAAcdGZoZAACADgAAAACAAAEAAAAAU8CAAAAAAAAFHRmZHQBAAAAAAAAAAAAAAAAAAAUdHJ1bgAAAAEAAAABAAAAbA==")!

        func makeMdat(_ payload: Data) -> Data {
            var d = Data()
            var sz = UInt32(payload.count + 8).bigEndian
            withUnsafeBytes(of: &sz) { d.append(contentsOf: $0) }
            d.append(contentsOf: Array("mdat".utf8))
            d.append(payload)
            return d
        }

        // First video mdat payload matches tfhd def_sz=207211; second=4839; audio=335.
        var stream = Data()
        stream.append(initSeg)
        stream.append(moof1)
        stream.append(makeMdat(Data(repeating: 0xAA, count: 207_211)))
        stream.append(moof2)
        stream.append(makeMdat(Data(repeating: 0xBB, count: 4_839)))
        stream.append(moof4)
        stream.append(makeMdat(Data(repeating: 0xCC, count: 335)))

        let demuxFull = FragmentedMp4Demuxer()
        let evFull = try demuxFull.append(stream)
        XCTAssertEqual(evFull.count, 4)

        guard case .initSegment(let info) = evFull[0] else {
            return XCTFail("Expected initSegment first")
        }
        let v = try XCTUnwrap(info.video)
        XCTAssertEqual(v.trackId, 1)
        XCTAssertEqual(v.codec, .hevc)
        XCTAssertEqual(v.sampleEntryFourCC, "hev1")
        XCTAssertEqual(v.timescale, 90_000)
        XCTAssertEqual(v.width, 1280)
        XCTAssertEqual(v.height, 720)
        XCTAssertEqual(v.nalLengthSize, 4)
        XCTAssertEqual(v.vps.map(\.count), [24])
        XCTAssertEqual(v.sps.map(\.count), [41])
        XCTAssertEqual(v.pps.map(\.count), [10])

        let a = try XCTUnwrap(info.audio)
        XCTAssertEqual(a.trackId, 2)
        XCTAssertEqual(a.codec, .aac)
        XCTAssertEqual(a.sampleRate, 48_000) // fallback from mp4a sample_rate=0
        XCTAssertEqual(a.channels, 2)
        XCTAssertEqual(a.audioSpecificConfig, Data([0x11, 0x90, 0x56, 0xE5, 0x00]))

        guard case .videoSample(let s1) = evFull[1],
              case .videoSample(let s2) = evFull[2],
              case .audioSample(let s3) = evFull[3] else {
            return XCTFail("Expected 2 video samples and 1 audio sample")
        }
        XCTAssertTrue(s1.isSync)
        XCTAssertEqual(s1.pts, 0)
        XCTAssertEqual(s1.duration, 91)
        XCTAssertEqual(s1.data.count, 207_211)
        XCTAssertFalse(s2.isSync)
        XCTAssertEqual(s2.pts, 91)
        XCTAssertEqual(s2.duration, 4_409)
        XCTAssertEqual(s2.data.count, 4_839)
        XCTAssertEqual(s3.pts, 0)
        XCTAssertEqual(s3.duration, 1_024)
        XCTAssertEqual(s3.data.count, 335)

        // Chunk-split invariance: feed 7-byte slices across header & box boundaries.
        let demuxSplit = FragmentedMp4Demuxer()
        var evSplit: [Mp4DemuxEvent] = []
        var offset = 0
        while offset < stream.count {
            let end = min(offset + 7, stream.count)
            evSplit.append(contentsOf: try demuxSplit.append(stream[offset..<end]))
            offset = end
        }
        XCTAssertEqual(evSplit, evFull)

        // Test NalUnitParser stripping matching inline VPS/SPS/PPS while keeping IDR slice.
        func hvccNal(_ bytes: [UInt8]) -> Data {
            var d = Data()
            var len = UInt32(bytes.count).bigEndian
            withUnsafeBytes(of: &len) { d.append(contentsOf: $0) }
            d.append(contentsOf: bytes)
            return d
        }
        let idr = hvccNal([0x26, 0x01, 0xAF, 0xE0])
        var inbandSample = Data()
        inbandSample.append(hvccNal([UInt8](v.vps[0])))
        inbandSample.append(hvccNal([UInt8](v.sps[0])))
        inbandSample.append(hvccNal([UInt8](v.pps[0])))
        inbandSample.append(idr)
        let filtered = NalUnitParser.inspectAndFilter(
            sampleData: inbandSample,
            codec: .hevc,
            lengthSize: 4,
            activeVps: v.vps,
            activeSps: v.sps,
            activePps: v.pps
        )
        XCTAssertTrue(filtered.containsKeyframe)
        XCTAssertNil(filtered.updatedVps)
        XCTAssertNil(filtered.updatedSps)
        XCTAssertNil(filtered.updatedPps)
        XCTAssertEqual(filtered.filteredData, idr)

        // CoreMedia format description validation directly on macOS CI runner.
        #if canImport(CoreMedia) && canImport(CoreAudio)
        var vDesc: CMFormatDescription?
        let paramSets: [Data] = v.vps + v.sps + v.pps
        let vStatus: OSStatus = {
            var allocated: [UnsafeMutablePointer<UInt8>] = []
            defer { allocated.forEach { $0.deallocate() } }
            var pointers: [UnsafePointer<UInt8>] = []
            var sizes: [Int] = []
            for ps in paramSets {
                let ptr = UnsafeMutablePointer<UInt8>.allocate(capacity: max(ps.count, 1))
                ps.copyBytes(to: ptr, count: ps.count)
                allocated.append(ptr)
                pointers.append(UnsafePointer(ptr))
                sizes.append(ps.count)
            }
            return CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                allocator: kCFAllocatorDefault,
                parameterSetCount: pointers.count,
                parameterSetPointers: pointers,
                parameterSetSizes: sizes,
                nalUnitHeaderLength: Int32(v.nalLengthSize),
                extensions: nil,
                formatDescriptionOut: &vDesc
            )
        }()
        XCTAssertEqual(vStatus, noErr, "HEVC CMFormatDescription creation failed")
        XCTAssertNotNil(vDesc)

        var asbd = AudioStreamBasicDescription(
            mSampleRate: Double(a.sampleRate),
            mFormatID: kAudioFormatMPEG4AAC,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: 1024,
            mBytesPerFrame: 0,
            mChannelsPerFrame: UInt32(a.channels),
            mBitsPerChannel: 0,
            mReserved: 0
        )
        var aDescEsds: CMAudioFormatDescription?
        let stEsds = a.esDescriptorBytes.withUnsafeBytes { ptr in
            CMAudioFormatDescriptionCreate(
                allocator: kCFAllocatorDefault,
                asbd: &asbd,
                layoutSize: 0,
                layout: nil,
                magicCookieSize: a.esDescriptorBytes.count,
                magicCookie: ptr.baseAddress,
                extensions: nil,
                formatDescriptionOut: &aDescEsds
            )
        }
        var aDescAsc: CMAudioFormatDescription?
        let stAsc = a.audioSpecificConfig.withUnsafeBytes { ptr in
            CMAudioFormatDescriptionCreate(
                allocator: kCFAllocatorDefault,
                asbd: &asbd,
                layoutSize: 0,
                layout: nil,
                magicCookieSize: a.audioSpecificConfig.count,
                magicCookie: ptr.baseAddress,
                extensions: nil,
                formatDescriptionOut: &aDescAsc
            )
        }
        XCTAssertTrue(stEsds == noErr || stAsc == noErr, "AAC CMAudioFormatDescription failed: esds=\(stEsds), asc=\(stAsc)")
        XCTAssertEqual(stEsds, noErr, "AAC CMAudioFormatDescription (esds) failed with \(stEsds), asc=\(stAsc)")
        XCTAssertNotNil(aDescEsds)
        #endif
    }

    func testCameraErrorSanitizerAndMultiSampleTrunAndAvcInit() throws {
        let dirty = "GET rtsp://admin:hunter2@192.168.0.10:554/s X-Gate-Key: abcdef123456 CF-Access-Client-Secret=topsecret Authorization: Basic dXNlcjpwYXNz"
        let clean = CameraErrorFormatter.sanitize(dirty)
        XCTAssertFalse(clean.contains("hunter2"))
        XCTAssertFalse(clean.contains("abcdef123456"))
        XCTAssertFalse(clean.contains("topsecret"))
        XCTAssertFalse(clean.contains("dXNlcjpwYXNz"))
        XCTAssertTrue(clean.contains("rtsp://***@192.168.0.10:554/s"))

        // Helper builders for synthetic avc1/avcC + multi-sample trun v1 test.
        func box(_ type: String, _ payload: Data) -> Data {
            var d = Data()
            var sz = UInt32(payload.count + 8).bigEndian
            withUnsafeBytes(of: &sz) { d.append(contentsOf: $0) }
            d.append(contentsOf: Array(type.utf8))
            d.append(payload)
            return d
        }
        func fullBox(_ type: String, version: UInt8, flags: UInt32, _ body: Data) -> Data {
            var vf = (UInt32(version) << 24) | (flags & 0x00FF_FFFF)
            var p = Data()
            var vfBE = vf.bigEndian
            withUnsafeBytes(of: &vfBE) { p.append(contentsOf: $0) }
            p.append(body)
            return box(type, p)
        }
        func u32(_ v: UInt32) -> Data {
            var be = v.bigEndian
            return withUnsafeBytes(of: &be) { Data($0) }
        }
        func i32(_ v: Int32) -> Data {
            var be = v.bigEndian
            return withUnsafeBytes(of: &be) { Data($0) }
        }

        let sps: [UInt8] = [0x67, 0x42, 0x00, 0x1E]
        let pps: [UInt8] = [0x68, 0xCE, 0x38, 0x80]
        var avcc = Data([0x01, 0x42, 0x00, 0x1E, 0xFF, 0xE1, 0x00, UInt8(sps.count)])
        avcc.append(contentsOf: sps)
        avcc.append(contentsOf: [0x01, 0x00, UInt8(pps.count)])
        avcc.append(contentsOf: pps)

        var avc1 = Data(repeating: 0, count: 78)
        avc1[24] = 0x02; avc1[25] = 0x80 // 640
        avc1[26] = 0x01; avc1[27] = 0x68 // 360
        avc1.append(box("avcC", avcc))

        let stsd = fullBox("stsd", version: 0, flags: 0, u32(1) + box("avc1", avc1))
        let stbl = box("stbl", stsd)
        let minf = box("minf", stbl)
        let mdhd = fullBox("mdhd", version: 0, flags: 0, Data(repeating: 0, count: 8) + u32(90_000) + Data(repeating: 0, count: 8))
        let hdlr = fullBox("hdlr", version: 0, flags: 0, Data(repeating: 0, count: 4) + Data("vide".utf8) + Data(repeating: 0, count: 12))
        let mdia = box("mdia", mdhd + hdlr + minf)
        var tkhdBody = Data(repeating: 0, count: 80)
        tkhdBody[11] = 1 // track_id = 1
        let tkhd = fullBox("tkhd", version: 0, flags: 3, tkhdBody)
        let trak = box("trak", tkhd + mdia)
        let moov = box("moov", trak)

        let tfhd = fullBox("tfhd", version: 0, flags: 0x020000, u32(1))
        let tfdt = fullBox("tfdt", version: 0, flags: 0, u32(90_000))
        // trun v1 with data_offset + dur + sz + flags + signed cts_offset for 2 samples
        var trunBody = u32(2) + i32(0) // placeholder data_offset patched below
        trunBody.append(u32(3000) + u32(4) + u32(0x0200_0000) + i32(-1000))
        trunBody.append(u32(3000) + u32(5) + u32(0x0101_0000) + i32(2000))
        let trunPre = fullBox("trun", version: 1, flags: 0x000F01, trunBody)
        let moofPre = box("moof", box("traf", tfhd + tfdt + trunPre))
        let dataOff = Int32(moofPre.count + 8)
        trunBody.replaceSubrange(4..<8, with: i32(dataOff))
        let moof = box("moof", box("traf", tfhd + tfdt + fullBox("trun", version: 1, flags: 0x000F01, trunBody)))
        let mdat = box("mdat", Data([1, 2, 3, 4, 5, 6, 7, 8, 9]))

        let demux = FragmentedMp4Demuxer()
        let events = try demux.append(moov + moof + mdat)
        XCTAssertEqual(events.count, 3)
        if case .initSegment(let i) = events[0] {
            XCTAssertEqual(i.video?.codec, .h264)
            XCTAssertEqual(i.video?.width, 640)
            XCTAssertEqual(i.video?.height, 360)
        } else { XCTFail("Expected H.264 init") }
        if case .videoSample(let a) = events[1], case .videoSample(let b) = events[2] {
            XCTAssertTrue(a.isSync)
            XCTAssertEqual(a.dts, 90_000)
            XCTAssertEqual(a.pts, 89_000)
            XCTAssertEqual(a.data, Data([1, 2, 3, 4]))
            XCTAssertFalse(b.isSync)
            XCTAssertEqual(b.dts, 93_000)
            XCTAssertEqual(b.pts, 95_000)
            XCTAssertEqual(b.data, Data([5, 6, 7, 8, 9]))
        } else { XCTFail("Expected 2 video samples") }
    }

    func testFloatingDockMathSmartMagneticSnapAndSafeInsets() {
        let safe = DockSafeInsets(leading: 59, trailing: 59, top: 0, bottom: 21)
        let w = 852.0
        let h = 393.0

        // Drop within 44pt of left safe edge -> snaps flush left, chevron points left.
        let leftSnap = FloatingDockMath.resolveDropPlacement(
            isExpanded: true,
            predictedX: 59 + 10 + 32 + 25,
            finalY: 200,
            canvasWidth: w,
            canvasHeight: h,
            safeInsets: safe
        )
        XCTAssertTrue(leftSnap.isSnappedToEdge)
        XCTAssertFalse(leftSnap.dockedRight)
        XCTAssertEqual(leftSnap.xFraction, 0.0, accuracy: 0.001)

        // Drop within 44pt of right safe edge -> snaps flush right, chevron points right.
        let rightSnap = FloatingDockMath.resolveDropPlacement(
            isExpanded: true,
            predictedX: w - 59 - 10 - 32 - 30,
            finalY: 200,
            canvasWidth: w,
            canvasHeight: h,
            safeInsets: safe
        )
        XCTAssertTrue(rightSnap.isSnappedToEdge)
        XCTAssertTrue(rightSnap.dockedRight)
        XCTAssertEqual(rightSnap.xFraction, 1.0, accuracy: 0.001)

        // Drop freely left of center (outside magnetic zone) -> stays free, arrow aimed left.
        let freeLeft = FloatingDockMath.resolveDropPlacement(
            isExpanded: true,
            predictedX: 300,
            finalY: 180,
            canvasWidth: w,
            canvasHeight: h,
            safeInsets: safe
        )
        XCTAssertFalse(freeLeft.isSnappedToEdge)
        XCTAssertFalse(freeLeft.dockedRight)
        XCTAssertGreaterThan(freeLeft.xFraction, 0.2)
        XCTAssertLessThan(freeLeft.xFraction, 0.5)

        // Drop freely right of center -> stays free, arrow aimed right.
        let freeRight = FloatingDockMath.resolveDropPlacement(
            isExpanded: true,
            predictedX: 560,
            finalY: 220,
            canvasWidth: w,
            canvasHeight: h,
            safeInsets: safe
        )
        XCTAssertFalse(freeRight.isSnappedToEdge)
        XCTAssertTrue(freeRight.dockedRight)

        // Round-trip center stays strictly inside safe area.
        let freeCenter = FloatingDockMath.expandedCenter(placement: freeRight, canvasWidth: w, canvasHeight: h, safeInsets: safe)
        XCTAssertEqual(freeCenter.x, 560, accuracy: 0.5)
        XCTAssertGreaterThanOrEqual(freeCenter.y, safe.top + FloatingDockMath.defaultTopClearance + FloatingDockMath.expandedHeight / 2.0)

        // Collapsed tab is strictly flush against safe edge.
        let tabRight = FloatingDockMath.collapsedTabCenter(dockedRight: true, yFraction: 0.5, canvasWidth: w, canvasHeight: h, safeInsets: safe)
        XCTAssertEqual(tabRight.x, w - safe.trailing - FloatingDockMath.tabWidth / 2.0, accuracy: 0.01)
        let tabLeft = FloatingDockMath.collapsedTabCenter(dockedRight: false, yFraction: 0.5, canvasWidth: w, canvasHeight: h, safeInsets: safe)
        XCTAssertEqual(tabLeft.x, safe.leading + FloatingDockMath.tabWidth / 2.0, accuracy: 0.01)
    }

    // MARK: - v1.4.0 Parity (MJCamProxy :1986, Backup v2, led_enabled, gate_courtyard, 4-link colors)

    func testV140CamProxyBackupV2IconsAndLinkColors() throws {
        // Port rewrite helper
        XCTAssertEqual(CamProxyTokenParser.replacePortWith1986("http://192.168.0.250:1984"), "http://192.168.0.250:1986")
        XCTAssertEqual(CamProxyTokenParser.replacePortWith1986("192.168.0.250:1984/"), "http://192.168.0.250:1986")
        XCTAssertEqual(CamProxyTokenParser.replacePortWith1986(""), "http://192.168.0.250:1986")

        // Token list parsing + safe cascade filter (never deletes Slot 0 or admin!)
        let tokenJson = Data(#"""
        {"tokens":[
          {"id":"t0","name":"Owner","role":"admin","slot_hint":0,"revoked":false},
          {"id":"t1","name":"Wife","role":"viewer","slot_hint":2,"revoked":false},
          {"id":"t2","name":"Admin2","role":"admin","slot_hint":2,"revoked":false},
          {"id":"t3","name":"Car","role":"viewer","slot_hint":3,"revoked":true}
        ]}
        """#.utf8)
        let tokens = try CamProxyTokenParser.parseTokenList(jsonData: tokenJson)
        XCTAssertEqual(tokens.count, 4)
        XCTAssertEqual(CamProxyTokenParser.findLinkedViewerTokens(tokens: tokens, slotId: 0).count, 0)
        let linked2 = CamProxyTokenParser.findLinkedViewerTokens(tokens: tokens, slotId: 2)
        XCTAssertEqual(linked2.map(\.id), ["t1"])

        let issuedData = Data(#"{"id":"t9","token":"mjcam_secret_tok","name":"Guest","role":"viewer","slot_hint":4}"#.utf8)
        let issued = try CamProxyTokenParser.parseIssuedToken(jsonData: issuedData)
        XCTAssertEqual(issued.token, "mjcam_secret_tok")
        XCTAssertEqual(issued.slotHint, 4)

        // PeriphConfig led_enabled default & explicit false
        XCTAssertTrue(GateCommandCodec.parsePeriphConfig(["button_lock": false]).ledEnabled)
        XCTAssertFalse(GateCommandCodec.parsePeriphConfig(["led_enabled": false]).ledEnabled)

        // 12th icon: gate_courtyard
        XCTAssertEqual(GateIconCatalog.items.count, 12)
        XCTAssertEqual(GateIconCatalog.normalize("GATE_COURTYARD"), "gate_courtyard")
        XCTAssertEqual(GateIconCatalog.labelOf("gate_courtyard"), "庭院大门")

        // Backup v2 round-trip + v1 legacy compatibility (nil localSecrets never wipes existing)
        let dev = GateDeviceProfile(
            id: "844693E6F7E0_0",
            displayName: "MainGate",
            deviceId: "844693E6F7E0",
            slotId: 0,
            role: .admin,
            keyB64: Base64Codec.encode(Data(repeating: 7, count: 16))
        )
        let secrets = BackupLocalSecrets(
            camAdminTokens: ["844693e6f7e0": "adm_tok_123"],
            homeWifiPasswords: ["HomeWiFi": "wf_pass"],
            intentBroadcastToken: "shortcut_abc"
        )
        let v2Json = try BackupPayload(activeDeviceId: dev.id, devices: [dev], localSecrets: secrets).encodePlaintextJson()
        let v2Decoded = try BackupPayload.decodePlaintextJson(v2Json)
        XCTAssertEqual(v2Decoded.localSecrets?.camAdminTokens["844693E6F7E0"], "adm_tok_123")
        XCTAssertEqual(v2Decoded.localSecrets?.homeWifiPasswords["HomeWiFi"], "wf_pass")
        XCTAssertEqual(v2Decoded.localSecrets?.intentBroadcastToken, "shortcut_abc")
        XCTAssertEqual(v2Decoded.localSecrets?.nonEmptyCount, 3)

        let v1Json = try JSONSerialization.data(withJSONObject: [
            "type": "mjgate_devices_only",
            "v": 1,
            "activeDeviceId": dev.id,
            "devices": [dev.toJsonObject()]
        ])
        let v1Decoded = try BackupPayload.decodePlaintextJson(String(data: v1Json, encoding: .utf8)!)
        XCTAssertNil(v1Decoded.localSecrets)

        // 4-link feedback palette contrast >= 4.5:1 against dark ink #131314
        for link in [TransportLink.lan, .ble, .ap, .remote] {
            let pal = GateFeedbackPalette.success(for: link)
            XCTAssertGreaterThanOrEqual(GateFeedbackPalette.contrastRatio(fg: pal.iconHex, bg: pal.bgHex), 4.5, "Low contrast for \(link)")
        }
        XCTAssertEqual(GateFeedbackPalette.success(for: .remote).bgHex, 0xB497F0)
        XCTAssertEqual(GateFeedbackPalette.success(for: .ap).bgHex, 0x5EC4C4)
        XCTAssertEqual(GateFeedbackPalette.success(for: .ble).bgHex, 0x7FB2D4)
    }

    // MARK: - v1.4.1 Full-Audit Regression Guards

    func testV141AuditRegressionGuards() throws {
        // 1. Default camHeaderName is X-Cam-Token and legacy X-Gate-Key NEVER overwrites WAF header on remote HTTPS.
        let keyB64 = Base64Codec.encode(Data(repeating: 9, count: 16))
        let fresh = GateDeviceProfile(id: "D_0", deviceId: "844693E6F7E0", slotId: 0, role: .admin, keyB64: keyB64)
        XCTAssertEqual(fresh.camHeaderName, "X-Cam-Token")

        var legacy = fresh
        legacy.remoteUrl = "https://gate.example.com"
        legacy.remoteHeaderName = "X-Gate-Key"
        legacy.remoteHeaderValue = "waf-secret"
        legacy.camReuseGateAuth = false
        legacy.camHeaderName = "X-Gate-Key" // simulated pre-v1.4.1 default
        legacy.camHeaderValue = "cam-secret"
        let hdrs = Go2RtcUrlBuilder.buildHeaders(profile: legacy, isRemote: true)
        XCTAssertEqual(hdrs["X-Gate-Key"], "waf-secret")
        XCTAssertEqual(hdrs["X-Cam-Token"], "cam-secret")

        // 2. Counter overflow & negative JSON counter cannot crash.
        XCTAssertEqual(GateCrypto.computeNextCounter(lastSentCounter: UInt64.max, nowEpochSec: 1_700_000_000), 0xFFFFFFFF)
        var obj = fresh.toJsonObject()
        obj["lastSentCounter"] = -5
        let safeProf = try GateDeviceProfile.fromJsonObject(obj)
        XCTAssertEqual(safeProf.lastSentCounter, 0)

        // 3. Base64Codec rejects corrupted characters strictly.
        XCTAssertThrowsError(try Base64Codec.decode("AAAA!@@@"))

        // 4. BackupCrypto validates iterations bounds & rejects boolean version.
        XCTAssertThrowsError(try BackupCrypto.encryptBackup(plaintextJson: "{}", password: "password123", iterations: 10))
        XCTAssertThrowsError(try BackupCrypto.decryptBackup(envelopeJson: #"{"magic":"MJGATE_BACKUP","v":true,"kdf":"PBKDF2-HMAC-SHA256","iter":120000,"salt":"AAAAAAAAAAAAAAAAAAAAAA==","iv":"AAAAAAAAAAAAAAAA","ct":"AAAAAAAAAAAAAAAAAAAAAA=="}"#, password: "pw"))

        // 5. LinkDispatchPlanner treats admin/hold write commands as mutating.
        for cmd in ["key_add", "key_del", "relay_hold_start", "relay_config_set", "net_set", "ota_url", "led_demo"] {
            XCTAssertTrue(LinkDispatchPlanner.isMutatingCommand(cmd), "Expected mutating: \(cmd)")
        }

        // 6. CameraErrorFormatter.sanitize strips X-Cam-Token, X-MJGate-Auth, query tokens & MJG1:.
        let leaked = "err X-Cam-Token: cam_999 X-MJGate-Auth=auth_888 mjgate://trigger?ch=1&t=short_777 MJG1:abc_DEF-123"
        let clean = CameraErrorFormatter.sanitize(leaked)
        XCTAssertFalse(clean.contains("cam_999"))
        XCTAssertFalse(clean.contains("auth_888"))
        XCTAssertFalse(clean.contains("short_777"))
        XCTAssertFalse(clean.contains("abc_DEF-123"))

        // 7. FloatingDockMath sanitizes NaN & clamps collapsed tab on narrow canvas.
        let nanPlace = DockPlacement(xFraction: .nan, yFraction: .nan)
        XCTAssertEqual(nanPlace.xFraction, 1.0)
        XCTAssertEqual(nanPlace.yFraction, 0.56)
        let tabNarrow = FloatingDockMath.collapsedTabCenter(
            dockedRight: true, yFraction: 0.5,
            canvasWidth: 80, canvasHeight: 400,
            safeInsets: DockSafeInsets(leading: 50, trailing: 50, top: 0, bottom: 0)
        )
        XCTAssertGreaterThanOrEqual(tabNarrow.x, 0)
        XCTAssertLessThanOrEqual(tabNarrow.x, 80)

        // 8. AppUpdateParser ignores prereleases & matches ios-v case-insensitively.
        let relJson = #"""
        [
          {"tag_name":"ios-v2.0.0-beta.1","draft":false,"prerelease":true,"assets":[{"name":"b.ipa","browser_download_url":"https://example.com/b.ipa"}]},
          {"tag_name":"IOS-v1.5.0","draft":false,"prerelease":false,"assets":[{"name":"s.ipa","browser_download_url":"https://example.com/s.ipa","digest":"SHA256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}
        ]
        """#
        let rel = try AppUpdateParser.parseReleasesArray(sourceUrl: "https://api.github.com/repos/a/b/releases", body: relJson)
        XCTAssertEqual(rel.versionName, "1.5.0")
        XCTAssertEqual(rel.sha256, String(repeating: "a", count: 64))

        // 9. FragmentedMp4Demuxer rejects absurd trun sampleCount without OOM.
        func box(_ type: String, _ payload: Data) -> Data {
            var d = Data()
            var sz = UInt32(payload.count + 8).bigEndian
            withUnsafeBytes(of: &sz) { d.append(contentsOf: $0) }
            d.append(contentsOf: Array(type.utf8))
            d.append(payload)
            return d
        }
        let maliciousTrun = box("trun", Data([0, 0, 0x02, 0, 0x7F, 0xFF, 0xFF, 0xFF])) // sample_size_present, count=2^31-1
        let tfhd = box("tfhd", Data([0, 0, 0, 0, 0, 0, 0, 1]))
        let maliciousMoof = box("moof", box("traf", tfhd + maliciousTrun))
        XCTAssertThrowsError(try FragmentedMp4Demuxer().append(maliciousMoof))

        // 10. CamProxyTokenParser.replacePortWith1986 doesn't corrupt :19840 or empty host.
        XCTAssertEqual(CamProxyTokenParser.replacePortWith1986("http://192.168.0.250:1984"), "http://192.168.0.250:1986")
        XCTAssertEqual(CamProxyTokenParser.replacePortWith1986("http://:1984"), "http://:1984")
    }
}
