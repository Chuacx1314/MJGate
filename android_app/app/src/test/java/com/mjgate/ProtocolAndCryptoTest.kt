package com.mjgate

import com.mjgate.CameraSnapshotCache
import com.mjgate.crypto.BackupCrypto
import com.mjgate.crypto.Base64Codec
import com.mjgate.crypto.BleChunker
import com.mjgate.crypto.GateCrypto
import com.mjgate.model.BleAdParser
import com.mjgate.model.BleNameValidator
import com.mjgate.model.BleShareProtocol
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.ClassicBtShareProtocol
import com.mjgate.model.DockPlacement
import com.mjgate.model.DockSafeInsets
import com.mjgate.model.FloatingDockMath
import com.mjgate.model.GateApiException
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.GeofenceUiMath
import com.mjgate.model.HomeWifiEntry
import com.mjgate.model.KeyRole
import com.mjgate.model.LinkageConfig
import com.mjgate.model.MqttConfigModel
import com.mjgate.model.NetConfigModel
import com.mjgate.model.NetworkDirtyChecker
import com.mjgate.model.NetworkFormState
import com.mjgate.model.OtaPollAction
import com.mjgate.model.OtaPollEvaluator
import com.mjgate.model.OtaStatusModel
import com.mjgate.model.PowerPolicy
import com.mjgate.model.RbacGuard
import com.mjgate.model.RelayAllConfig
import com.mjgate.model.RelayChannelConfig
import com.mjgate.model.RelayConfigValidator
import com.mjgate.model.RelayDirtyChecker
import com.mjgate.model.RelayMode
import com.mjgate.model.ReverseSharePayload
import com.mjgate.model.ShareToken
import com.mjgate.model.TransportLink
import com.mjgate.model.TransportMode
import com.mjgate.model.ZoomMath
import com.mjgate.receiver.BootActionDecision
import com.mjgate.receiver.BootAutoStartPolicy
import com.mjgate.service.CarPowerStateMachine
import com.mjgate.service.FytKeepAlivePolicy
import com.mjgate.service.ProximityPresenceTracker
import com.mjgate.service.ProximitySample
import com.mjgate.service.RfScanCoordinator
import com.mjgate.service.ScanSlot
import com.mjgate.transport.BleTimingProfile
import com.mjgate.transport.GeoMath
import com.mjgate.transport.GeoZone
import com.mjgate.transport.Go2RtcClient
import com.mjgate.transport.LinkDispatchPlanner
import com.mjgate.transport.LinkProbeState
import com.mjgate.transport.PreSendArbiter
import com.mjgate.transport.ProbedLink
import com.mjgate.transport.TransitionalRacePolicy
import com.mjgate.transport.WifiObservation
import com.mjgate.transport.WifiSsidStatusHelper
import com.mjgate.ui.CameraHandoffMatcher
import com.mjgate.transport.WifiProximityMatcher
import com.mjgate.update.AppUpdateParser
import com.mjgate.util.GateFeedbackPalette
import com.mjgate.util.QrUtils
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Known Answer Tests (KAT 1-4) strictly matching docs/APP_PROTOCOL_SPEC.md
 * and firmware/mj_gate_ctrl/src/crypto_auth.cpp.
 */
class ProtocolAndCryptoTest {

    @Test
    fun kat1_cmdRequest_exactMatchAndTamperReject() {
        val key = GateCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        val nonce = GateCrypto.hexToBytes("a1b2c3d4e5f60718293a4b5c")
        val pt = """{"cmd":"relay_trigger","args":{"ch":1}}""".toByteArray(Charsets.UTF_8)
        val expectedHex =
            "010101002a000000a1b2c3d4e5f60718293a4b5c" +
                "3d95c3ccd2b4fe439009ccd82747510214c881876382d8bdfb5bd0e971c9879c9faba5ee19ff30" +
                "2ea8cbd983af923a3590b12855c9248b"
        val expectedB64 =
            "AQEBACoAAAChssPU5fYHGCk6S1w9lcPM0rT+Q5AJzNgnR1ECFMiBh2OC2L37W9DpccmHnJ+rpe4Z/zAuqMvZg6+SOjWQsShVySSL"

        val frame = GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, 1, 42L, nonce, pt)
        assertEquals(75, frame.size)
        assertEquals(expectedHex, GateCrypto.bytesToHex(frame))
        assertEquals(expectedB64, Base64Codec.encode(frame))

        val (hdr, opened) = GateCrypto.openFrame(key, frame)
        assertEquals(1, hdr.slotId)
        assertEquals(42L, hdr.counter)
        assertArrayEquals(pt, opened)

        // Tamper tag byte
        val badTag = frame.copyOf()
        badTag[badTag.size - 1] = (badTag[badTag.size - 1].toInt() xor 0x01).toByte()
        try {
            GateCrypto.openFrame(key, badTag)
            fail("Expected AEAD failure on tampered tag")
        } catch (_: Exception) {
            // pass
        }

        // Tamper AAD header byte (slot_id)
        val badHdr = frame.copyOf()
        badHdr[2] = 0x02
        try {
            GateCrypto.openFrame(key, badHdr)
            fail("Expected AEAD failure on tampered header AAD")
        } catch (_: Exception) {
            // pass
        }
    }

    @Test
    fun kat2_cmdResponse_nonceFlipExactMatchAndChecks() {
        val key = GateCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        val reqNonce = GateCrypto.hexToBytes("a1b2c3d4e5f60718293a4b5c")
        val respNonce = GateCrypto.makeResponseNonce(reqNonce)
        assertEquals("a1b2c3d4e5f60718293a4ba3", GateCrypto.bytesToHex(respNonce))

        val pt = """{"ok":true,"ch":1}""".toByteArray(Charsets.UTF_8)
        val expectedHex =
            "010201002a000000a1b2c3d4e5f60718293a4ba3" +
                "e95d2cd0f3bc0bf6dd9dacf19df547295394" +
                "8f2cb81e99a6861448067248aaeb7ec3"
        val expectedB64 =
            "AQIBACoAAAChssPU5fYHGCk6S6PpXSzQ87wL9t2drPGd9UcpU5SPLLgemaaGFEgGckiq637D"

        val frame = GateCrypto.sealFrame(key, GateCrypto.DIR_ESP_RESP, 1, 42L, respNonce, pt)
        assertEquals(54, frame.size)
        assertEquals(expectedHex, GateCrypto.bytesToHex(frame))
        assertEquals(expectedB64, Base64Codec.encode(frame))

        val json = GateCrypto.openVerifiedResponse(
            key, frame, GateCrypto.DIR_ESP_RESP, 1, 42L, reqNonce
        )
        assertEquals("""{"ok":true,"ch":1}""", json)

        // Wrong counter must fail
        try {
            GateCrypto.openVerifiedResponse(key, frame, GateCrypto.DIR_ESP_RESP, 1, 43L, reqNonce)
            fail("Expected counter mismatch rejection")
        } catch (_: SecurityException) {
            // pass
        }

        // Wrong request nonce must fail
        val otherReqNonce = reqNonce.copyOf()
        otherReqNonce[0] = (otherReqNonce[0].toInt() xor 0xFF).toByte()
        try {
            GateCrypto.openVerifiedResponse(key, frame, GateCrypto.DIR_ESP_RESP, 1, 42L, otherReqNonce)
            fail("Expected nonce mismatch rejection")
        } catch (_: SecurityException) {
            // pass
        }
    }

    @Test
    fun kat3_slot0PairKdfAndPairBind_exactMatch() {
        val nonce = GateCrypto.hexToBytes("102132435465768798a9bacb")
        val pairKey = GateCrypto.derivePairKey("48291736", nonce)
        assertEquals("349c9d70ebfa80000c2f90d76aa4f414", GateCrypto.bytesToHex(pairKey))

        val pt = """{"cmd":"pair_bind","args":{"name":"OwnerPhone"}}""".toByteArray(Charsets.UTF_8)
        val expectedHex =
            "0103000001000000102132435465768798a9bacb" +
                "ab0a6f3546db5b14e782f62338b81a78123c6b583e9267c58933984a99c1458c4587b6ff190935fe8224ecc754567daa" +
                "27230743111a3d7cbaf56d31de95b1d0"
        val expectedB64 =
            "AQMAAAEAAAAQITJDVGV2h5ipusurCm81RttbFOeC9iM4uBp4EjxrWD6SZ8WJM5hKmcFFjEWHtv8ZCTX+giTsx1RWfaonIwdDERo9fLr1bTHelbHQ"

        val frame = GateCrypto.sealFrame(pairKey, GateCrypto.DIR_PAIR_BIND, 0, 1L, nonce, pt)
        assertEquals(84, frame.size)
        assertEquals(expectedHex, GateCrypto.bytesToHex(frame))
        assertEquals(expectedB64, Base64Codec.encode(frame))
    }

    @Test
    fun kat4_bleChunkingMtu23AndLargeMtu() {
        val payload = ByteArray(45) { it.toByte() }
        val chunks = BleChunker.chunk(payload, mtu = 23)
        assertEquals(3, chunks.size)
        assertEquals("010011000102030405060708090a0b0c0d0e0f10", GateCrypto.bytesToHex(chunks[0]))
        assertEquals("0001111112131415161718191a1b1c1d1e1f2021", GateCrypto.bytesToHex(chunks[1]))
        assertEquals("02020b22232425262728292a2b2c", GateCrypto.bytesToHex(chunks[2]))

        val reassembler = BleChunker.BleReassembler()
        assertNull(reassembler.feed(chunks[0]))
        assertNull(reassembler.feed(chunks[1]))
        val out = reassembler.feed(chunks[2])
        assertNotNull(out)
        assertArrayEquals(payload, out)

        // Out-of-order chunk must drop cleanly
        assertNull(reassembler.feed(chunks[0]))
        assertNull(reassembler.feed(chunks[2]))

        // Large MTU=247 sends in single packet flags=0x03
        val bigChunks = BleChunker.chunk(payload, mtu = 247)
        assertEquals(1, bigChunks.size)
        assertEquals(0x03, bigChunks[0][0].toInt() and 0xFF)
        assertEquals(45, bigChunks[0][2].toInt() and 0xFF)
        val singleOut = reassembler.feed(bigChunks[0])
        assertArrayEquals(payload, singleOut)
    }

    @Test
    fun shareToken_roundTripAndValidation() {
        val keyBytes = GateCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        val full = ShareToken(
            v = 1,
            deviceId = "844693E6F7E0",
            slotId = 1,
            role = KeyRole.USER,
            name = "车机主屏",
            keyB64 = Base64Codec.encode(keyBytes),
            ip = "192.168.1.50",
            host = "mjgate.local",
            apSsid = "MJGate-F7E0",
            apPass = "MjGate#84F7E0!"
        )
        val encoded = full.encode()
        assertTrue(encoded.startsWith("MJG1:"))
        assertTrue(!encoded.contains("="))
        val decoded = ShareToken.decode("  $encoded \n")
        assertEquals(full, decoded)

        val minimal = ShareToken(
            deviceId = "844693E6F7E0",
            slotId = 2,
            role = KeyRole.ADMIN,
            name = "Backup",
            keyB64 = Base64Codec.encode(keyBytes),
            ip = null,
            apSsid = null,
            apPass = null
        )
        val minDec = ShareToken.decode(minimal.encode())
        assertEquals(KeyRole.ADMIN, minDec.role)
        assertNull(minDec.ip)
        assertNull(minDec.apSsid)

        try {
            ShareToken.decode("BAD:abc")
            fail("Expected failure on bad prefix")
        } catch (_: IllegalArgumentException) {
            // pass
        }
    }

    @Test
    fun base64Codec_paddingEdgeCases() {
        for (len in 0..32) {
            val data = ByteArray(len) { (it * 37 + 0xA5).toByte() }
            val std = Base64Codec.encode(data)
            assertArrayEquals(data, Base64Codec.decode(std))
            val url = Base64Codec.encodeUrlNoPad(data)
            assertTrue(!url.contains('+') && !url.contains('/') && !url.contains('='))
            assertArrayEquals(data, Base64Codec.decodeUrl(url))
        }
    }

    @Test
    fun rbacAndRelayValidator() {
        // USER denied admin commands
        for (cmd in listOf("ota_url", "key_add", "net_set", "factory_reset")) {
            try {
                RbacGuard.requireAdmin(KeyRole.USER, cmd)
                fail("USER must be denied $cmd")
            } catch (e: GateApiException) {
                assertEquals("ERR_FORBIDDEN", e.code)
            }
        }
        // USER allowed basic trigger & status
        RbacGuard.requireAdmin(KeyRole.USER, "relay_trigger")
        RbacGuard.requireAdmin(KeyRole.USER, "status")
        // ADMIN allowed everything
        RbacGuard.requireAdmin(KeyRole.ADMIN, "ota_url")

        val validCh = RelayChannelConfig(
            ch = 1, label = "大门", mode = RelayMode.INCHING,
            inchingMs = 500, cooldownMs = 800, maxOnSec = 0,
            interlockDeadMs = 250, countdownSec = 60, powerPolicy = PowerPolicy.FORCE_OFF
        )
        assertNull(RelayConfigValidator.validate(validCh))
        assertNotNull(RelayConfigValidator.validate(validCh.copy(inchingMs = 50)))
        assertNotNull(RelayConfigValidator.validate(validCh.copy(interlockDeadMs = 9999)))

        val badLink = LinkageConfig(enabled = true, triggerCh = 1, targetCh = 1, delayMs = 500, targetOffSec = 0)
        assertNotNull(RelayConfigValidator.validate(badLink))
        assertNull(RelayConfigValidator.validate(badLink.copy(targetCh = 2)))
    }

    @Test
    fun largeResponse4096_cryptoAndBleReassembly() {
        val key = GateCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        val reqNonce = GateCrypto.hexToBytes("a1b2c3d4e5f60718293a4b5c")
        val respNonce = GateCrypto.makeResponseNonce(reqNonce)
        val filler = "A".repeat(2750)
        val pt = """{"ok":true,"logs":[{"detail":"$filler"}]}""".toByteArray(Charsets.UTF_8)
        assertTrue(pt.size in 2700..3000)

        val largeFrame = GateCrypto.sealFrame(
            key, GateCrypto.DIR_ESP_RESP, 0, 99L, respNonce, pt,
            maxFrameLen = GateCrypto.MAX_RESP_FRAME_LEN
        )
        assertTrue(largeFrame.size > GateCrypto.MAX_FRAME_LEN)
        assertTrue(largeFrame.size <= GateCrypto.MAX_RESP_FRAME_LEN)

        val decoded = GateCrypto.openVerifiedResponse(
            key, largeFrame, GateCrypto.DIR_ESP_RESP, 0, 99L, reqNonce
        )
        assertTrue(decoded.contains(filler))

        // Verify BLE reassembly for both MTU=23 (legacy Android 6.0.1) and MTU=247
        for (mtu in listOf(23, 247)) {
            val chunks = BleChunker.chunk(largeFrame, mtu = mtu)
            assertTrue(chunks.size > 1)
            val reassembler = BleChunker.BleReassembler()
            var assembled: ByteArray? = null
            for (pkt in chunks) {
                val res = reassembler.feed(pkt)
                if (res != null) assembled = res
            }
            assertNotNull(assembled)
            assertArrayEquals(largeFrame, assembled)
        }
    }

    @Test
    fun shareToken_newFieldsAndLegacyCompatibility() {
        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val rich = ShareToken(
            v = 1,
            deviceId = "844693E6F7E0",
            slotId = 3,
            role = KeyRole.USER,
            name = "家人手机",
            keyB64 = keyB64,
            ip = "192.168.0.19",
            host = "mjgate.local",
            apSsid = "MJGate-F7E0",
            apPass = "SecretPass123",
            displayName = "别墅大门",
            ch1Label = "主道闸",
            ch2Label = "庭院灯",
            ch1Icon = "barrier",
            ch2Icon = "light",
            ch1Mode = RelayMode.INCHING,
            ch2Mode = RelayMode.LATCH,
            ch1InchingMs = 800,
            ch2InchingMs = 1000
        )
        val roundTrip = ShareToken.decode(rich.encode())
        assertEquals(rich, roundTrip)

        // Legacy MJG1 payload without new optional fields must still decode cleanly
        val legacyJson = """{"v":1,"id":"844693E6F7E0","s":1,"r":"U","n":"OldKey","k":"$keyB64"}"""
        val legacyTok = ShareToken.PREFIX + Base64Codec.encodeUrlNoPad(legacyJson.toByteArray(Charsets.UTF_8))
        val decLegacy = ShareToken.decode(legacyTok)
        assertEquals("OldKey", decLegacy.name)
        assertNull(decLegacy.displayName)
        assertNull(decLegacy.ch1Label)
        assertNull(decLegacy.ch1Icon)
        assertNull(decLegacy.ch1Mode)
    }

    @Test
    fun gateIconCatalog_twelveIconsAndFallback() {
        assertEquals(12, GateIconCatalog.items.size)
        assertEquals(12, GateIconCatalog.items.map { it.id }.toSet().size)
        assertEquals("gate_double", GateIconCatalog.normalize("unknown", 1))
        assertEquals("gate_single", GateIconCatalog.normalize("unknown", 2))
        assertEquals("gate_iron", GateIconCatalog.normalize("GATE_IRON", 1))
        assertEquals("铁门", GateIconCatalog.labelOf("gate_iron"))
        assertTrue(GateIconCatalog.resolveResId("gate_iron", 1) != GateIconCatalog.resolveResId("gate_double", 1))
        assertEquals("barrier", GateIconCatalog.normalize("BARRIER", 1))
        assertTrue(GateIconCatalog.resolveResId("garage", 1) != GateIconCatalog.resolveResId("light", 2))
    }

    @Test
    fun geofenceUiMath_sliderRoundTripAndZoom() {
        assertEquals(100, GeofenceUiMath.progressToMeters(0))
        assertEquals(300, GeofenceUiMath.progressToMeters(4))
        assertEquals(1000, GeofenceUiMath.progressToMeters(18))
        assertEquals(5000, GeofenceUiMath.progressToMeters(GeofenceUiMath.SLIDER_MAX))
        assertEquals(100, GeofenceUiMath.progressToMeters(-5))
        assertEquals(5000, GeofenceUiMath.progressToMeters(999))

        for (r in listOf(100, 150, 300, 500, 1000, 1500, 2500, 5000)) {
            assertEquals(r, GeofenceUiMath.progressToMeters(GeofenceUiMath.metersToProgress(r)))
        }
        assertEquals(0, GeofenceUiMath.metersToProgress(10))
        assertEquals(GeofenceUiMath.SLIDER_MAX, GeofenceUiMath.metersToProgress(99999))

        val z150 = GeofenceUiMath.recommendedZoomForRadius(150)
        val z300 = GeofenceUiMath.recommendedZoomForRadius(300)
        val z1000 = GeofenceUiMath.recommendedZoomForRadius(1000)
        val z5000 = GeofenceUiMath.recommendedZoomForRadius(5000)
        assertTrue(z150 > z300 && z300 > z1000 && z1000 > z5000)
    }

    @Test
    fun transportModeAndFirmwareVersionPersistence() {
        for (mode in TransportMode.values()) {
            assertEquals(mode, TransportMode.parse(mode.wireName))
        }
        assertEquals(TransportMode.AUTO, TransportMode.parse("UNKNOWN"))
        assertEquals(TransportMode.AUTO, TransportMode.parse(null))

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val profile = GateDeviceProfile(
            id = "844693E6F7E0_0",
            displayName = "大门",
            deviceId = "844693E6F7E0",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyB64 = keyB64,
            lastFwVersion = "1.0.2"
        )
        val roundTrip = GateDeviceProfile.fromJson(profile.toJson())
        assertEquals("1.0.2", roundTrip.lastFwVersion)

        // Legacy profile JSON without lastFwVersion falls back cleanly to ""
        val legacyJson = profile.toJson().apply { remove("lastFwVersion") }
        assertEquals("", GateDeviceProfile.fromJson(legacyJson).lastFwVersion)
    }

    @Test
    fun geoMath_haversineAndFenceZones() {
        // ~111.2m per 0.001 degree latitude
        val d = GeoMath.haversineMeters(31.23000, 121.47000, 31.23100, 121.47000)
        assertTrue("Expected ~111m, got $d", d in 108.0..115.0)

        // Exact same spot -> NEAR
        val near = GeoMath.evaluateZone(
            phoneLat = 31.23000, phoneLng = 121.47000, accuracyM = 15f, ageMs = 5_000L,
            gateLat = 31.23000, gateLng = 121.47000, radiusM = 300
        )
        assertEquals(GeoZone.NEAR, near.zone)

        // 450m away with 20m accuracy and 300m radius -> effective 430m > 300m -> FAR
        val far = GeoMath.evaluateZone(
            phoneLat = 31.23405, phoneLng = 121.47000, accuracyM = 20f, ageMs = 5_000L,
            gateLat = 31.23000, gateLng = 121.47000, radiusM = 300
        )
        assertEquals(GeoZone.FAR, far.zone)

        // Drift guard: ~333m away with 80m accuracy -> effective 253m <= 300m -> stays NEAR
        val driftSafe = GeoMath.evaluateZone(
            phoneLat = 31.23300, phoneLng = 121.47000, accuracyM = 80f, ageMs = 5_000L,
            gateLat = 31.23000, gateLng = 121.47000, radiusM = 300
        )
        assertEquals(GeoZone.NEAR, driftSafe.zone)

        // Stale fix (> 5 min) -> UNKNOWN
        val stale = GeoMath.evaluateZone(
            phoneLat = 31.25000, phoneLng = 121.47000, accuracyM = 10f, ageMs = 6 * 60_000L,
            gateLat = 31.23000, gateLng = 121.47000, radiusM = 300
        )
        assertEquals(GeoZone.UNKNOWN, stale.zone)

        // Poor accuracy (> 1000m) -> UNKNOWN
        val badAcc = GeoMath.evaluateZone(
            phoneLat = 31.25000, phoneLng = 121.47000, accuracyM = 1200f, ageMs = 1_000L,
            gateLat = 31.23000, gateLng = 121.47000, radiusM = 300
        )
        assertEquals(GeoZone.UNKNOWN, badAcc.zone)

        // Missing gate coords -> UNKNOWN
        val unset = GeoMath.evaluateZone(
            phoneLat = 31.25000, phoneLng = 121.47000, accuracyM = 10f, ageMs = 1_000L,
            gateLat = null, gateLng = null, radiusM = 300
        )
        assertEquals(GeoZone.UNKNOWN, unset.zone)
    }

    @Test
    fun shareToken_remoteTunnelAndGpsRoundTrip() {
        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val full = ShareToken(
            v = 1,
            deviceId = "844693E6F7E0",
            slotId = 2,
            role = KeyRole.USER,
            name = "家人远程",
            keyB64 = keyB64,
            ip = "192.168.0.19",
            host = "mjgate.local",
            remoteUrl = "https://gate.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "AbCdEfGhIjKlMnOpQrStUvWxYz012345",
            cfAccessClientId = "cid-test",
            cfAccessClientSecret = "csec-test",
            gateLat = 31.2304167,
            gateLng = 121.4737012,
            geofenceRadiusM = 500
        )
        val encoded = full.encode()
        // Default header X-Gate-Key should be omitted from JSON for compactness
        val rawJson = String(Base64Codec.decodeUrl(encoded.removePrefix(ShareToken.PREFIX)), Charsets.UTF_8)
        assertTrue(!rawJson.contains("\"rhn\""))
        val dec = ShareToken.decode(encoded)
        assertEquals("https://gate.example.com", dec.remoteUrl)
        assertNull(dec.remoteHeaderName)
        assertEquals("AbCdEfGhIjKlMnOpQrStUvWxYz012345", dec.remoteHeaderValue)
        assertEquals("cid-test", dec.cfAccessClientId)
        assertEquals("csec-test", dec.cfAccessClientSecret)
        assertEquals(31.23042, dec.gateLat!!, 0.00001)
        assertEquals(121.47370, dec.gateLng!!, 0.00001)
        assertEquals(500, dec.geofenceRadiusM)

        // Custom header name is preserved
        val customHdr = full.copy(remoteHeaderName = "X-My-Door")
        assertEquals("X-My-Door", ShareToken.decode(customHdr.encode()).remoteHeaderName)

        // Invalid lat/lng stripped cleanly on decode
        val badGeoJson = """{"v":1,"id":"844693E6F7E0","s":1,"r":"U","n":"BadGeo","k":"$keyB64","lat":120.5,"lng":200.0,"rad":300}"""
        val badGeoTok = ShareToken.PREFIX + Base64Codec.encodeUrlNoPad(badGeoJson.toByteArray(Charsets.UTF_8))
        val badGeoDec = ShareToken.decode(badGeoTok)
        assertNull(badGeoDec.gateLat)
        assertNull(badGeoDec.gateLng)
        assertNull(badGeoDec.geofenceRadiusM)
    }

    @Test
    fun transportModeAndProfileV13Migration() {
        assertEquals(TransportMode.REMOTE, TransportMode.parse("HA"))
        assertEquals(TransportMode.REMOTE, TransportMode.parse("REMOTE"))
        assertEquals(TransportMode.AUTO, TransportMode.parse("UNKNOWN"))

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val profile = GateDeviceProfile(
            id = "844693E6F7E0_0",
            displayName = "大门",
            deviceId = "844693E6F7E0",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyB64 = keyB64,
            remoteUrl = "https://gate.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "SecretEdgeKey12345678901234567890",
            cfAccessClientId = "cf-id",
            cfAccessClientSecret = "cf-secret",
            gateLat = 3.13900,
            gateLng = 101.68690,
            geofenceRadiusM = 99999 // clamped to 5000
        )
        val roundTrip = GateDeviceProfile.fromJson(profile.toJson())
        assertEquals("https://gate.example.com", roundTrip.remoteUrl)
        assertEquals("SecretEdgeKey12345678901234567890", roundTrip.remoteHeaderValue)
        assertEquals(5000, roundTrip.geofenceRadiusM)
        assertTrue(roundTrip.hasGateLocation())
        assertTrue(roundTrip.hasRemoteConfig())

        // Legacy JSON containing old haUrl/haToken loads cleanly with defaults
        val legacyJson = profile.toJson().apply {
            remove("remoteUrl")
            remove("remoteHeaderName")
            remove("remoteHeaderValue")
            remove("cfAccessClientId")
            remove("cfAccessClientSecret")
            remove("gateLat")
            remove("gateLng")
            remove("geofenceRadiusM")
            put("haUrl", "https://old-ha.example.com")
            put("haToken", "old-token")
        }
        val migrated = GateDeviceProfile.fromJson(legacyJson)
        assertEquals("", migrated.remoteUrl)
        assertEquals(GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M, migrated.geofenceRadiusM)
        assertNull(migrated.gateLat)
        assertEquals(GateDeviceProfile.DEFAULT_REMOTE_HEADER, migrated.remoteHeaderName)
    }

    @Test
    fun remoteCaBundle_containsSixOfficialRoots() {
        val candidates = listOf(
            File("src/main/res/raw/remote_ca_bundle.pem"),
            File("app/src/main/res/raw/remote_ca_bundle.pem")
        )
        val bundle = candidates.firstOrNull { it.exists() }
        assertNotNull("remote_ca_bundle.pem must exist", bundle)
        val cf = CertificateFactory.getInstance("X.509")
        val certs = bundle!!.inputStream().use { cf.generateCertificates(it).filterIsInstance<X509Certificate>() }
        assertTrue("Expected >= 6 root CAs, got ${certs.size}", certs.size >= 6)
        val subjects = certs.joinToString(" | ") { it.subjectX500Principal.name }
        assertTrue("Missing ISRG Root X1: $subjects", subjects.contains("ISRG Root X1"))
        assertTrue("Missing GTS Root R1: $subjects", subjects.contains("GTS Root R1"))
        assertTrue("Missing GTS Root R4: $subjects", subjects.contains("GTS Root R4"))
        assertTrue("Missing SSL.com root: $subjects", subjects.contains("SSL.com"))
    }

    @Test
    fun networkDirtyChecker_incrementalAndUnsyncedGuard() {
        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val profile = GateDeviceProfile(
            id = "844693E6F7E0_0",
            displayName = "大门",
            deviceId = "844693E6F7E0",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyB64 = keyB64,
            staticIp = "192.168.0.19",
            mdnsHost = "mjgate.local",
            apSsid = "MJGate-F7E0",
            remoteUrl = "https://gate.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "old-secret-32"
        )
        val loadedNet = NetConfigModel(
            wifiEnabled = true,
            staSsid = "HomeWiFi",
            staIp = "192.168.0.19",
            useStaticIp = true,
            staticIp = "192.168.0.19",
            staticGw = "192.168.0.1",
            staticMask = "255.255.255.0",
            staticDns = "192.168.0.1",
            apSsid = "MJGate-F7E0",
            apAlwaysOn = false,
            apOfflineDelaySec = 60,
            mdnsHost = "mjgate.local"
        )
        val loadedMqtt = MqttConfigModel(
            enabled = true,
            connected = true,
            host = "192.168.0.10",
            port = 1883,
            user = "mqttuser",
            topicPrefix = "mjgate"
        )
        val baseForm = NetworkFormState(
            wifiEnabled = true,
            wifiSsid = "HomeWiFi",
            wifiPass = "",
            dhcp = false,
            ip = "192.168.0.19",
            gw = "192.168.0.1",
            mask = "255.255.255.0",
            mdns = "mjgate.local",
            apSsid = "MJGate-F7E0",
            apPass = "",
            apAlwaysOn = false,
            apOfflineDelaySec = 60,
            mqttEnabled = true,
            mqttHost = "192.168.0.10",
            mqttPort = 1883,
            mqttUser = "mqttuser",
            mqttPass = "",
            mqttPrefix = "mjgate",
            remoteUrl = "https://gate.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "old-secret-32"
        )

        // (a) No change
        val none = NetworkDirtyChecker.compute(profile, loadedNet, loadedMqtt, baseForm, baseForm)
        assertFalse(none.hasAnyChange)

        // (b) Remote-only edit -> only localChanged == true
        val remoteOnly = NetworkDirtyChecker.compute(
            profile, loadedNet, loadedMqtt, baseForm,
            baseForm.copy(remoteUrl = "https://new-gate.example.com")
        )
        assertTrue(remoteOnly.localChanged)
        assertFalse(remoteOnly.netDeviceChanged)
        assertFalse(remoteOnly.mqttDeviceChanged)
        assertFalse(remoteOnly.deviceAttemptedWhileUnsynced)

        // (c) Hardware edit while unsynced (loadedNet == null) -> blocked safely
        val unsynced = NetworkDirtyChecker.compute(
            profile, null, null, baseForm,
            baseForm.copy(wifiSsid = "OtherWiFi")
        )
        assertTrue(unsynced.deviceAttemptedWhileUnsynced)
        assertFalse(unsynced.netDeviceChanged)
        assertFalse(unsynced.mqttDeviceChanged)

        // (d) MQTT-only edit after sync -> only mqttDeviceChanged == true
        val mqttOnly = NetworkDirtyChecker.compute(
            profile, loadedNet, loadedMqtt, baseForm,
            baseForm.copy(mqttHost = "192.168.0.20")
        )
        assertFalse(mqttOnly.localChanged)
        assertFalse(mqttOnly.netDeviceChanged)
        assertTrue(mqttOnly.mqttDeviceChanged)
        assertFalse(mqttOnly.deviceAttemptedWhileUnsynced)
    }

    @Test
    fun relayDirtyChecker_channelIconAndUnsyncedGuard() {
        val ch1 = RelayChannelConfig(1, "大门", RelayMode.INCHING, 500, 800, 0, 250, 60, PowerPolicy.FORCE_OFF)
        val ch2 = RelayChannelConfig(2, "单扇门", RelayMode.INCHING, 500, 800, 0, 250, 60, PowerPolicy.FORCE_OFF)
        val lk = LinkageConfig(false, 1, 2, 1500, 30)
        val loaded = RelayAllConfig(listOf(ch1, ch2), lk)
        val icons = "gate_double" to "gate_single"
        val styles = ButtonCircleStyle.WHITE to ButtonCircleStyle.WHITE

        // (a) Icon-only edit -> 0ms local save only
        val iconOnly = RelayDirtyChecker.compute(
            loaded, icons, styles, listOf(ch1, ch2), lk,
            listOf(ch1, ch2), lk, "barrier" to "gate_single", styles
        )
        assertTrue(iconOnly.iconChanged)
        assertFalse(iconOnly.ch1Changed)
        assertFalse(iconOnly.ch2Changed)
        assertFalse(iconOnly.linkageChanged)
        assertFalse(iconOnly.deviceAttemptedWhileUnsynced)

        // (a2) Style-only edit -> 0ms local save only
        val styleOnly = RelayDirtyChecker.compute(
            loaded, icons, styles, listOf(ch1, ch2), lk,
            listOf(ch1, ch2), lk, icons, ButtonCircleStyle.WHITE to ButtonCircleStyle.DARK
        )
        assertTrue(styleOnly.iconChanged)
        assertFalse(styleOnly.ch1Changed)
        assertFalse(styleOnly.deviceAttemptedWhileUnsynced)

        // (b) CH1-only edit -> only ch1Changed == true
        val ch1Only = RelayDirtyChecker.compute(
            loaded, icons, styles, listOf(ch1, ch2), lk,
            listOf(ch1.copy(inchingMs = 1000), ch2), lk, icons, styles
        )
        assertFalse(ch1Only.iconChanged)
        assertTrue(ch1Only.ch1Changed)
        assertFalse(ch1Only.ch2Changed)
        assertFalse(ch1Only.linkageChanged)

        // (c) Hardware edit while loadedConfig == null -> blocked safely
        val unsynced = RelayDirtyChecker.compute(
            null, icons, styles, listOf(ch1, ch2), lk,
            listOf(ch1, ch2.copy(mode = RelayMode.LATCH)), lk, icons, styles
        )
        assertTrue(unsynced.deviceAttemptedWhileUnsynced)
        assertFalse(unsynced.ch1Changed)
        assertFalse(unsynced.ch2Changed)
    }

    @Test
    fun go2RtcClient_urlAndHeaderBuilders() {
        assertEquals("http://192.168.0.250:1984", Go2RtcClient.cleanBaseUrl("192.168.0.250:1984/", "http"))
        assertEquals("https://cam.example.com", Go2RtcClient.cleanBaseUrl("cam.example.com/", "https"))
        assertEquals(
            "http://192.168.0.250:1984/api/frame.jpeg?src=gate_sd",
            Go2RtcClient.buildFrameUrl("http://192.168.0.250:1984", "gate_sd")
        )
        assertEquals(
            "https://cam.example.com/api/stream.mp4?src=gate+hd",
            Go2RtcClient.buildMp4StreamUrl("https://cam.example.com/", "gate hd")
        )
        assertEquals(
            "http://192.168.0.250:1984/api/streams",
            Go2RtcClient.buildStreamsListUrl("http://192.168.0.250:1984/")
        )

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val profileReuse = GateDeviceProfile(
            id = "844693E6F7E0_0",
            displayName = "大门",
            deviceId = "844693E6F7E0",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyB64 = keyB64,
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "gate-secret-32",
            cfAccessClientId = "cf-id",
            cfAccessClientSecret = "cf-secret",
            camLanUrl = "http://192.168.0.250:1984",
            camRemoteUrl = "https://cam.example.com",
            camStreamSd = "gate_sd",
            camStreamHd = "gate_hd",
            camReuseGateAuth = true
        )
        val reusedHeaders = Go2RtcClient.buildHeaders(profileReuse, isRemote = true)
        assertEquals("gate-secret-32", reusedHeaders["X-Gate-Key"])
        assertEquals("cf-id", reusedHeaders["CF-Access-Client-Id"])
        assertEquals("cf-secret", reusedHeaders["CF-Access-Client-Secret"])
        assertNull(reusedHeaders["Authorization"])

        val lanHeaders = Go2RtcClient.buildHeaders(profileReuse, isRemote = false)
        assertTrue(lanHeaders.isEmpty())

        val profileCustom = profileReuse.copy(
            camReuseGateAuth = false,
            camHeaderName = "X-Cam-Key",
            camHeaderValue = "cam-secret-32",
            camBasicUser = "viewer",
            camBasicPass = "pass123"
        )
        val customHeaders = Go2RtcClient.buildHeaders(profileCustom, isRemote = true)
        assertEquals("cam-secret-32", customHeaders["X-Cam-Key"])
        assertEquals("gate-secret-32", customHeaders["X-Gate-Key"])
        val expectedBasic = "Basic " + Base64Codec.encode("viewer:pass123".toByteArray(Charsets.UTF_8))
        assertEquals(expectedBasic, customHeaders["Authorization"])
    }

    @Test
    fun shareToken_cameraBundleAndLegacyCompatibility() {
        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val rich = ShareToken(
            v = 1,
            deviceId = "844693E6F7E0",
            slotId = 4,
            role = KeyRole.USER,
            name = "手机",
            keyB64 = keyB64,
            camLanUrl = "http://192.168.0.250:1984",
            camRemoteUrl = "https://cam.example.com",
            camStreamSd = "gate_sd",
            camStreamHd = "gate_hd",
            camHeaderName = "X-Cam-Key",
            camHeaderValue = "cam-secret-val",
            camReuseGateAuth = false,
            camBasicUser = "u1",
            camBasicPass = "p1"
        )
        val encoded = rich.encode()
        val decoded = ShareToken.decode(encoded)
        assertEquals(rich.camLanUrl, decoded.camLanUrl)
        assertEquals(rich.camRemoteUrl, decoded.camRemoteUrl)
        assertEquals(rich.camStreamSd, decoded.camStreamSd)
        assertEquals(rich.camStreamHd, decoded.camStreamHd)
        assertEquals(rich.camHeaderName, decoded.camHeaderName)
        assertEquals(rich.camHeaderValue, decoded.camHeaderValue)
        assertFalse(decoded.camReuseGateAuth)
        assertEquals("u1", decoded.camBasicUser)
        assertEquals("p1", decoded.camBasicPass)

        // Legacy token without camera fields decodes cleanly with nulls and reuse=true
        val legacyJson = """{"v":1,"id":"844693E6F7E0","s":1,"r":"U","n":"Legacy","k":"$keyB64"}"""
        val legacyTok = ShareToken.PREFIX + Base64Codec.encodeUrlNoPad(legacyJson.toByteArray(Charsets.UTF_8))
        val legacyDec = ShareToken.decode(legacyTok)
        assertNull(legacyDec.camLanUrl)
        assertNull(legacyDec.camRemoteUrl)
        assertNull(legacyDec.camStreamSd)
        assertTrue(legacyDec.camReuseGateAuth)
    }

    @Test
    fun zoomMath_scalePanAndAspectFit() {
        assertEquals(1f, ZoomMath.clampScale(0.2f, 1f, 4f), 0.001f)
        assertEquals(4f, ZoomMath.clampScale(9f, 1f, 4f), 0.001f)
        assertEquals(2.5f, ZoomMath.clampScale(2.5f, 1f, 5f), 0.001f)

        assertEquals(0f, ZoomMath.clampTranslation(120f, 800f, 1000f), 0.001f)
        assertEquals(250f, ZoomMath.clampTranslation(999f, 1500f, 1000f), 0.001f)
        assertEquals(-250f, ZoomMath.clampTranslation(-999f, 1500f, 1000f), 0.001f)

        val (fitW1, fitH1) = ZoomMath.computeFitDimensions(1920, 1080, 1000, 1000)
        assertEquals(1000f, fitW1, 0.5f)
        assertEquals(562.5f, fitH1, 0.5f)

        val (fitW2, fitH2) = ZoomMath.computeFitDimensions(1080, 1920, 1600, 900)
        assertEquals(900f, fitH2, 0.5f)
        assertEquals(506.25f, fitW2, 0.5f)

        val (fitWDef, fitHDef) = ZoomMath.computeFitDimensions(0, 0, 1600, 900)
        assertEquals(1600f, fitWDef, 0.5f)
        assertEquals(900f, fitHDef, 0.5f)
    }

    @Test
    fun bleNameValidator_andDirtyChecker() {
        assertNull(BleNameValidator.validate(""))
        assertNull(BleNameValidator.validate("MyGate-01"))
        assertNull(BleNameValidator.validate("12345678901234567890123")) // exact 23B
        assertNotNull(BleNameValidator.validate("123456789012345678901234")) // 24B
        assertNull(BleNameValidator.validate("前院门控")) // 4 * 3 = 12B UTF-8
        assertNotNull(BleNameValidator.validate("前院电动大铁门门控")) // 8 * 3 = 24B UTF-8
        assertNotNull(BleNameValidator.validate("Gate\nName"))
        assertNotNull(BleNameValidator.validate("Gate\u007F"))

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val profile = GateDeviceProfile(
            id = "844693E6F7E0_0", displayName = "大门", deviceId = "844693E6F7E0",
            slotId = 0, role = KeyRole.ADMIN, keyB64 = keyB64
        )
        val loadedNet = NetConfigModel(
            wifiEnabled = true, staSsid = "Home", staIp = "192.168.0.19",
            useStaticIp = false, staticIp = "", staticGw = "", staticMask = "255.255.255.0",
            staticDns = "", apSsid = "MJGate-F7E0", apAlwaysOn = false,
            apOfflineDelaySec = 20, mdnsHost = "mjgate", bleName = "MJGate-F7E0"
        )
        val loadedMqtt = MqttConfigModel(false, false, "", 1883, "", "mjgate")
        val baseForm = NetworkFormState(
            wifiEnabled = true, wifiSsid = "Home", dhcp = true,
            mask = "255.255.255.0", mdns = "mjgate", apSsid = "MJGate-F7E0",
            apOfflineDelaySec = 20, bleName = "MJGate-F7E0"
        )
        val same = NetworkDirtyChecker.compute(profile, loadedNet, loadedMqtt, baseForm, baseForm)
        assertFalse(same.netDeviceChanged)
        val renamed = NetworkDirtyChecker.compute(
            profile, loadedNet, loadedMqtt, baseForm,
            baseForm.copy(bleName = "FrontGate")
        )
        assertTrue(renamed.netDeviceChanged)
        assertFalse(renamed.mqttDeviceChanged)
    }

    @Test
    fun reverseShareProtocol_largeTokenRoundTripAndSecurityRejects() {
        val ips = ReverseSharePayload.sortCandidateIpv4s(
            listOf("127.0.0.1", "169.254.1.2", "172.20.10.2", "192.168.43.88", "10.0.0.5", "192.168.43.88")
        )
        assertEquals(listOf("192.168.43.88", "10.0.0.5", "172.20.10.2"), ips)

        val session = ReverseSharePayload.createSession(port = 45678, candidateIps = ips)
        val qr = session.encode()
        assertTrue(qr.startsWith(ReverseSharePayload.PREFIX))
        val decodedSession = ReverseSharePayload.decode(" $qr \n")
        assertEquals(session, decodedSession)

        // Build a large >1KB MJG1 token containing full remote + camera + AP bundle
        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val bigToken = ShareToken(
            deviceId = "844693E6F7E0", slotId = 5, role = KeyRole.USER, name = "车载大屏",
            keyB64 = keyB64, ip = "192.168.0.19", apSsid = "MJGate-F7E0", apPass = "LongApPass12345",
            displayName = "A".repeat(260),
            remoteUrl = "https://gate.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "R".repeat(64),
            cfAccessClientId = "C".repeat(64),
            cfAccessClientSecret = "S".repeat(64),
            camLanUrl = "http://192.168.0.250:1984",
            camRemoteUrl = "https://cam.example.com",
            camStreamSd = "stream_sub",
            camStreamHd = "stream_main",
            camReuseGateAuth = false,
            camHeaderName = "X-Cam-Key",
            camHeaderValue = "K".repeat(64),
            camBasicUser = "viewer",
            camBasicPass = "P".repeat(48)
        ).encode()

        val nonce = GateCrypto.hexToBytes("0102030405060708090a0b0c")
        val pushFrame = ReverseSharePayload.sealPushFrame(session, bigToken, nonce)
        assertTrue("Expected frame > 1088B, got ${pushFrame.size}", pushFrame.size > GateCrypto.MAX_FRAME_LEN)
        assertTrue(pushFrame.size <= ReverseSharePayload.MAX_SHARE_FRAME_LEN)

        val (openedTok, openedNonce) = ReverseSharePayload.openPushFrame(decodedSession, pushFrame)
        assertEquals(bigToken, openedTok)
        assertArrayEquals(nonce, openedNonce)

        val ack = ReverseSharePayload.sealAckFrame(decodedSession, openedNonce)
        assertTrue(ReverseSharePayload.verifyAckFrame(session, ack, nonce))

        // Reject wrong key / session
        val otherSession = ReverseSharePayload.createSession(port = 45678, candidateIps = ips)
        try {
            ReverseSharePayload.openPushFrame(otherSession, pushFrame)
            fail("Expected rejection on wrong session key")
        } catch (_: Exception) {
        }

        // Reject wrong request nonce on ACK
        val badNonce = nonce.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        try {
            ReverseSharePayload.verifyAckFrame(session, ack, badNonce)
            fail("Expected rejection on mismatched ACK nonce")
        } catch (_: SecurityException) {
        }
    }

    @Test
    fun bleShareProtocol_pinAuthLargeChunkedRoundTripAndLockMarkers() {
        val pin = BleShareProtocol.generateSessionPin()
        assertEquals(6, pin.length)
        assertTrue(pin.all { it in '0'..'9' })

        val nonce = BleShareProtocol.generateNonce()
        val pkt = BleShareProtocol.buildNoncePacket(nonce)
        assertEquals(13, pkt.size)
        assertArrayEquals(nonce, BleShareProtocol.parseNoncePacket(pkt))

        val req = BleShareProtocol.sealPullRequest(pin, nonce)
        assertTrue(BleShareProtocol.verifyPullRequest(pin, nonce, req))
        assertFalse(BleShareProtocol.verifyPullRequest("000000", nonce, req))

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val bigToken = ShareToken(
            deviceId = "844693E6F7E0", slotId = 6, role = KeyRole.USER, name = "CarBLE",
            keyB64 = keyB64, ip = "192.168.0.19", apSsid = "MJGate-F7E0", apPass = "LongApPass12345",
            displayName = "B".repeat(900),
            camLanUrl = "http://192.168.0.250:1984",
            camStreamSd = "sub", camStreamHd = "hd"
        ).encode()

        val respFrame = BleShareProtocol.sealTokenResponse(pin, nonce, bigToken)
        assertTrue(respFrame.size > GateCrypto.MAX_FRAME_LEN)
        assertTrue(respFrame.size <= BleShareProtocol.MAX_SHARE_FRAME_LEN)

        for (mtu in listOf(23, 247)) {
            val chunks = BleChunker.chunk(respFrame, mtu)
            val reassembler = BleChunker.BleReassembler(BleShareProtocol.MAX_SHARE_FRAME_LEN)
            var out: ByteArray? = null
            for (c in chunks) {
                reassembler.feed(c)?.let { out = it }
            }
            assertNotNull(out)
            assertEquals(bigToken, BleShareProtocol.openVerifiedTokenResponse(pin, nonce, out!!))
        }

        val badMarker = BleShareProtocol.makeAuthFailedMarker(3)
        assertEquals(BleShareProtocol.CTRL_AUTH_FAILED, badMarker[0])
        assertEquals(3, badMarker[1].toInt() and 0xFF)
        assertEquals(BleShareProtocol.CTRL_LOCKED, BleShareProtocol.makeLockedMarker()[0])
    }

    @Test
    fun snapshotCache_hashPrivacyAndSampleSize() {
        val h1 = CameraSnapshotCache.cacheKeyHash("844693E6F7E0_0", "cw500_sub")
        val h2 = CameraSnapshotCache.cacheKeyHash("844693E6F7E0_0", "cw500_sub")
        val h3 = CameraSnapshotCache.cacheKeyHash("844693E6F7E0_0", "cw500")
        assertEquals(24, h1.length)
        assertEquals(h1, h2)
        assertTrue(h1 != h3)
        assertFalse(h1.contains("844693"))
        assertFalse(h1.contains("cw500"))

        assertEquals(1, CameraSnapshotCache.computeSampleSize(640, 360, 1280))
        assertEquals(1, CameraSnapshotCache.computeSampleSize(1280, 720, 1280))
        assertEquals(2, CameraSnapshotCache.computeSampleSize(1920, 1080, 1280))
        assertEquals(4, CameraSnapshotCache.computeSampleSize(2880, 1620, 1280))
    }

    @Test
    fun classicBtShareProtocol_framingAndLimits() {
        val payloads = listOf(
            byteArrayOf(0x01),
            "hello-classic-bt".toByteArray(Charsets.UTF_8),
            ByteArray(2400) { (it * 13 and 0xFF).toByte() }
        )
        val bos = java.io.ByteArrayOutputStream()
        for (p in payloads) ClassicBtShareProtocol.writePacket(bos, p)
        val bis = java.io.ByteArrayInputStream(bos.toByteArray())
        for (p in payloads) assertArrayEquals(p, ClassicBtShareProtocol.readPacket(bis))

        // Reject oversized packet header (> 8192 bytes)
        val badLen = byteArrayOf(0x01, 0x20, 0x00, 0x00) // 8193 LE
        try {
            ClassicBtShareProtocol.readPacket(java.io.ByteArrayInputStream(badLen))
            fail("Expected IOException for oversized packet")
        } catch (_: java.io.IOException) {
        }

        // Reject truncated stream
        val trunc = byteArrayOf(0x10, 0x00, 0x00, 0x00, 0xAA.toByte(), 0xBB.toByte())
        try {
            ClassicBtShareProtocol.readPacket(java.io.ByteArrayInputStream(trunc))
            fail("Expected EOFException for truncated packet")
        } catch (_: java.io.EOFException) {
        }
    }

    @Test
    fun bleAdParser_matchesUuidMfrMacAndServiceData() {
        // Build ESP32 primary + scan response AD bytes matching ble_service.cpp
        val svcLe = byteArrayOf(
            0x45, 0x54, 0x41, 0x47, 0x32, 0x50, 0x45, 0x94.toByte(),
            0x41, 0x47, 0x4A, 0x4D, 0x01, 0x00, 0x9A.toByte(), 0x7B
        )
        val customName = "MyCustomGate".toByteArray(Charsets.UTF_8)
        val bos = java.io.ByteArrayOutputStream()
        // Flags
        bos.write(byteArrayOf(0x02, 0x01, 0x06))
        // Complete 128-bit UUID
        bos.write(byteArrayOf(0x11, 0x07))
        bos.write(svcLe)
        // Manufacturer Data: 0xFFFF + 84:46:93:E6:F7:E0
        bos.write(byteArrayOf(0x09, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        bos.write(GateCrypto.hexToBytes("844693E6F7E0"))
        // Scan response Complete Local Name (renamed!)
        bos.write(byteArrayOf((customName.size + 1).toByte(), 0x09))
        bos.write(customName)
        // 16-bit Service Data 0x4D4A: proto=0x01, status_flags=0x41
        bos.write(byteArrayOf(0x05, 0x16, 0x4A, 0x4D, 0x01, 0x41))

        val parsed = BleAdParser.parse(bos.toByteArray())
        assertTrue(parsed.serviceUuids128.contains(java.util.UUID.fromString("7b9a0001-4d4a-4741-9445-503247415445")))
        assertEquals("844693E6F7E0", parsed.mfrMacHex)
        assertEquals("MyCustomGate", parsed.localName)
        assertEquals(0x41, parsed.statusFlags)
    }

    @Test
    fun geoMath_carHeadUnitClockSkewAndMissingAccuracy() {
        assertEquals(0L, GeoMath.normalizeFixAgeMs(100_000L, 105_000L)) // -5s skew -> fresh 0ms
        assertEquals(10_000L, GeoMath.normalizeFixAgeMs(100_000L, 90_000L))
        assertNull(GeoMath.normalizeFixAgeMs(100_000L, 200_000L)) // -100s -> invalid
        assertNull(GeoMath.normalizeFixAgeMs(100_000L, 0L))

        assertEquals(GeoMath.DEFAULT_UNKNOWN_ACCURACY_M, GeoMath.normalizeAccuracyM(false, 0f), 0.001f)
        assertEquals(GeoMath.DEFAULT_UNKNOWN_ACCURACY_M, GeoMath.normalizeAccuracyM(true, 0f), 0.001f)
        assertEquals(12.5f, GeoMath.normalizeAccuracyM(true, 12.5f), 0.001f)
    }

    @Test
    fun gateBroadcastAuth_failClosedAndRandomToken() {
        // Blank expected or blank given MUST fail closed
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken("", ""))
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken("   ", "abc"))
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken(null, "abc"))
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken("secret123", ""))
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken("secret123", null))
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken("secret123", "secret124"))
        assertTrue(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken("secret123", "secret123"))

        val gen1 = com.mjgate.receiver.GateBroadcastAuth.generateRandomToken(24)
        val gen2 = com.mjgate.receiver.GateBroadcastAuth.generateRandomToken(24)
        assertEquals(24, gen1.length)
        assertTrue(gen1 != gen2)
        assertTrue(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken(gen1, gen1))
        assertFalse(com.mjgate.receiver.GateBroadcastAuth.verifyExternalToken(gen1, gen2))
    }

    @Test
    fun proximityPresenceTracker_instantShowContinuousAndTwoMissHide() {
        val tracker = com.mjgate.service.ProximityPresenceTracker(hideAfterMisses = 2)
        assertFalse(tracker.isVisible())
        assertFalse(tracker.update(false))
        // Immediately appears on first in-range hit
        assertTrue(tracker.update(true))
        // Stays continuously visible while in range (no cooldown)
        assertTrue(tracker.update(true))
        assertTrue(tracker.update(true))
        // Single transient miss keeps it visible (debounce)
        assertTrue(tracker.update(false))
        // Re-entering resets miss counter
        assertTrue(tracker.update(true))
        assertTrue(tracker.update(false))
        // Second consecutive miss hides it
        assertFalse(tracker.update(false))
        assertFalse(tracker.isVisible())
    }

    @Test
    fun otaPollEvaluator_progressTerminalAndDisconnectReboot() {
        val dl = OtaPollEvaluator.evaluate(OtaStatusModel("1.0.4", "ota_0", false, "DOWNLOADING", 42, ""))
        assertEquals(OtaPollAction.CONTINUE, dl.action)
        assertEquals(42, dl.progress)

        val done = OtaPollEvaluator.evaluate(OtaStatusModel("1.0.5", "ota_1", true, "DONE", 100, ""))
        assertEquals(OtaPollAction.SUCCESS_REBOOTING, done.action)
        assertEquals(100, done.progress)

        val err = OtaPollEvaluator.evaluate(OtaStatusModel("1.0.4", "ota_0", false, "ERROR", 35, "sha256 mismatch"))
        assertEquals(OtaPollAction.FAILED, err.action)
        assertTrue(err.displayStage.contains("sha256 mismatch"))

        assertFalse(OtaPollEvaluator.shouldTreatDisconnectAsReboot(30))
        assertTrue(OtaPollEvaluator.shouldTreatDisconnectAsReboot(80))
        assertTrue(OtaPollEvaluator.shouldTreatDisconnectAsReboot(95))
    }

    @Test
    fun buttonCircleStyle_defaultWhiteProfileAndShareTokenRoundTrip() {
        assertEquals(ButtonCircleStyle.WHITE, ButtonCircleStyle.parse(null))
        assertEquals(ButtonCircleStyle.WHITE, ButtonCircleStyle.parse("W"))
        assertEquals(ButtonCircleStyle.DARK, ButtonCircleStyle.parse("D"))

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val p = GateDeviceProfile(
            id = "844693E6F7E0_0",
            displayName = "大门",
            deviceId = "844693E6F7E0",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyB64 = keyB64
        )
        assertEquals(ButtonCircleStyle.WHITE, p.ch1Style)
        assertEquals(ButtonCircleStyle.WHITE, p.ch2Style)

        val custom = p.copy(ch1Style = ButtonCircleStyle.WHITE, ch2Style = ButtonCircleStyle.DARK)
        val rt = GateDeviceProfile.fromJson(custom.toJson())
        assertEquals(ButtonCircleStyle.WHITE, rt.ch1Style)
        assertEquals(ButtonCircleStyle.DARK, rt.ch2Style)

        // Legacy profile JSON without ch1Style/ch2Style defaults both to WHITE
        val legacyJson = custom.toJson().apply {
            remove("ch1Style")
            remove("ch2Style")
        }
        val legacy = GateDeviceProfile.fromJson(legacyJson)
        assertEquals(ButtonCircleStyle.WHITE, legacy.ch1Style)
        assertEquals(ButtonCircleStyle.WHITE, legacy.ch2Style)

        // ShareToken omits default WHITE ("W") and preserves DARK ("D")
        val tok = ShareToken(
            deviceId = "844693E6F7E0", slotId = 1, role = KeyRole.USER, name = "Guest", keyB64 = keyB64,
            ch1Style = ButtonCircleStyle.WHITE, ch2Style = ButtonCircleStyle.DARK
        )
        val encoded = tok.encode()
        val rawJson = String(Base64Codec.decodeUrl(encoded.removePrefix(ShareToken.PREFIX)), Charsets.UTF_8)
        assertFalse(rawJson.contains("\"s1\""))
        assertTrue(rawJson.contains("\"s2\":\"D\""))
        val dec = ShareToken.decode(encoded)
        assertNull(dec.ch1Style)
        assertEquals(ButtonCircleStyle.DARK, dec.ch2Style)
    }

    @Test
    fun backupCrypto_rfcVectorAndRoundTripTamperReject() {
        // RFC 7914 / standard PBKDF2-HMAC-SHA256 vector: ("password", "salt", c=1, dkLen=32)
        val dk1 = BackupCrypto.pbkdf2HmacSha256("password".toCharArray(), "salt".toByteArray(Charsets.UTF_8), 1, 32)
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            GateCrypto.bytesToHex(dk1).lowercase()
        )
        // c=2 vector
        val dk2 = BackupCrypto.pbkdf2HmacSha256("password".toCharArray(), "salt".toByteArray(Charsets.UTF_8), 2, 32)
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            GateCrypto.bytesToHex(dk2).lowercase()
        )

        val sample = """{"type":"mjgate_devices_only","v":1,"devices":[{"id":"844693E6F7E0_0"}]}"""
        // Use fast iterations inside JVM test (default 120_000 tested via short check too)
        val env = BackupCrypto.encryptBackup(sample, "StrongPass!9", iterations = 2_000)
        assertTrue(env.contains("\"MJGATE_BACKUP\""))
        assertFalse(env.contains("844693E6F7E0_0")) // plaintext never leaked
        assertEquals(sample, BackupCrypto.decryptBackup(env, "StrongPass!9"))

        // Reject wrong password
        try {
            BackupCrypto.decryptBackup(env, "WrongPass!9")
            fail("Expected SecurityException on wrong password")
        } catch (_: SecurityException) {
        }

        // Reject tampered ciphertext
        val tamperedJson = org.json.JSONObject(env)
        val ct = Base64Codec.decode(tamperedJson.getString("ct"))
        ct[0] = (ct[0].toInt() xor 0xFF).toByte()
        tamperedJson.put("ct", Base64Codec.encode(ct))
        try {
            BackupCrypto.decryptBackup(tamperedJson.toString(), "StrongPass!9")
            fail("Expected SecurityException on tampered ciphertext")
        } catch (_: SecurityException) {
        }

        // Reject too-short password
        try {
            BackupCrypto.encryptBackup(sample, "12345", iterations = 2_000)
            fail("Expected IllegalArgumentException for <6 char password")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun homeWifiEntry_andShareTokenRoundTrip() {
        assertEquals("", HomeWifiEntry.normalizeBssid("02:00:00:00:00:00"))
        assertEquals("", HomeWifiEntry.normalizeBssid("00:00:00:00:00:00"))
        assertEquals("AA:BB:CC:DD:EE:FF", HomeWifiEntry.normalizeBssid("aa-bb-cc-dd-ee-ff"))
        assertEquals("", HomeWifiEntry.normalizeSsid("<unknown ssid>"))
        assertEquals("Home_5G", HomeWifiEntry.normalizeSsid("\"Home_5G\""))

        val mesh = HomeWifiEntry.parseManualInput("HomeMesh")!!
        assertEquals("HomeMesh", mesh.ssid)
        assertEquals("", mesh.bssid)
        assertEquals("HomeMesh", mesh.toCompactWire())

        val hidden = HomeWifiEntry.parseManualInput("aa:bb:cc:11:22:33")!!
        assertEquals("", hidden.ssid)
        assertEquals("AA:BB:CC:11:22:33", hidden.bssid)
        assertEquals("|AA:BB:CC:11:22:33", hidden.toCompactWire())
        assertTrue(hidden.toDisplayLabel().contains("22:33"))

        val locked = HomeWifiEntry.create("Home_5G", "de:ad:be:ef:00:01")!!
        assertEquals("Home_5G|DE:AD:BE:EF:00:01", locked.toCompactWire())
        assertEquals(locked, HomeWifiEntry.fromCompactWire(locked.toCompactWire()))

        val deduped = HomeWifiEntry.mergeDedupe(listOf(mesh, locked, hidden, locked, mesh))
        assertEquals(3, deduped.size)

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val profile = GateDeviceProfile(
            id = "844693E6F7E0_0", displayName = "大门", deviceId = "844693E6F7E0",
            slotId = 0, role = KeyRole.ADMIN, keyB64 = keyB64, homeWifis = deduped
        )
        assertEquals(deduped, GateDeviceProfile.fromJson(profile.toJson()).homeWifis)

        val tok = ShareToken(
            deviceId = "844693E6F7E0", slotId = 1, role = KeyRole.USER, name = "Car",
            keyB64 = keyB64, homeWifis = deduped
        )
        val dec = ShareToken.decode(tok.encode())
        assertEquals(deduped, dec.homeWifis)

        // Legacy token without hw decodes cleanly as null
        val legacyJson = """{"v":1,"id":"844693E6F7E0","s":1,"r":"U","n":"Old","k":"$keyB64"}"""
        val legacyTok = ShareToken.PREFIX + Base64Codec.encodeUrlNoPad(legacyJson.toByteArray(Charsets.UTF_8))
        assertNull(ShareToken.decode(legacyTok).homeWifis)
    }

    @Test
    fun wifiProximityMatcher_connectedScanFreshnessRssiAndSdkPolicy() {
        val oldPolicy = WifiProximityMatcher.scanPolicyForSdk(23)
        assertEquals(6_000L, oldPolicy.minScanIntervalMs)
        assertEquals(12_000L, oldPolicy.maxResultAgeMs)

        val newPolicy = WifiProximityMatcher.scanPolicyForSdk(35)
        assertEquals(31_000L, newPolicy.minScanIntervalMs)
        assertEquals(36_000L, newPolicy.maxResultAgeMs)

        val rules = listOf(
            HomeWifiEntry(ssid = "MeshHome", bssid = ""),
            HomeWifiEntry(ssid = "Home_5G", bssid = "AA:BB:CC:DD:EE:01"),
            HomeWifiEntry(ssid = "", bssid = "11:22:33:44:55:66")
        )

        // Connected matches
        assertTrue(WifiProximityMatcher.matchesConnected(rules, "MJGate-F7E0", "MeshHome", ""))
        assertTrue(WifiProximityMatcher.matchesConnected(rules, "MJGate-F7E0", "MJGate-F7E0", ""))
        assertTrue(WifiProximityMatcher.matchesConnected(rules, "", "Home_5G", "AA:BB:CC:DD:EE:01"))
        // Collision protection: same SSID, wrong BSSID must NOT match locked rule!
        assertFalse(WifiProximityMatcher.matchesConnected(rules, "", "Home_5G", "AA:BB:CC:DD:EE:99"))
        // Hidden pure BSSID matches even with empty SSID
        assertTrue(WifiProximityMatcher.matchesConnected(rules, "", "", "11:22:33:44:55:66"))

        val nowMs = 100_000L
        // Fresh & strong hidden BSSID -> match
        assertTrue(
            WifiProximityMatcher.matchesFreshScan(
                rules, "",
                listOf(WifiObservation("", "11:22:33:44:55:66", -70, (nowMs - 4_000L) * 1000L)),
                nowElapsedMs = nowMs, maxAgeMs = 12_000L, minRssiDbm = -80
            )
        )
        // Stale scan (>12s on legacy policy) -> reject
        assertFalse(
            WifiProximityMatcher.matchesFreshScan(
                rules, "",
                listOf(WifiObservation("MeshHome", "99:88:77:66:55:44", -60, (nowMs - 15_000L) * 1000L)),
                nowElapsedMs = nowMs, maxAgeMs = 12_000L, minRssiDbm = -80
            )
        )
        // Weak signal (<-80 dBm) -> reject
        assertFalse(
            WifiProximityMatcher.matchesFreshScan(
                rules, "",
                listOf(WifiObservation("MeshHome", "99:88:77:66:55:44", -85, (nowMs - 2_000L) * 1000L)),
                nowElapsedMs = nowMs, maxAgeMs = 12_000L, minRssiDbm = -80
            )
        )
    }

    @Test
    fun appUpdateParser_githubAndVersionJsonAndAuthGuard() {
        assertEquals(
            "https://api.github.com/repos/Chuacx1314/MJGate/releases/latest",
            AppUpdateParser.normalizeCheckUrl("https://github.com/Chuacx1314/MJGate")
        )
        assertEquals(
            "https://api.github.com/repos/Chuacx1314/MJGate/releases/latest",
            AppUpdateParser.normalizeCheckUrl("https://github.com/Chuacx1314/MJGate/releases/")
        )
        assertEquals(
            "https://nas.example.com/mj/version.json",
            AppUpdateParser.normalizeCheckUrl("https://nas.example.com/mj/version.json")
        )

        // Same-origin auth isolation: NEVER leak remote gate headers to GitHub
        assertTrue(AppUpdateParser.isSameOrigin("https://gate.example.com/up/v.json", "https://gate.example.com/api"))
        assertFalse(AppUpdateParser.isSameOrigin("https://api.github.com/repos/Chuacx1314/MJGate/releases/latest", "https://gate.example.com"))
        assertFalse(AppUpdateParser.isSameOrigin("http://gate.example.com/v.json", "https://gate.example.com"))

        // GitHub Releases API parsing (prefers *release*.apk + extracts sha256 digest)
        val sha = "a".repeat(64)
        val ghBody = """
            {
              "tag_name": "v2.3.0",
              "body": "新增功能说明",
              "assets": [
                {"name": "app-debug.apk", "browser_download_url": "https://github.com/Chuacx1314/MJGate/releases/download/v2.3.0/app-debug.apk"},
                {"name": "MJGate-v2.3.0-release.apk", "browser_download_url": "https://github.com/Chuacx1314/MJGate/releases/download/v2.3.0/MJGate-v2.3.0-release.apk", "digest": "sha256:$sha"}
              ]
            }
        """.trimIndent()
        val ghInfo = AppUpdateParser.parseReleaseJson("https://api.github.com/repos/Chuacx1314/MJGate/releases/latest", ghBody)
        assertEquals("2.3.0", ghInfo.versionName)
        assertTrue(ghInfo.apkUrl.endsWith("MJGate-v2.3.0-release.apk"))
        assertEquals(sha, ghInfo.sha256)
        assertTrue(AppUpdateParser.isNewerThan(ghInfo, 17, "2.2.0"))
        assertFalse(AppUpdateParser.isNewerThan(ghInfo, 17, "2.3.0"))
        assertFalse(AppUpdateParser.isNewerThan(ghInfo, 17, "2.3.1"))

        // Self-hosted version.json with relative apkUrl
        val selfBody = """{"versionCode":18,"versionName":"2.2.1","apkUrl":"MJGate-v2.2.1-release.apk","sha256":"${"b".repeat(64)}","changelog":"fix"}"""
        val selfInfo = AppUpdateParser.parseReleaseJson("https://nas.example.com/mj/version.json", selfBody)
        assertEquals(18, selfInfo.versionCode)
        assertEquals("https://nas.example.com/mj/MJGate-v2.2.1-release.apk", selfInfo.apkUrl)
        assertTrue(AppUpdateParser.isNewerThan(selfInfo, 17, "2.2.0"))
        assertFalse(AppUpdateParser.isNewerThan(selfInfo, 18, "2.2.1"))
    }

    @Test
    fun bleTimingProfile_legacyAndModernAndShareTokenUpd() {
        val legacy = BleTimingProfile.forSdk(23)
        assertTrue(legacy.skipMtuNegotiation)
        assertEquals(180L, legacy.postScanDelayMs)
        assertTrue(legacy.connectTimeoutMs >= 5000L)
        assertTrue(legacy.responseTimeoutMs >= 7000L)

        val modern = BleTimingProfile.forSdk(35)
        assertFalse(modern.skipMtuNegotiation)
        assertEquals(0L, modern.postScanDelayMs)
        assertEquals(800L, modern.mtuTimeoutMs)

        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val tok = ShareToken(
            deviceId = "844693E6F7E0", slotId = 1, role = KeyRole.USER, name = "Car",
            keyB64 = keyB64, updateUrl = "https://nas.example.com/mj/version.json"
        )
        assertEquals("https://nas.example.com/mj/version.json", ShareToken.decode(tok.encode()).updateUrl)
    }

    @Test
    fun v23_bootAutoStartPolicy_andFytKeepAlivePolicy() {
        // MY_PACKAGE_REPLACED restores active overlay on both phone & car
        assertEquals(
            BootActionDecision.RESTORE_UPGRADE,
            BootAutoStartPolicy.decide(BootAutoStartPolicy.ACTION_MY_PACKAGE_REPLACED, carModeEnabled = false, autoStartOnBoot = false, overlayMode = "PROXIMITY")
        )
        assertEquals(
            BootActionDecision.IGNORE,
            BootAutoStartPolicy.decide(BootAutoStartPolicy.ACTION_MY_PACKAGE_REPLACED, carModeEnabled = true, autoStartOnBoot = true, overlayMode = "OFF")
        )

        // Sleep actions notify ONLY in car mode when overlay active
        assertEquals(
            BootActionDecision.NOTIFY_SLEEP,
            BootAutoStartPolicy.decide("com.fyt.boot.ACCOFF", carModeEnabled = true, autoStartOnBoot = false, overlayMode = "PROXIMITY")
        )
        assertEquals(
            BootActionDecision.IGNORE,
            BootAutoStartPolicy.decide("com.fyt.boot.ACCOFF", carModeEnabled = false, autoStartOnBoot = true, overlayMode = "PROXIMITY")
        )
        assertEquals(
            BootActionDecision.NOTIFY_SLEEP,
            BootAutoStartPolicy.decide("android.intent.action.ACTION_MT_COMMAND_SLEEP_IN", carModeEnabled = true, autoStartOnBoot = false, overlayMode = "ALWAYS")
        )

        // Boot/wake respects autoStartOnBoot
        assertEquals(
            BootActionDecision.RESTORE_BOOT_OR_WAKE,
            BootAutoStartPolicy.decide("com.fyt.boot.ACCON", carModeEnabled = true, autoStartOnBoot = true, overlayMode = "PROXIMITY")
        )
        assertEquals(
            BootActionDecision.IGNORE,
            BootAutoStartPolicy.decide("com.fyt.boot.ACCON", carModeEnabled = true, autoStartOnBoot = false, overlayMode = "PROXIMITY")
        )

        // FYT wallpaper exemption strictly requires all three conditions
        assertTrue(FytKeepAlivePolicy.shouldEnableWallpaper(carModeEnabled = true, featureEnabled = true, syuMsInstalled = true))
        assertFalse(FytKeepAlivePolicy.shouldEnableWallpaper(carModeEnabled = false, featureEnabled = true, syuMsInstalled = true))
        assertFalse(FytKeepAlivePolicy.shouldEnableWallpaper(carModeEnabled = true, featureEnabled = false, syuMsInstalled = true))
        assertFalse(FytKeepAlivePolicy.shouldEnableWallpaper(carModeEnabled = true, featureEnabled = true, syuMsInstalled = false))
    }

    @Test
    fun v23_carPowerStateMachine_fytAndFallback() {
        val fyt = CarPowerStateMachine(isFytMode = true, readinessFallbackMs = 4_000L)
        // Starting awake via sys.sleep=0 scans immediately with no artificial wait
        fyt.initializeFromSysSleep("0")
        assertFalse(fyt.isSleeping)
        assertTrue(fyt.shouldScanNow(100L))

        // ACC OFF immediately sleeps even if ARM is still awake
        assertTrue(fyt.onAccChanged(false, 500L))
        assertTrue(fyt.isSleeping)
        assertFalse(fyt.shouldScanNow(600L))

        // ACC ON wakes into readiness wait (<= 4s)
        assertTrue(fyt.onAccChanged(true, 1_000L))
        assertFalse(fyt.isSleeping)
        assertTrue(fyt.waitingReadiness)
        assertFalse(fyt.shouldScanNow(2_000L))
        // Peripheral ready clears wait early
        assertTrue(fyt.onPeripheralReady())
        assertTrue(fyt.shouldScanNow(2_000L))

        // ARM sleep also sleeps; wake auto-clears after 4s fallback deadline
        assertTrue(fyt.onArmWakeChanged(false, 3_000L))
        assertTrue(fyt.isSleeping)
        assertTrue(fyt.onArmWakeChanged(true, 4_000L))
        assertFalse(fyt.shouldScanNow(7_999L))
        assertTrue(fyt.shouldScanNow(8_000L))

        // Non-FYT fallback tracks screen on/off directly
        val phone = CarPowerStateMachine(isFytMode = false)
        assertTrue(phone.shouldScanNow(100L))
        assertTrue(phone.onScreenChanged(false, 200L))
        assertFalse(phone.shouldScanNow(300L))
        assertTrue(phone.onScreenChanged(true, 400L))
        assertTrue(phone.shouldScanNow(400L))
    }

    @Test
    fun v23_rfScanCoordinator_andLinkDispatchPlanner() {
        var fakeNow = 10_000L
        RfScanCoordinator.clockMs = { fakeNow }
        RfScanCoordinator.resetForTest()
        try {
            assertEquals(ScanSlot.WIFI, RfScanCoordinator.pickSlot(0))
            assertEquals(ScanSlot.BLE, RfScanCoordinator.pickSlot(1))
            assertTrue(RfScanCoordinator.canStartWifiScan())
            assertTrue(RfScanCoordinator.canStartBleScan())

            RfScanCoordinator.markWifiScanStarted()
            assertFalse(RfScanCoordinator.canStartBleScan())
            fakeNow += RfScanCoordinator.MIN_INTER_RADIO_GAP_MS
            assertTrue(RfScanCoordinator.canStartBleScan())

            RfScanCoordinator.pauseBackgroundScans(2_500L)
            assertTrue(RfScanCoordinator.isScanPaused())
            assertFalse(RfScanCoordinator.canStartWifiScan())
            assertFalse(RfScanCoordinator.canStartBleScan())
            fakeNow += 2_500L
            assertFalse(RfScanCoordinator.isScanPaused())
            assertTrue(RfScanCoordinator.canStartWifiScan())
        } finally {
            RfScanCoordinator.clockMs = { System.currentTimeMillis() }
            RfScanCoordinator.resetForTest()
        }

        val bleFast = ProbedLink(TransportLink.BLE, LinkProbeState.READY, 180L, 1_000L)
        val lanSlow = ProbedLink(TransportLink.LAN, LinkProbeState.READY, 320L, 1_000L)
        val remMid = ProbedLink(TransportLink.REMOTE, LinkProbeState.READY, 250L, 1_000L)

        // Pure latency sort when preferHttp = false (legacy comparator)
        val rawOrder = LinkDispatchPlanner.sortReadyLinks(listOf(lanSlow, remMid, bleFast), preferHttp = false)
        assertEquals(listOf(TransportLink.BLE, TransportLink.REMOTE, TransportLink.LAN), rawOrder.map { it.link })

        // Unified AUTO default (both phone & car): LAN > REMOTE > BLE even if BLE probe returned fastest
        val httpFirstOrder = LinkDispatchPlanner.sortReadyLinks(listOf(bleFast, remMid, lanSlow))
        assertEquals(listOf(TransportLink.LAN, TransportLink.REMOTE, TransportLink.BLE), httpFirstOrder.map { it.link })

        // Grace window triggers whenever BLE wins first while LAN/REMOTE are still pending; 0ms wait when pure-BLE
        assertTrue(LinkDispatchPlanner.shouldWaitForHttpGrace(bleFast, preferHttp = true, setOf(TransportLink.LAN)))
        assertTrue(LinkDispatchPlanner.shouldWaitForHttpGrace(bleFast, preferHttp = true, setOf(TransportLink.REMOTE)))
        assertFalse(LinkDispatchPlanner.shouldWaitForHttpGrace(bleFast, preferHttp = true, emptySet()))
        assertFalse(LinkDispatchPlanner.shouldWaitForHttpGrace(lanSlow, preferHttp = true, setOf(TransportLink.REMOTE)))
        assertFalse(LinkDispatchPlanner.shouldWaitForHttpGrace(bleFast, preferHttp = false, setOf(TransportLink.LAN)))
    }

    @Test
    fun v231_proximityPresenceTracker_wakeGraceAndNoGps() {
        val tracker = ProximityPresenceTracker(hideAfterMisses = 2, wakeGraceMs = 45_000L)
        // Starting after parking AWAY stays hidden
        tracker.initFromPersistedHome(wasAtHome = false, nowMs = 1_000L, startGrace = true)
        assertFalse(tracker.isVisible())
        assertFalse(tracker.update(ProximitySample.UNKNOWN, nowMs = 2_000L))

        // Starting after parking AT HOME keeps overlay steady during 45s grace (no-GPS UNKNOWN & hotspot OUT_OF_RANGE)
        tracker.initFromPersistedHome(wasAtHome = true, nowMs = 10_000L, startGrace = true)
        assertTrue(tracker.isVisible())
        assertTrue(tracker.isInWakeGrace(15_000L))
        assertTrue(tracker.update(ProximitySample.UNKNOWN, nowMs = 20_000L))
        assertTrue(tracker.update(ProximitySample.OUT_OF_RANGE, nowMs = 35_000L))
        assertTrue(tracker.update(ProximitySample.UNKNOWN, nowMs = 54_999L))

        // Once 45s grace expires, 2 consecutive misses cleanly hide (works with no GPS!)
        assertTrue(tracker.update(ProximitySample.UNKNOWN, nowMs = 55_000L)) // miss 1
        assertFalse(tracker.update(ProximitySample.UNKNOWN, nowMs = 60_000L)) // miss 2 -> hide

        // Re-entering clears miss & grace
        assertTrue(tracker.update(ProximitySample.IN_RANGE, nowMs = 65_000L))
        assertFalse(tracker.isInWakeGrace(65_000L))

        // Future GPS antenna: fresh GPS=FAR breaks grace early (still debounced by 2 hits)
        tracker.beginWakeGrace(70_000L)
        assertTrue(tracker.isInWakeGrace(71_000L))
        assertTrue(tracker.update(ProximitySample.OUT_OF_RANGE, nowMs = 72_000L, gpsConfirmedFar = true)) // miss 1
        assertFalse(tracker.isInWakeGrace(72_000L))
        assertFalse(tracker.update(ProximitySample.OUT_OF_RANGE, nowMs = 77_000L, gpsConfirmedFar = true)) // miss 2 -> hide
    }

    @Test
    fun v231_preSendArbiter_singleClaimAndRacePolicy() {
        val lanFirst = PreSendArbiter()
        assertNull(lanFirst.winner())
        assertTrue(lanFirst.claim(TransportLink.LAN))
        assertFalse(lanFirst.claim(TransportLink.BLE))
        assertEquals(TransportLink.LAN, lanFirst.winner())

        val bleFirst = PreSendArbiter()
        assertTrue(bleFirst.claim(TransportLink.BLE))
        assertFalse(bleFirst.claim(TransportLink.LAN))
        assertEquals(TransportLink.BLE, bleFirst.winner())

        assertTrue(
            TransitionalRacePolicy.shouldUseTransitionalWifiBleRace(
                carMode = true, wifiEnabled = true, wifiOrEthActive = false, hasInternet = false, hasRemoteConfig = true
            )
        )
        assertTrue(
            TransitionalRacePolicy.shouldUseTransitionalWifiBleRace(
                carMode = true, wifiEnabled = true, wifiOrEthActive = false, hasInternet = true, hasRemoteConfig = false
            )
        )
        // Skip when already on Wi-Fi, when phone mode, or when cellular+remote is already available
        assertFalse(
            TransitionalRacePolicy.shouldUseTransitionalWifiBleRace(
                carMode = true, wifiEnabled = true, wifiOrEthActive = true, hasInternet = false, hasRemoteConfig = false
            )
        )
        assertFalse(
            TransitionalRacePolicy.shouldUseTransitionalWifiBleRace(
                carMode = false, wifiEnabled = true, wifiOrEthActive = false, hasInternet = false, hasRemoteConfig = false
            )
        )
        assertFalse(
            TransitionalRacePolicy.shouldUseTransitionalWifiBleRace(
                carMode = true, wifiEnabled = true, wifiOrEthActive = false, hasInternet = true, hasRemoteConfig = true
            )
        )
    }

    @Test
    fun v232_wifiSsidStatusHelper_distinguishesPermissionAndLocationSwitch() {
        assertEquals(
            "Home_5G",
            WifiSsidStatusHelper.resolveDisplayText(true, "Home_5G", hasFineLocationPerm = false, isLocationEnabled = false)
        )
        assertEquals(
            WifiSsidStatusHelper.MSG_DISCONNECTED,
            WifiSsidStatusHelper.resolveDisplayText(false, "", hasFineLocationPerm = true, isLocationEnabled = true)
        )
        assertEquals(
            WifiSsidStatusHelper.MSG_MISSING_PERM,
            WifiSsidStatusHelper.resolveDisplayText(true, "", hasFineLocationPerm = false, isLocationEnabled = true)
        )
        assertEquals(
            WifiSsidStatusHelper.MSG_NEED_LOCATION_SWITCH,
            WifiSsidStatusHelper.resolveDisplayText(true, "", hasFineLocationPerm = true, isLocationEnabled = false)
        )
        assertEquals(
            WifiSsidStatusHelper.MSG_HIDDEN_OR_BLOCKED,
            WifiSsidStatusHelper.resolveDisplayText(true, "", hasFineLocationPerm = true, isLocationEnabled = true)
        )
    }

    @Test
    fun v234_cameraHandoffMatcher_andDefaultDisplayName() {
        val now = 100_000L
        // Exact match inside 4s window
        assertTrue(CameraHandoffMatcher.matches("DEV_0", "cam_sd", "DEV_0", "cam_sd", now - 500L, now))
        // Return-to-preview accepts any stream of same deviceId (syncs HD/SD change)
        assertTrue(CameraHandoffMatcher.matches("DEV_0", "cam_hd", "DEV_0", null, now - 500L, now))
        // Reject mismatched deviceId or streamName
        assertFalse(CameraHandoffMatcher.matches("DEV_0", "cam_sd", "DEV_1", "cam_sd", now - 500L, now))
        assertFalse(CameraHandoffMatcher.matches("DEV_0", "cam_sd", "DEV_0", "cam_hd", now - 500L, now))
        // Reject expired handoff (> 4s watchdog)
        assertFalse(CameraHandoffMatcher.matches("DEV_0", "cam_sd", "DEV_0", "cam_sd", now - 4_001L, now))

        // Legacy profile JSON without displayName falls back to neutral "MJGate"
        val keyB64 = Base64Codec.encode(GateCrypto.hexToBytes("00112233445566778899aabbccddeeff"))
        val json = GateDeviceProfile(
            id = "844693E6F7E0_0", displayName = "Custom", deviceId = "844693E6F7E0",
            slotId = 0, role = KeyRole.ADMIN, keyB64 = keyB64
        ).toJson().apply { remove("displayName") }
        assertEquals("MJGate", GateDeviceProfile.fromJson(json).displayName)
    }

    @Test
    fun v235_gateFeedbackPalette_highContrastAndStyleMapping() {
        val whiteIdle = GateFeedbackPalette.idleFor(ButtonCircleStyle.WHITE)
        val darkIdle = GateFeedbackPalette.idleFor(ButtonCircleStyle.DARK)
        assertEquals(0xFFFFFFFF.toInt(), whiteIdle.bgColor)
        assertEquals(0xFF131314.toInt(), whiteIdle.iconColor)
        assertEquals(0xFF282A2C.toInt(), darkIdle.bgColor)
        assertEquals(0xFFE3E3E3.toInt(), darkIdle.iconColor)

        val whitePulse = GateFeedbackPalette.sendingPulseTargetFor(ButtonCircleStyle.WHITE)
        val darkPulse = GateFeedbackPalette.sendingPulseTargetFor(ButtonCircleStyle.DARK)
        assertTrue(whitePulse.bgColor != whiteIdle.bgColor)
        assertTrue(darkPulse.bgColor != darkIdle.bgColor)

        // Semantic success/error match Calm Monochrome colors.xml tokens
        assertEquals(0xFF6DD58C.toInt(), GateFeedbackPalette.SUCCESS.bgColor)
        assertEquals(0xFF131314.toInt(), GateFeedbackPalette.SUCCESS.iconColor)
        assertEquals(0xFFE56B6F.toInt(), GateFeedbackPalette.ERROR.bgColor)
        assertEquals(0xFFFFFFFF.toInt(), GateFeedbackPalette.ERROR.iconColor)

        // Readability contrast checks (WCAG AA large/UI icon >= 3.0; dark on mint green is > 9.0)
        assertTrue(GateFeedbackPalette.contrastRatio(whiteIdle.iconColor, whiteIdle.bgColor) >= 12.0)
        assertTrue(GateFeedbackPalette.contrastRatio(darkIdle.iconColor, darkIdle.bgColor) >= 9.0)
        assertTrue(GateFeedbackPalette.contrastRatio(GateFeedbackPalette.SUCCESS.iconColor, GateFeedbackPalette.SUCCESS.bgColor) >= 9.0)
        assertTrue(GateFeedbackPalette.contrastRatio(GateFeedbackPalette.ERROR.iconColor, GateFeedbackPalette.ERROR.bgColor) >= 3.0)
        assertTrue(GateFeedbackPalette.contrastRatio(GateFeedbackPalette.COOLDOWN.iconColor, GateFeedbackPalette.COOLDOWN.bgColor) >= 3.0)
    }

    @Test
    fun v236_floatingDockMath_magneticSnapAndSafeInsets() {
        val safe = DockSafeInsets(leading = 44f, trailing = 34f, top = 0f, bottom = 21f)
        val cw = 844f
        val ch = 390f

        // 1. Within 44dp of left/right safe edges snaps to edge with correct dockedRight
        val snapLeft = FloatingDockMath.resolveDropPlacement(
            isExpanded = true, predictedX = safe.leading + 10f + 32f + 20f, finalY = 200f,
            canvasWidth = cw, canvasHeight = ch, safeInsets = safe
        )
        assertTrue(snapLeft.isSnappedToEdge)
        assertFalse(snapLeft.dockedRight)
        assertEquals(0f, snapLeft.xFraction, 0.001f)

        val snapRight = FloatingDockMath.resolveDropPlacement(
            isExpanded = true, predictedX = cw - safe.trailing - 10f - 32f - 25f, finalY = 200f,
            canvasWidth = cw, canvasHeight = ch, safeInsets = safe
        )
        assertTrue(snapRight.isSnappedToEdge)
        assertTrue(snapRight.dockedRight)
        assertEquals(1f, snapRight.xFraction, 0.001f)

        // 2. Free-floating middle drops stay unsnapped; dockedRight points to nearest edge
        val freeLeft = FloatingDockMath.resolveDropPlacement(
            isExpanded = true, predictedX = 320f, finalY = 190f,
            canvasWidth = cw, canvasHeight = ch, safeInsets = safe
        )
        assertFalse(freeLeft.isSnappedToEdge)
        assertFalse(freeLeft.dockedRight)

        val freeRight = FloatingDockMath.resolveDropPlacement(
            isExpanded = true, predictedX = 520f, finalY = 190f,
            canvasWidth = cw, canvasHeight = ch, safeInsets = safe
        )
        assertFalse(freeRight.isSnappedToEdge)
        assertTrue(freeRight.dockedRight)

        // 3. expandedCenter round-trip preserves coords and respects safe insets + clearances
        val b = FloatingDockMath.expandedBounds(canvasWidth = cw, canvasHeight = ch, safeInsets = safe)
        val (rx, ry) = FloatingDockMath.expandedCenter(freeRight, canvasWidth = cw, canvasHeight = ch, safeInsets = safe)
        assertEquals(520f, rx, 0.5f)
        assertTrue(ry in b.minY..b.maxY)

        // 4. Collapsed tab rests flush against safe edges (edgeMargin = 0)
        val (txR, _) = FloatingDockMath.collapsedTabCenter(true, 0.5f, canvasWidth = cw, canvasHeight = ch, safeInsets = safe)
        assertEquals(cw - safe.trailing - FloatingDockMath.TAB_WIDTH_DP / 2f, txR, 0.01f)
        val (txL, _) = FloatingDockMath.collapsedTabCenter(false, 0.5f, canvasWidth = cw, canvasHeight = ch, safeInsets = safe)
        assertEquals(safe.leading + FloatingDockMath.TAB_WIDTH_DP / 2f, txL, 0.01f)

        // 5. Tiny canvas never produces minX > maxX or minY > maxY
        val tiny = FloatingDockMath.expandedBounds(canvasWidth = 80f, canvasHeight = 80f, safeInsets = safe)
        assertTrue(tiny.minX <= tiny.maxX)
        assertTrue(tiny.minY <= tiny.maxY)
    }

    @Test
    fun v236_qrIntegerScaling_exactModuleMultiple() {
        assertEquals(1, QrUtils.computeIntegerModuleScale(modules = 1200, quietZoneModules = 2, targetPx = 512))
        val s1 = QrUtils.computeIntegerModuleScale(modules = 85, quietZoneModules = 2, targetPx = 1024)
        assertEquals(11, s1) // (85+4)*11 = 979 <= 1024
        assertTrue((85 + 4) * s1 <= 1024)
        assertEquals(com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M, QrUtils.chooseErrorCorrection(200))
        assertEquals(com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L, QrUtils.chooseErrorCorrection(900))
    }

    @Test
    fun v237_topwayPowerPolicy_andReverseEdgeTracker() {
        val tw = com.mjgate.service.TopwayCarPowerHelper

        // BootAutoStartPolicy: Topway wake/sleep broadcasts strictly gated by car mode & overlay
        assertEquals(
            BootActionDecision.RESTORE_BOOT_OR_WAKE,
            BootAutoStartPolicy.decide(tw.ACTION_DO_WAKEUP, carModeEnabled = true, autoStartOnBoot = true, overlayMode = "ALWAYS")
        )
        assertEquals(
            BootActionDecision.IGNORE,
            BootAutoStartPolicy.decide(tw.ACTION_DO_WAKEUP, carModeEnabled = true, autoStartOnBoot = false, overlayMode = "ALWAYS")
        )
        assertEquals(
            BootActionDecision.IGNORE,
            BootAutoStartPolicy.decide(tw.ACTION_DO_WAKEUP, carModeEnabled = true, autoStartOnBoot = true, overlayMode = "OFF")
        )
        for (sleepAction in listOf(tw.ACTION_ACC_OFF, tw.ACTION_DO_SLEEP, tw.ACTION_DO_SHUTDOWN, tw.ACTION_ZLINK_POWER_OFF)) {
            assertEquals(
                BootActionDecision.NOTIFY_SLEEP,
                BootAutoStartPolicy.decide(sleepAction, carModeEnabled = true, autoStartOnBoot = false, overlayMode = "PROXIMITY")
            )
            assertEquals(
                BootActionDecision.IGNORE,
                BootAutoStartPolicy.decide(sleepAction, carModeEnabled = false, autoStartOnBoot = true, overlayMode = "PROXIMITY")
            )
        }

        // CarPowerStateMachine: Topway mode mirrors hardware sleep & paired wake readiness wait
        val sm = com.mjgate.service.CarPowerStateMachine(isFytMode = false, isTopwayMode = true, readinessFallbackMs = 4000L)
        assertTrue(sm.isCarHardwarePowerMode)
        assertFalse(sm.isSleeping)
        assertTrue(sm.onAccChanged(false, nowMs = 1000L))
        assertTrue(sm.isSleeping)
        assertFalse(sm.onArmWakeChanged(false, nowMs = 1100L))
        assertTrue(sm.isSleeping)
        assertFalse(sm.shouldScanNow(2000L))
        // Paired GET_POWER / wake response: DO_WAKEUP alone waits for ACC_ON
        assertFalse(sm.onArmWakeChanged(true, nowMs = 5000L))
        assertTrue(sm.isSleeping)
        assertTrue(sm.onAccChanged(true, nowMs = 5050L))
        assertFalse(sm.isSleeping)
        assertTrue(sm.waitingReadiness)
        assertFalse(sm.shouldScanNow(5500L))
        assertTrue(sm.onPeripheralReady())
        assertTrue(sm.shouldScanNow(5600L))

        // ReverseStateEdgeTracker: triggers strictly on 0 -> non-zero rising edge
        val edge = com.mjgate.service.ReverseStateEdgeTracker()
        assertFalse(edge.update(false))
        assertTrue(edge.update(true))
        assertFalse(edge.update(true))
        assertFalse(edge.update(false))
        assertTrue(edge.update(true))
        edge.reset()
        assertFalse(edge.isReverseActive)
        assertTrue(edge.update(true))
    }

    @Test
    fun v238_periphConfig_ledEnabled_defaultAndExplicit() {
        val defaultOn = com.mjgate.model.PeriphConfigModel(buttonLock = false, ttlLocked = false, rf433Enabled = false)
        assertTrue(defaultOn.ledEnabled)
        val explicitOff = defaultOn.copy(ledEnabled = false)
        assertFalse(explicitOff.ledEnabled)
    }

    @Test
    fun v239_bleTiming_scanThrottle_andAdFallback() {
        // 1. BleTimingProfile: phone stays 0ms post-connect; TS10S & API < 26 get 450ms stabilization
        val phone = com.mjgate.transport.BleTimingProfile.forSdk(34, isTopwayHeadUnit = false)
        assertEquals(0L, phone.postConnectDelayMs)
        assertEquals(3000L, phone.scanTimeoutMs)
        assertEquals(500L, phone.postRefreshDelayMs)
        assertFalse(phone.skipMtuNegotiation)

        val ts10s = com.mjgate.transport.BleTimingProfile.forSdk(31, isTopwayHeadUnit = true)
        assertEquals(450L, ts10s.postConnectDelayMs)
        assertEquals(3000L, ts10s.scanTimeoutMs)
        assertEquals(500L, ts10s.postRefreshDelayMs)
        assertFalse(ts10s.skipMtuNegotiation)

        val legacy = com.mjgate.transport.BleTimingProfile.forSdk(23, isTopwayHeadUnit = false)
        assertEquals(450L, legacy.postConnectDelayMs)
        assertEquals(3500L, legacy.scanTimeoutMs)
        assertEquals(500L, legacy.postRefreshDelayMs)
        assertTrue(legacy.skipMtuNegotiation)

        // 2. RfScanCoordinator: 30s sliding window allows max 2 background BLE scans (leaving 3 for foreground)
        val coord = com.mjgate.service.RfScanCoordinator
        coord.resetForTest()
        try {
            assertTrue(coord.canStartBackgroundBleScan(100_000L))
            coord.recordBleScanStarted(100_000L)
            assertFalse(coord.canStartBackgroundBleScan(105_000L)) // blocked by 12s min gap
            assertTrue(coord.canStartBackgroundBleScan(112_500L))
            coord.recordBleScanStarted(112_500L)
            assertEquals(2, coord.recentBleScanCount(115_000L))
            assertFalse(coord.canStartBackgroundBleScan(125_000L)) // blocked by 2-per-30s cap
            assertTrue(coord.canStartBackgroundBleScan(130_001L))  // first scan slid out of 30s window

            // Foreground scan consumes quota too so background backs off
            coord.resetForTest()
            coord.recordBleScanStarted(200_000L)
            coord.recordBleScanStarted(201_000L)
            assertFalse(coord.canStartBackgroundBleScan(220_000L))
            assertTrue(coord.canStartBackgroundBleScan(230_001L))
        } finally {
            coord.resetForTest()
        }

        // 3. ScanCallback error formatting incl. Android 12 throttle code=6
        assertTrue(com.mjgate.transport.BleTimingProfile.formatScanError(6).contains("code=6"))
        assertTrue(com.mjgate.transport.BleTimingProfile.formatScanError(1).contains("code=1"))

        // 4. Raw AD fallback parses 128-bit UUID + 0xFFFF 6B MAC + 0x4D4A status flags
        val svcUuid = java.util.UUID.fromString("7b9a0001-4d4a-4741-9445-503247415445")
        val uuidLe = ByteArray(16)
        val msb = svcUuid.mostSignificantBits
        val lsb = svcUuid.leastSignificantBits
        for (j in 0..7) {
            uuidLe[j] = ((lsb ushr (j * 8)) and 0xFFL).toByte()
            uuidLe[8 + j] = ((msb ushr (j * 8)) and 0xFFL).toByte()
        }
        val raw = byteArrayOf(
            0x02, 0x01, 0x06,
            0x11, 0x07
        ) + uuidLe + byteArrayOf(
            0x09, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0x11,
            0x05, 0x16, 0x4A, 0x4D, 0x01, 0x05
        )
        val parsed = com.mjgate.model.BleAdParser.parse(raw)
        assertTrue(parsed.serviceUuids128.contains(svcUuid))
        assertEquals("AABBCCDDEE11", parsed.mfrMacHex)
        assertEquals(0x05, parsed.statusFlags)
    }

    @Test
    fun v239_reverseEdgeTransition_andExtraParsing() {
        val tw = com.mjgate.service.TopwayCarPowerHelper
        val edge = com.mjgate.service.ReverseStateEdgeTracker()

        assertEquals(com.mjgate.service.ReverseEdge.NONE, edge.transition(false))
        assertEquals(com.mjgate.service.ReverseEdge.ENTERED, edge.transition(true))
        assertEquals(com.mjgate.service.ReverseEdge.NONE, edge.transition(true))
        assertEquals(com.mjgate.service.ReverseEdge.EXITED, edge.transition(false))
        assertEquals(com.mjgate.service.ReverseEdge.NONE, edge.transition(false))
        assertEquals(com.mjgate.service.ReverseEdge.ENTERED, edge.transition(true))
        edge.reset()
        assertFalse(edge.isReverseActive)
        assertEquals(com.mjgate.service.ReverseEdge.ENTERED, edge.transition(true))

        // parseReverseExtra: explicit extra wins; DO_UNMUTE without extra exits; DO_MUTE without extra ignored
        assertEquals(true, tw.parseReverseExtra(tw.ACTION_DO_MUTE, hasReverseExtra = true, reverseValue = 1))
        assertEquals(false, tw.parseReverseExtra(tw.ACTION_DO_MUTE, hasReverseExtra = true, reverseValue = 0))
        assertEquals(false, tw.parseReverseExtra(tw.ACTION_DO_UNMUTE, hasReverseExtra = true, reverseValue = 0))
        assertEquals(false, tw.parseReverseExtra(tw.ACTION_DO_UNMUTE, hasReverseExtra = false, reverseValue = 0))
        assertEquals(null, tw.parseReverseExtra(tw.ACTION_DO_MUTE, hasReverseExtra = false, reverseValue = 0))
    }

    @Test
    fun v2310_topwayPowerStateMachine_noStickySleepLock() {
        val tw = com.mjgate.service.TopwayCarPowerHelper
        val sm = com.mjgate.service.CarPowerStateMachine(isFytMode = false, isTopwayMode = true)
        assertFalse(sm.onAccChanged(true, 1000L))
        assertFalse(sm.isSleeping)

        // Normal sleep: DO_SLEEP while accOn==true sleeps immediately
        assertTrue(sm.onArmWakeChanged(false, 2000L))
        assertTrue(sm.isSleeping)
        assertEquals(true, sm.accOn)

        // ACC_OFF sets accOn=false while staying asleep
        assertFalse(sm.onAccChanged(false, 2100L))
        assertEquals(false, sm.accOn)

        // Recovery edge: even if DO_WAKEUP is missed, fresh ACC_ON rising edge clears stale armAwake=false
        assertTrue(sm.onAccChanged(true, 5000L))
        assertFalse(sm.isSleeping)
        assertEquals(null, sm.armAwake)

        // ZLINK_POWER_OFF stays in SLEEP_ACTIONS for BootAutoStartReceiver routing to notifyExternalSleep(action)
        assertEquals(
            BootActionDecision.NOTIFY_SLEEP,
            BootAutoStartPolicy.decide(tw.ACTION_ZLINK_POWER_OFF, carModeEnabled = true, autoStartOnBoot = true, overlayMode = "PROXIMITY")
        )
    }

    @Test
    fun v2310_dualLayerProximityFunnel_priorityAndImmediateFarHide() {
        val funnel = com.mjgate.service.ProximityFunnelPolicy
        val near = com.mjgate.service.FunnelGeoState.NEAR
        val far = com.mjgate.service.FunnelGeoState.FAR
        val unknown = com.mjgate.service.FunnelGeoState.UNKNOWN

        // TRIGGER_ALL: GPS=NEAR only wakes local radios (does NOT show overlay by itself)
        val nearUnconfirmed = funnel.evaluate(
            triggerSource = "ALL",
            geoState = near,
            prevGeoState = far,
            localWifiConnectedHit = false,
            localWifiScanHit = false,
            localBleHit = false
        )
        assertEquals(com.mjgate.service.ProximitySample.OUT_OF_RANGE, nearUnconfirmed.sample)
        assertTrue(nearUnconfirmed.runLocalRadios)
        assertTrue(nearUnconfirmed.triggerEdgeWifiScan)
        // v2.3.17: never nudge saved home Wi-Fi until actually seen in fresh Wi-Fi scan results
        assertFalse(nearUnconfirmed.nudgeHomeWifi)

        // Staying inside GPS=NEAR does not re-fire edge Wi-Fi burst
        val nearStay = funnel.evaluate("ALL", near, near, false, false, false)
        assertFalse(nearStay.triggerEdgeWifiScan)

        // Local Wi-Fi/BLE hit ALWAYS overrides GPS=FAR
        val wifiOverride = funnel.evaluate("ALL", far, far, true, false, false)
        assertEquals(com.mjgate.service.ProximitySample.IN_RANGE, wifiOverride.sample)
        assertFalse(wifiOverride.gpsConfirmedFar)
        assertFalse(wifiOverride.immediateFarHide)
        assertTrue(wifiOverride.runLocalRadios)

        val bleOverride = funnel.evaluate("ALL", far, far, false, false, true)
        assertEquals(com.mjgate.service.ProximitySample.IN_RANGE, bleOverride.sample)

        // GPS=FAR without local hit stops radios and hides immediately (0 debounce)
        val farStop = funnel.evaluate("ALL", far, near, false, false, false)
        assertEquals(com.mjgate.service.ProximitySample.OUT_OF_RANGE, farStop.sample)
        assertTrue(farStop.gpsConfirmedFar)
        assertTrue(farStop.immediateFarHide)
        assertFalse(farStop.runLocalRadios)

        // Immediate far hide bypasses wake grace & hideAfterMisses=2
        val tracker = com.mjgate.service.ProximityPresenceTracker(hideAfterMisses = 2, wakeGraceMs = 45_000L)
        tracker.initFromPersistedHome(wasAtHome = true, nowMs = 1000L, startGrace = true)
        assertTrue(tracker.isVisible())
        assertFalse(tracker.update(com.mjgate.service.ProximitySample.OUT_OF_RANGE, nowMs = 1500L, gpsConfirmedFar = true, immediateFarHide = true))
        assertFalse(tracker.isVisible())

        // No GPS / UNKNOWN never blocks Wi-Fi + BLE
        val noGps = funnel.evaluate("ALL", unknown, unknown, false, false, false)
        assertEquals(com.mjgate.service.ProximitySample.UNKNOWN, noGps.sample)
        assertTrue(noGps.runLocalRadios)

        // Pure TRIGGER_GPS stays pure GPS
        val pureGps = funnel.evaluate("GPS", near, far, false, false, false)
        assertEquals(com.mjgate.service.ProximitySample.IN_RANGE, pureGps.sample)
        assertFalse(pureGps.runLocalRadios)
    }

    @Test
    fun v2310_errorFormatter_andLogRedaction() {
        val fmt = com.mjgate.util.ErrorMessageFormatter
        val e401 = fmt.formatCode("ERR_AUTH_FAILED", "HTTP 401")
        assertTrue(e401.shortLine.contains("吊销") || e401.shortLine.contains("重置"))
        assertTrue(e401.shortLine.contains("ERR_AUTH_FAILED"))

        val eThrottle = fmt.formatCode("ERR_BLE_SCAN", "30 秒内扫描过于频繁被系统限流 (code=6)")
        assertTrue(eThrottle.shortLine.contains("code=6"))

        val eTimeout = fmt.format(java.net.SocketTimeoutException("read timed out"))
        assertEquals("ERR_TIMEOUT", eTimeout.code)

        val eTls = fmt.format(javax.net.ssl.SSLHandshakeException("cert expired"))
        assertEquals("ERR_TLS", eTls.code)

        val eDns = fmt.format(java.net.UnknownHostException("gate.example.com"))
        assertEquals("ERR_DNS", eDns.code)

        // AppEventLog.redact removes sensitive tokens/passwords/hex keys while keeping error codes
        val raw = "token=MJG1:abcdef123456 password=MySuperSecret! X-Gate-Key: superkey999 key_hex=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef ERR_AUTH_FAILED"
        val clean = com.mjgate.util.AppEventLog.redact(raw)
        assertFalse(clean.contains("abcdef123456"))
        assertFalse(clean.contains("MySuperSecret"))
        assertFalse(clean.contains("superkey999"))
        assertFalse(clean.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(clean.contains("ERR_AUTH_FAILED"))
    }

    @Test
    fun v2310_linkSuccessPalette_andContrast() {
        val pal = com.mjgate.util.GateFeedbackPalette
        assertEquals(0xFF6DD58C.toInt(), pal.successFor(com.mjgate.model.TransportLink.LAN).bgColor)
        assertEquals(0xFF7FB2D4.toInt(), pal.successFor(com.mjgate.model.TransportLink.BLE).bgColor)
        assertEquals(0xFF5EC4C4.toInt(), pal.successFor(com.mjgate.model.TransportLink.AP).bgColor)
        assertEquals(0xFFB497F0.toInt(), pal.successFor(com.mjgate.model.TransportLink.REMOTE).bgColor)
        assertEquals(0xFFE56B6F.toInt(), pal.ERROR.bgColor)
        assertEquals(0xFFFFFFFF.toInt(), pal.ERROR.iconColor)

        for (link in listOf(
            com.mjgate.model.TransportLink.LAN,
            com.mjgate.model.TransportLink.BLE,
            com.mjgate.model.TransportLink.AP,
            com.mjgate.model.TransportLink.REMOTE
        )) {
            val c = pal.successFor(link)
            assertEquals(0xFF131314.toInt(), c.iconColor)
            val ratio = pal.contrastRatio(c.iconColor, c.bgColor)
            assertTrue("contrast for $link too low: $ratio", ratio >= 7.0)
        }
    }

    @Test
    fun v2311_gateIconCatalog_includesCourtyardGate() {
        val catalog = com.mjgate.model.GateIconCatalog
        assertEquals(12, catalog.items.size)
        val ids = catalog.items.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals("gate_courtyard", catalog.normalize("gate_courtyard"))
        assertEquals("gate_courtyard", catalog.normalize(" GATE_COURTYARD "))
        assertEquals("庭院大门", catalog.labelOf("gate_courtyard"))
        assertTrue(catalog.resolveResId("gate_courtyard") != 0)
    }

    @Test
    fun v2312_camProxyHeaders_adminParsing_andRbac() {
        // 1. Go2RtcClient.buildHeaders: remote keeps WAF X-Gate-Key + CF-Access + independent X-Cam-Token
        val profile = GateDeviceProfile(
            id = "p1",
            deviceId = "844693E6F7E0",
            displayName = "大门",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyLabel = "Admin",
            keyB64 = Base64Codec.encode(ByteArray(16) { it.toByte() }),
            remoteUrl = "https://mj.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "waf-edge-key-value",
            cfAccessClientId = "cf-id",
            cfAccessClientSecret = "cf-secret",
            camLanUrl = "http://192.168.0.250:1986",
            camRemoteUrl = "https://cam.example.com",
            camStreamSd = "cw500_sub",
            camStreamHd = "cw500",
            camReuseGateAuth = false,
            camHeaderName = "X-Cam-Token",
            camHeaderValue = "viewer-tok-123"
        )
        val remHdrs = com.mjgate.transport.Go2RtcClient.buildHeaders(profile, isRemote = true)
        assertEquals("waf-edge-key-value", remHdrs["X-Gate-Key"])
        assertEquals("cf-id", remHdrs["CF-Access-Client-Id"])
        assertEquals("cf-secret", remHdrs["CF-Access-Client-Secret"])
        assertEquals("viewer-tok-123", remHdrs["X-Cam-Token"])
        assertEquals(4, remHdrs.size)

        val lanHdrs = com.mjgate.transport.Go2RtcClient.buildHeaders(profile, isRemote = false)
        assertEquals("viewer-tok-123", lanHdrs["X-Cam-Token"])
        assertNull(lanHdrs["X-Gate-Key"])
        assertNull(lanHdrs["CF-Access-Client-Id"])

        // Same header name override replaces cleanly without duplicate keys
        val overrideProfile = profile.copy(camHeaderName = "x-gate-key", camHeaderValue = "cam-override")
        val ovHdrs = com.mjgate.transport.Go2RtcClient.buildHeaders(overrideProfile, isRemote = true)
        assertEquals(1, ovHdrs.keys.count { it.equals("X-Gate-Key", ignoreCase = true) })
        assertEquals("cam-override", ovHdrs["x-gate-key"])

        // 2. CamProxyAdminClient helpers
        assertEquals("http://192.168.0.250:1986", com.mjgate.transport.CamProxyAdminClient.replacePortWith1986("http://192.168.0.250:1984"))
        assertEquals("http://192.168.0.250:1986", com.mjgate.transport.CamProxyAdminClient.replacePortWith1986("192.168.0.250:1984/"))
        val parsedList = com.mjgate.transport.CamProxyAdminClient.parseTokenList(
            """{"tokens":[{"id":"t1","name":"Car","role":"viewer","slot_hint":2,"revoked":false},{"id":"t2","name":"Admin","role":"admin","revoked":true}]}"""
        )
        assertEquals(2, parsedList.size)
        assertEquals(2, parsedList[0].slotHint)
        assertFalse(parsedList[0].revoked)
        assertTrue(parsedList[1].revoked)
        assertNull(parsedList[1].slotHint)

        val issued = com.mjgate.transport.CamProxyAdminClient.parseIssuedToken(
            """{"id":"t3","token":"tok_abc","name":"Mom","role":"viewer","slot_hint":3}"""
        )
        assertEquals("t3", issued.id)
        assertEquals("tok_abc", issued.token)
        assertEquals(3, issued.slotHint)

        // 3. v1.0.11 key_reset_counts RBAC guard
        assertTrue(RbacGuard.isAdminCommand("key_reset_counts"))
        try {
            RbacGuard.requireAdmin(KeyRole.USER, "key_reset_counts")
            fail("USER must not invoke key_reset_counts")
        } catch (e: GateApiException) {
            assertEquals("ERR_FORBIDDEN", e.code)
        }
    }

    @Test
    fun v2313_go2rtc_fallbackLocalAdminToken_withoutOverride() {
        val base = GateDeviceProfile(
            id = "p1",
            deviceId = "844693E6F7E0",
            displayName = "大门",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyLabel = "Admin",
            keyB64 = Base64Codec.encode(ByteArray(16) { it.toByte() }),
            remoteUrl = "https://mj.example.com",
            remoteHeaderName = "X-Gate-Key",
            remoteHeaderValue = "waf-edge-key",
            camLanUrl = "http://192.168.0.250:1986",
            camRemoteUrl = "https://cam.example.com",
            camStreamSd = "cw500_sub",
            camStreamHd = "cw500",
            camReuseGateAuth = false,
            camHeaderName = "X-Cam-Token",
            camHeaderValue = ""
        )

        // Blank camHeaderValue falls back to local Admin cam_token at runtime on BOTH LAN & remote
        val lan = com.mjgate.transport.Go2RtcClient.buildHeaders(base, isRemote = false, fallbackCamToken = "adm-tok-99")
        assertEquals("adm-tok-99", lan["X-Cam-Token"])
        assertNull(lan["X-Gate-Key"])

        val rem = com.mjgate.transport.Go2RtcClient.buildHeaders(base, isRemote = true, fallbackCamToken = "adm-tok-99")
        assertEquals("adm-tok-99", rem["X-Cam-Token"])
        assertEquals("waf-edge-key", rem["X-Gate-Key"])

        // Explicit viewer token in camHeaderValue strictly takes precedence over fallback
        val withViewer = base.copy(camHeaderValue = "viewer-tok-1")
        val viewerHdrs = com.mjgate.transport.Go2RtcClient.buildHeaders(withViewer, isRemote = false, fallbackCamToken = "adm-tok-99")
        assertEquals("viewer-tok-1", viewerHdrs["X-Cam-Token"])

        // camReuseGateAuth == true never sends fallbackCamToken
        val reused = base.copy(camReuseGateAuth = true)
        val reusedHdrs = com.mjgate.transport.Go2RtcClient.buildHeaders(reused, isRemote = false, fallbackCamToken = "adm-tok-99")
        assertNull(reusedHdrs["X-Cam-Token"])
    }

    @Test
    fun v2314_backupPayload_roundTripWithLocalSecrets_andLegacyCompat() {
        val dev = GateDeviceProfile(
            id = "p1",
            deviceId = "844693E6F7E0",
            displayName = "大门",
            slotId = 0,
            role = KeyRole.ADMIN,
            keyLabel = "Admin",
            keyB64 = Base64Codec.encode(ByteArray(16) { (it + 1).toByte() }),
            camLanUrl = "http://192.168.0.250:1986",
            camHeaderValue = "viewer-tok-1"
        )
        val secrets = com.mjgate.crypto.BackupLocalSecrets(
            camAdminTokens = mapOf("844693e6f7e0" to "adm-tok-secret", "   " to "skip-me", "DEAD" to "   "),
            homeWifiPasswords = mapOf("b_AA:BB:CC:DD:EE:FF" to "wifi-pass-1", "s_home" to "wifi-pass-2"),
            intentBroadcastToken = "intent-tok-9"
        )
        val plainV2 = com.mjgate.crypto.BackupPayloadCodec.encode(
            devices = listOf(dev),
            activeDeviceId = "p1",
            localSecrets = secrets,
            exportedAtMs = 1_700_000_000_000L
        )
        val envelope = BackupCrypto.encryptBackup(plainV2, "BackupPass!23", iterations = 2_000)
        val decrypted = BackupCrypto.decryptBackup(envelope, "BackupPass!23")
        val parsed = com.mjgate.crypto.BackupPayloadCodec.decode(decrypted)

        assertEquals("p1", parsed.activeDeviceId)
        assertEquals(1, parsed.devices.size)
        assertEquals("viewer-tok-1", parsed.devices[0].camHeaderValue)
        val outSec = parsed.localSecrets!!
        assertEquals(mapOf("844693E6F7E0" to "adm-tok-secret"), outSec.camAdminTokens)
        assertEquals(
            mapOf("b_AA:BB:CC:DD:EE:FF" to "wifi-pass-1", "s_home" to "wifi-pass-2"),
            outSec.homeWifiPasswords
        )
        assertEquals("intent-tok-9", outSec.intentBroadcastToken)
        assertEquals(4, outSec.nonEmptyCount)
        assertEquals("Admin 令牌 1 项 / Wi-Fi 密码 2 项 / 广播口令 1 项", outSec.toSummaryText())

        // Legacy mixed-case key decoding inside localSecrets
        val mixedCaseJson = """{"type":"mjgate_devices_only","v":2,"activeDeviceId":"p1","devices":[${dev.toJson()}],"localSecrets":{"camAdminTokens":{"abCD12ef":"tok-mix"}}}"""
        val mixedParsed = com.mjgate.crypto.BackupPayloadCodec.decode(mixedCaseJson)
        assertEquals("tok-mix", mixedParsed.localSecrets?.camAdminTokens?.get("ABCD12EF"))

        // Legacy v1 payload (without localSecrets) remains valid and returns null localSecrets
        val legacyV1 = """{"type":"mjgate_devices_only","v":1,"activeDeviceId":"p1","devices":[${dev.toJson()}]}"""
        val legacyParsed = com.mjgate.crypto.BackupPayloadCodec.decode(legacyV1)
        assertEquals(1, legacyParsed.devices.size)
        assertNull(legacyParsed.localSecrets)
    }

    @Test
    fun v2315_camProxy_findLinkedViewerTokensForSlot() {
        val tokens = listOf(
            com.mjgate.transport.CamTokenInfo("t0", "Owner", "admin", slotHint = 0, revoked = false),
            com.mjgate.transport.CamTokenInfo("t1", "WeirdAdmin", "ADMIN", slotHint = 2, revoked = false),
            com.mjgate.transport.CamTokenInfo("t2", "CarActive", "viewer", slotHint = 2, revoked = false),
            com.mjgate.transport.CamTokenInfo("t3", "CarOld", "viewer", slotHint = 2, revoked = true),
            com.mjgate.transport.CamTokenInfo("t4", "Mom", "viewer", slotHint = 3, revoked = false),
            com.mjgate.transport.CamTokenInfo("t5", "Unbound", "viewer", slotHint = null, revoked = false)
        )
        val matched = com.mjgate.transport.CamProxyAdminClient.findLinkedViewerTokensForSlot(tokens, 2)
        assertEquals(listOf("t2", "t3"), matched.map { it.id })

        // Slot 0 and out-of-range slots never return any token
        assertTrue(com.mjgate.transport.CamProxyAdminClient.findLinkedViewerTokensForSlot(tokens, 0).isEmpty())
        assertTrue(com.mjgate.transport.CamProxyAdminClient.findLinkedViewerTokensForSlot(tokens, 16).isEmpty())
        assertEquals(listOf("t4"), com.mjgate.transport.CamProxyAdminClient.findLinkedViewerTokensForSlot(tokens, 3).map { it.id })
    }

    @Test
    fun v2317_homeWifiNudge_backoffAndScanGating() {
        val funnel = com.mjgate.service.ProximityFunnelPolicy
        val near = com.mjgate.service.FunnelGeoState.NEAR
        val unknown = com.mjgate.service.FunnelGeoState.UNKNOWN
        // Without a fresh Wi-Fi scan hit, NEVER nudge in TRIGGER_ALL (UNKNOWN/NEAR) or BLE_WIFI
        assertFalse(funnel.evaluate("ALL", unknown, unknown, false, false, false).nudgeHomeWifi)
        assertFalse(funnel.evaluate("ALL", near, near, false, false, false).nudgeHomeWifi)
        assertFalse(funnel.evaluate("BLE_WIFI", unknown, unknown, false, false, false).nudgeHomeWifi)
        // Only when fresh scan sees home Wi-Fi AND currently disconnected
        assertTrue(funnel.evaluate("ALL", unknown, unknown, false, true, false).nudgeHomeWifi)
        assertTrue(funnel.evaluate("ALL", near, near, false, true, false).nudgeHomeWifi)
        assertTrue(funnel.evaluate("BLE_WIFI", unknown, unknown, false, true, false).nudgeHomeWifi)
        assertFalse(funnel.evaluate("ALL", unknown, unknown, true, true, false).nudgeHomeWifi)

        val policy = com.mjgate.transport.HomeWifiNudgePolicy(
            baseIntervalMs = 30_000L,
            maxFastAttempts = 2,
            backoffScheduleMs = longArrayOf(120_000L, 300_000L, 900_000L)
        )
        assertTrue(policy.canAttempt(1_000L))
        policy.recordAttempt(1_000L) // #1 -> cooldown 30s
        assertFalse(policy.canAttempt(30_999L))
        assertTrue(policy.canAttempt(31_000L))
        policy.recordAttempt(31_000L) // #2 -> backoff 120s
        assertFalse(policy.canAttempt(150_999L))
        assertTrue(policy.canAttempt(151_000L))
        policy.recordAttempt(151_000L) // #3 -> backoff 300s
        assertEquals(300_000L, policy.requiredCooldownMs())
        policy.recordAttempt(451_000L) // #4 -> backoff 900s (capped)
        assertEquals(900_000L, policy.requiredCooldownMs())
        policy.recordAttempt(1_400_000L)
        assertEquals(900_000L, policy.requiredCooldownMs())
        policy.reset()
        assertEquals(0, policy.attemptCount())
        assertTrue(policy.canAttempt(1_400_001L))
    }

    @Test
    fun v2317_ipv4FirstDns_andMissingProbeReasons() {
        val v6a = java.net.InetAddress.getByAddress(ByteArray(16) { if (it == 15) 1 else 0 })
        val v4a = java.net.InetAddress.getByAddress(byteArrayOf(104, 21, 36, 48))
        val v6b = java.net.InetAddress.getByAddress(ByteArray(16) { if (it == 15) 2 else 0 })
        val v4b = java.net.InetAddress.getByAddress(byteArrayOf(172.toByte(), 67, 1, 2))
        val sorted = com.mjgate.transport.TlsCompat.Ipv4FirstDns.sortAddresses(listOf(v6a, v4a, v6b, v4b))
        assertEquals(listOf(v4a, v4b, v6a, v6b), sorted)
        // IPv6-only list is preserved untouched
        assertEquals(listOf(v6a, v6b), com.mjgate.transport.TlsCompat.Ipv4FirstDns.sortAddresses(listOf(v6a, v6b)))

        val probes = mapOf(
            com.mjgate.model.TransportLink.LAN to com.mjgate.transport.ProbedLink(
                com.mjgate.model.TransportLink.LAN, com.mjgate.transport.LinkProbeState.FAILED, Long.MAX_VALUE, 0L, detail = "超时"
            ),
            com.mjgate.model.TransportLink.REMOTE to com.mjgate.transport.ProbedLink(
                com.mjgate.model.TransportLink.REMOTE, com.mjgate.transport.LinkProbeState.FAILED, Long.MAX_VALUE, 0L, detail = "无路由"
            ),
            com.mjgate.model.TransportLink.BLE to com.mjgate.transport.ProbedLink(
                com.mjgate.model.TransportLink.BLE, com.mjgate.transport.LinkProbeState.FAILED, Long.MAX_VALUE, 0L, detail = "未扫到广播"
            )
        )
        val missing = com.mjgate.transport.LinkProbeManager.formatMissingProbeReasons(
            probeResults = probes,
            existingErrors = listOf("LAN: 192.168.0.254 超时"),
            allowRemote = true
        )
        assertEquals(listOf("REM: 无路由", "BLE: 未扫到广播"), missing)
        val noRemote = com.mjgate.transport.LinkProbeManager.formatMissingProbeReasons(
            probeResults = probes,
            existingErrors = listOf("LAN: 超时"),
            allowRemote = false
        )
        assertEquals(listOf("BLE: 未扫到广播"), noRemote)
    }

    @Test
    fun v2317_bleLogTransferProtocol_gzipPinRoundTripAndRejects() {
        val sample = (1..120).joinToString("\n") { "12-25 18:47:${String.format("%02d", it % 60)}.100 [PROX] src=ALL,gps=UNKNOWN,wc=false,ws=false,ble=false #$it" }
        val gz = com.mjgate.model.BleLogTransferProtocol.gzipCompress(sample)
        assertTrue(gz.size < sample.toByteArray(Charsets.UTF_8).size / 2)
        assertEquals(sample, com.mjgate.model.BleLogTransferProtocol.gzipDecompress(gz))

        val pin = "482913"
        val nonce = com.mjgate.model.BleShareProtocol.generateNonce()
        val frame = com.mjgate.model.BleLogTransferProtocol.sealLogPush(pin, nonce, sample)
        assertEquals(sample, com.mjgate.model.BleLogTransferProtocol.openLogPush(pin, nonce, frame))
        // Wrong PIN & wrong nonce rejected cleanly
        assertNull(com.mjgate.model.BleLogTransferProtocol.openLogPush("000000", nonce, frame))
        val otherNonce = ByteArray(nonce.size) { (nonce[it].toInt() xor 0xFF).toByte() }
        assertNull(com.mjgate.model.BleLogTransferProtocol.openLogPush(pin, otherNonce, frame))

        // ACK round-trip
        val ack = com.mjgate.model.BleLogTransferProtocol.sealAck(pin, nonce, sample.length)
        assertEquals(sample.length, com.mjgate.model.BleLogTransferProtocol.openVerifiedAck(pin, nonce, ack))
    }

    @Test
    fun v2318_bleScanFallbackPolicy_wifiStages_andLogCapacity() {
        var fakeNow = 100_000L
        com.mjgate.transport.BleScanFallbackPolicy.clockMs = { fakeNow }
        com.mjgate.transport.BleScanFallbackPolicy.reset()
        try {
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldFallbackToLegacy(2))
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldFallbackToLegacy(3))
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldFallbackToLegacy(5))
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldFallbackToLegacy(1))
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldFallbackToLegacy(6))

            // Non-fallback error does not activate sticky legacy mode
            com.mjgate.transport.BleScanFallbackPolicy.recordLegacyFallback(6)
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())

            // code=2 switches process to legacy for 60s
            com.mjgate.transport.BleScanFallbackPolicy.recordLegacyFallback(2)
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())
            fakeNow += com.mjgate.transport.BleScanFallbackPolicy.LEGACY_STICKY_MS - 1L
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())
            fakeNow += 1L
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())

            // reset() clears immediately (e.g. Bluetooth STATE_ON)
            com.mjgate.transport.BleScanFallbackPolicy.recordLegacyFallback(2)
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())
            com.mjgate.transport.BleScanFallbackPolicy.reset()
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacy())
        } finally {
            com.mjgate.transport.BleScanFallbackPolicy.clockMs = { System.currentTimeMillis() }
            com.mjgate.transport.BleScanFallbackPolicy.reset()
        }

        // Wi-Fi stage-aware wait timeouts & immediate LAN probe checks
        val p = com.mjgate.transport.TransitionalRacePolicy
        assertEquals(4_500L, p.waitTimeoutForStage(com.mjgate.transport.WifiConnectStage.DISCONNECTED))
        assertEquals(8_000L, p.waitTimeoutForStage(com.mjgate.transport.WifiConnectStage.HANDSHAKING))
        assertEquals(8_000L, p.waitTimeoutForStage(com.mjgate.transport.WifiConnectStage.DHCP))
        assertEquals(0L, p.waitTimeoutForStage(com.mjgate.transport.WifiConnectStage.HAS_IP))
        assertEquals(0L, p.waitTimeoutForStage(com.mjgate.transport.WifiConnectStage.ACTIVE_LAN))
        assertTrue(p.isActivelyConnecting(com.mjgate.transport.WifiConnectStage.HANDSHAKING))
        assertTrue(p.isActivelyConnecting(com.mjgate.transport.WifiConnectStage.DHCP))
        assertFalse(p.isActivelyConnecting(com.mjgate.transport.WifiConnectStage.DISCONNECTED))
        assertTrue(p.isReadyForLanProbe(com.mjgate.transport.WifiConnectStage.HAS_IP))
        assertTrue(p.isReadyForLanProbe(com.mjgate.transport.WifiConnectStage.ACTIVE_LAN))
        assertFalse(p.isReadyForLanProbe(com.mjgate.transport.WifiConnectStage.DHCP))

        // AppEventLog expanded to 800 entries while keeping 128 KB byte cap
        assertEquals(800, com.mjgate.util.AppEventLog.MAX_ENTRIES)
        assertEquals(128 * 1024, com.mjgate.util.AppEventLog.MAX_BYTES)
    }

    @Test
    fun v2319_bleScanFallbackPolicy_sdk23AndSilentEmpty() {
        var fakeNow = 50_000L
        com.mjgate.transport.BleScanFallbackPolicy.clockMs = { fakeNow }
        com.mjgate.transport.BleScanFallbackPolicy.reset()
        try {
            // v2.3.22: both API 23 and API 31 try modern BluetoothLeScanner first when clean
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(23))
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(31))

            // Silent 0-packet fallback switches both API 23 & API 31 to legacy for 60s
            com.mjgate.transport.BleScanFallbackPolicy.recordSilentEmptyFallback()
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(23))
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(31))
            fakeNow += com.mjgate.transport.BleScanFallbackPolicy.LEGACY_STICKY_MS - 1L
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(31))
            fakeNow += 1L
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(31))

            // recordLegacyStartFailed() immediately clears cooldown for bidirectional fallback
            com.mjgate.transport.BleScanFallbackPolicy.recordLegacyFallback(2)
            assertTrue(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(23))
            com.mjgate.transport.BleScanFallbackPolicy.recordLegacyStartFailed()
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(23))
            assertFalse(com.mjgate.transport.BleScanFallbackPolicy.shouldPreferLegacyForSdk(31))
        } finally {
            com.mjgate.transport.BleScanFallbackPolicy.clockMs = { System.currentTimeMillis() }
            com.mjgate.transport.BleScanFallbackPolicy.reset()
        }
    }

    @Test
    fun v2320_auditLogTimeFormatter_12h24hAndRebootBoundary() {
        val tz = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        // 2026-12-25 23:45:00 Asia/Shanghai
        val cal = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 25, 23, 45, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val nowMs = cal.timeInMillis
        val curUp = 3600L // 1h uptime
        val logs = listOf(
            com.mjgate.model.AuditLogEntry(10, 3300L, "LAN", 1, 0, "Admin", "OK", ""), // 5 min ago -> 23:40
            com.mjgate.model.AuditLogEntry(9, 1800L, "BLE", 1, 0, "Admin", "OK", ""),  // 30 min ago -> 23:15
            com.mjgate.model.AuditLogEntry(8, 2500L, "REM", 2, 0, "Admin", "OK", ""),  // jumped UP -> before reboot!
            com.mjgate.model.AuditLogEntry(7, 100L, "AP", 1, 0, "Admin", "OK", "")     // older -> still before reboot!
        )
        val resolved = com.mjgate.util.AuditLogTimeFormatter.resolveEntries(logs, curUp, nowMs)
        assertEquals(nowMs - 300_000L, resolved[0].eventTimeMs)
        assertFalse(resolved[0].beforeReboot)
        assertEquals(nowMs - 1_800_000L, resolved[1].eventTimeMs)
        assertNull(resolved[2].eventTimeMs)
        assertTrue(resolved[2].beforeReboot)
        assertNull(resolved[3].eventTimeMs)
        assertTrue(resolved[3].beforeReboot)

        val l24 = com.mjgate.util.AuditLogTimeFormatter.formatLabel(resolved[0], "55m", is24Hour = true, locale = java.util.Locale.CHINA, timeZone = tz)
        assertEquals("约 12-25 23:40（运行 55m）", l24)
        val l12 = com.mjgate.util.AuditLogTimeFormatter.formatLabel(resolved[0], "55m", is24Hour = false, locale = java.util.Locale.US, timeZone = tz)
        assertEquals("约 12-25 PM 11:40（运行 55m）", l12)
        val lOld = com.mjgate.util.AuditLogTimeFormatter.formatLabel(resolved[2], "41m", is24Hour = true, locale = java.util.Locale.CHINA, timeZone = tz)
        assertEquals("上次重启前 · 运行 41m", lOld)

        // When ping uptime is unavailable, gracefully fall back to raw uptime string
        val noPing = com.mjgate.util.AuditLogTimeFormatter.resolveEntries(logs, currentUptimeS = null, nowMs = nowMs)
        assertEquals("运行 55m", com.mjgate.util.AuditLogTimeFormatter.formatLabel(noPing[0], "55m", is24Hour = true))
    }

    @Test
    fun v2321_gateFeedbackPalette_warningAmberContrastAndDistinctness() {
        val warn = com.mjgate.util.GateFeedbackPalette.WARNING
        assertEquals(0xFFE2A03F.toInt(), warn.bgColor)
        assertEquals(0xFF131314.toInt(), warn.iconColor)
        val ratio = com.mjgate.util.GateFeedbackPalette.contrastRatio(warn.iconColor, warn.bgColor)
        assertTrue("WARNING contrast must be >= 7.0, was $ratio", ratio >= 7.0)

        val otherBgs = setOf(
            com.mjgate.util.GateFeedbackPalette.SUCCESS_LAN.bgColor,
            com.mjgate.util.GateFeedbackPalette.SUCCESS_BLE.bgColor,
            com.mjgate.util.GateFeedbackPalette.SUCCESS_AP.bgColor,
            com.mjgate.util.GateFeedbackPalette.SUCCESS_REMOTE.bgColor,
            com.mjgate.util.GateFeedbackPalette.ERROR.bgColor,
            com.mjgate.util.GateFeedbackPalette.COOLDOWN.bgColor
        )
        assertFalse("WARNING amber must not collide with any existing link/error/cooldown color", warn.bgColor in otherBgs)
    }

    @Test
    fun v2322_netTtlExtendedTo60s() {
        assertEquals(60_000L, com.mjgate.transport.LinkProbeManager.NET_TTL_MS)
    }

    @Test
    fun v2323_bleLogTransfer_compactReadAckAndRejects() {
        val pin = "605918"
        val nonce = com.mjgate.model.BleShareProtocol.generateNonce()
        val ack = com.mjgate.model.BleLogTransferProtocol.sealCompactAck(pin, nonce, 12345)
        assertEquals(20, ack.size)
        assertEquals(com.mjgate.model.BleLogTransferProtocol.CTRL_ACK_OK, ack[0])
        assertEquals(12345, com.mjgate.model.BleLogTransferProtocol.openVerifiedCompactAck(pin, nonce, ack))

        // Wrong PIN rejected
        try {
            com.mjgate.model.BleLogTransferProtocol.openVerifiedCompactAck("111111", nonce, ack)
            fail("Wrong PIN must be rejected")
        } catch (_: SecurityException) {
        }

        // Wrong nonce rejected
        val otherNonce = ByteArray(nonce.size) { (nonce[it].toInt() xor 0xAA).toByte() }
        try {
            com.mjgate.model.BleLogTransferProtocol.openVerifiedCompactAck(pin, otherNonce, ack)
            fail("Wrong nonce must be rejected")
        } catch (_: SecurityException) {
        }

        // Tampered char count rejected
        val tampered = ack.copyOf().apply { this[4] = (this[4].toInt() xor 0x01).toByte() }
        try {
            com.mjgate.model.BleLogTransferProtocol.openVerifiedCompactAck(pin, nonce, tampered)
            fail("Tampered ACK must be rejected")
        } catch (_: SecurityException) {
        }

        assertEquals(1, com.mjgate.model.BleLogTransferProtocol.makePendingMarker().size)
        assertEquals(com.mjgate.model.BleLogTransferProtocol.CTRL_PENDING, com.mjgate.model.BleLogTransferProtocol.makePendingMarker()[0])
    }
}
