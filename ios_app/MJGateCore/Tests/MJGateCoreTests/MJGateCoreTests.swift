import XCTest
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
        profCustom.camHeaderName = "X-Cam"
        profCustom.camHeaderValue = "cam-only"
        let customHdrs = Go2RtcUrlBuilder.buildHeaders(profile: profCustom, isRemote: true)
        XCTAssertNil(customHdrs["X-Gate-Key"])
        XCTAssertNil(customHdrs["CF-Access-Client-Id"])
        XCTAssertEqual(customHdrs["X-Cam"], "cam-only")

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
}
