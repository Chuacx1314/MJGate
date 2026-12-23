#!/usr/bin/env python3
"""End-to-end encrypted protocol & HTTP OTA verification tool for MJGate v1.0.0.

Matches firmware/mj_gate_ctrl/src/{crypto_auth,cmd_dispatcher,http_server,ota_manager}.cpp
and docs/APP_PROTOCOL_SPEC.md byte-for-byte.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import os
import pathlib
import socket
import struct
import sys
import time
from typing import Any, Optional, Tuple

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

PROTO_VER = 1
DIR_CLIENT_CMD = 0x01
DIR_ESP_RESP = 0x02
DIR_PAIR_BIND = 0x03
DIR_PAIR_RESP = 0x04

EXPECTED_DEVICE_ID = "844693E6F7E0"
EXPECTED_MODEL = "MJ-WIFI-2CH"
ENVELOPE_HDR_LEN = 20
ENVELOPE_TAG_LEN = 16


class TestFailure(AssertionError):
    pass


def require(cond: bool, msg: str) -> None:
    if not cond:
        raise TestFailure(msg)


def build_header(dir_flags: int, slot_id: int, counter: int, nonce: bytes) -> bytes:
    if len(nonce) != 12:
        raise ValueError(f"nonce must be 12 bytes, got {len(nonce)}")
    return struct.pack("<BBBBI12s", PROTO_VER, dir_flags, slot_id, 0x00, counter, nonce)


def parse_header(frame: bytes) -> Tuple[int, int, int, int, int, bytes]:
    require(len(frame) >= ENVELOPE_HDR_LEN + ENVELOPE_TAG_LEN, f"frame too short: {len(frame)}")
    ver, dir_flags, slot_id, reserved, counter, nonce = struct.unpack_from("<BBBBI12s", frame, 0)
    return ver, dir_flags, slot_id, reserved, counter, nonce


def make_response_nonce(req_nonce: bytes) -> bytes:
    out = bytearray(req_nonce)
    out[11] ^= 0xFF
    return bytes(out)


def derive_pair_key(setup_pin: str, nonce: bytes) -> bytes:
    h = hashlib.sha256()
    h.update(b"MJGATE-PAIR-V1:")
    h.update(setup_pin.encode("utf-8"))
    h.update(nonce)
    return h.digest()[:16]


def seal_frame(
    key: bytes,
    dir_flags: int,
    slot_id: int,
    counter: int,
    nonce: bytes,
    plaintext: bytes,
) -> bytes:
    hdr = build_header(dir_flags, slot_id, counter, nonce)
    ct_and_tag = AESGCM(key).encrypt(nonce, plaintext, hdr)
    return hdr + ct_and_tag


def open_frame(
    key: bytes,
    frame: bytes,
    expect_dir: Optional[int] = None,
    expect_slot: Optional[int] = None,
    expect_counter: Optional[int] = None,
    expect_nonce: Optional[bytes] = None,
) -> Tuple[Tuple[int, int, int, int, int, bytes], bytes]:
    hdr_tuple = parse_header(frame)
    ver, dir_flags, slot_id, reserved, counter, nonce = hdr_tuple
    require(ver == PROTO_VER, f"unexpected proto version: {ver}")
    require(reserved == 0, f"unexpected reserved byte: {reserved}")
    if expect_dir is not None:
        require(dir_flags == expect_dir, f"dir_flags mismatch: got {dir_flags:#x}, want {expect_dir:#x}")
    if expect_slot is not None:
        require(slot_id == expect_slot, f"slot_id mismatch: got {slot_id}, want {expect_slot}")
    if expect_counter is not None:
        require(counter == expect_counter, f"counter mismatch: got {counter}, want {expect_counter}")
    if expect_nonce is not None:
        require(nonce == expect_nonce, f"nonce mismatch: got {nonce.hex()}, want {expect_nonce.hex()}")

    hdr = frame[:ENVELOPE_HDR_LEN]
    ct_and_tag = frame[ENVELOPE_HDR_LEN:]
    pt = AESGCM(key).decrypt(nonce, ct_and_tag, hdr)
    return hdr_tuple, pt


def verify_kats() -> None:
    print("[KAT] Verifying Python AES-128-GCM implementation against firmware KAT vectors...")

    # KAT 1: CMD REQ
    key1 = bytes.fromhex("00112233445566778899aabbccddeeff")
    nonce1 = bytes.fromhex("a1b2c3d4e5f60718293a4b5c")
    pt1 = b'{"cmd":"relay_trigger","args":{"ch":1}}'
    exp1 = bytes.fromhex(
        "010101002a000000a1b2c3d4e5f60718293a4b5c"
        "3d95c3ccd2b4fe439009ccd82747510214c881876382d8bdfb5bd0e971c9879c9faba5ee19ff30"
        "2ea8cbd983af923a3590b12855c9248b"
    )
    f1 = seal_frame(key1, DIR_CLIENT_CMD, 1, 42, nonce1, pt1)
    require(f1 == exp1, f"KAT1 mismatch:\n  got: {f1.hex()}\n  exp: {exp1.hex()}")
    _, dec1 = open_frame(key1, f1, DIR_CLIENT_CMD, 1, 42, nonce1)
    require(dec1 == pt1, "KAT1 decrypt mismatch")
    print("  [PASS] KAT1 CMD REQ")

    # KAT 2: CMD RESP
    pt2 = b'{"ok":true,"ch":1}'
    exp2 = bytes.fromhex(
        "010201002a000000a1b2c3d4e5f60718293a4ba3"
        "e95d2cd0f3bc0bf6dd9dacf19df547295394"
        "8f2cb81e99a6861448067248aaeb7ec3"
    )
    nonce2 = make_response_nonce(nonce1)
    f2 = seal_frame(key1, DIR_ESP_RESP, 1, 42, nonce2, pt2)
    require(f2 == exp2, f"KAT2 mismatch:\n  got: {f2.hex()}\n  exp: {exp2.hex()}")
    _, dec2 = open_frame(key1, f2, DIR_ESP_RESP, 1, 42, nonce2)
    require(dec2 == pt2, "KAT2 decrypt mismatch")
    print("  [PASS] KAT2 CMD RESP")

    # KAT 3: Slot 0 Pair KDF + PairBind
    nonce3 = bytes.fromhex("102132435465768798a9bacb")
    exp_pk = bytes.fromhex("349c9d70ebfa80000c2f90d76aa4f414")
    pt3 = b'{"cmd":"pair_bind","args":{"name":"OwnerPhone"}}'
    exp3 = bytes.fromhex(
        "0103000001000000102132435465768798a9bacb"
        "ab0a6f3546db5b14e782f62338b81a78123c6b583e9267c58933984a99c1458c4587b6ff190935fe8224ecc754567daa"
        "27230743111a3d7cbaf56d31de95b1d0"
    )
    pk = derive_pair_key("48291736", nonce3)
    require(pk == exp_pk, f"KAT3 KDF mismatch: {pk.hex()} != {exp_pk.hex()}")
    f3 = seal_frame(pk, DIR_PAIR_BIND, 0, 1, nonce3, pt3)
    require(f3 == exp3, f"KAT3 frame mismatch:\n  got: {f3.hex()}\n  exp: {exp3.hex()}")
    print("  [PASS] KAT3 Slot 0 Pair KDF + PairBind")


class SlotSession:
    """Tracks per-slot counter, strictly advancing BEFORE sending."""

    def __init__(self, slot_id: int, key: bytes, next_counter: int) -> None:
        self.slot_id = slot_id
        self.key = key
        self._next_counter = next_counter

    def next_counter(self) -> int:
        c = self._next_counter
        self._next_counter += 1
        return c

    def peek_next(self) -> int:
        return self._next_counter


class MJGateClient:
    def __init__(self, host: str, port: int = 80, default_timeout: float = 10.0) -> None:
        self.host = host
        self.port = port
        self.default_timeout = default_timeout

    def request(
        self,
        method: str,
        path: str,
        body: Optional[bytes] = None,
        headers: Optional[dict[str, str]] = None,
        timeout: Optional[float] = None,
    ) -> Tuple[int, bytes, str]:
        conn = http.client.HTTPConnection(self.host, self.port, timeout=timeout or self.default_timeout)
        try:
            hdrs = dict(headers or {})
            conn.request(method, path, body=body, headers=hdrs)
            resp = conn.getresponse()
            data = resp.read()
            ctype = resp.getheader("Content-Type", "")
            return resp.status, data, ctype
        finally:
            conn.close()

    def get_info(self, timeout: float = 5.0) -> Tuple[int, dict[str, Any]]:
        status, data, _ = self.request("GET", "/api/info", timeout=timeout)
        return status, json.loads(data.decode("utf-8"))

    def get_challenge(self, timeout: float = 5.0) -> Tuple[int, Optional[bytes], dict[str, Any]]:
        status, data, _ = self.request("GET", "/api/challenge", timeout=timeout)
        obj = json.loads(data.decode("utf-8"))
        nonce = None
        if status == 200 and obj.get("ok"):
            nonce = base64.b64decode(obj["nonce"])
        return status, nonce, obj

    def require_challenge(self) -> bytes:
        status, nonce, obj = self.get_challenge()
        require(status == 200 and nonce is not None and len(nonce) == 12, f"GET /api/challenge failed: {status} {obj}")
        return nonce

    def send_raw_frame(
        self,
        path: str,
        frame: bytes,
        as_json: bool = False,
        timeout: float = 10.0,
    ) -> Tuple[int, bytes, str]:
        if as_json:
            payload = json.dumps({"frame": base64.b64encode(frame).decode("ascii")}).encode("utf-8")
            hdrs = {"Content-Type": "application/json"}
        else:
            payload = frame
            hdrs = {"Content-Type": "application/octet-stream"}
        return self.request("POST", path, body=payload, headers=hdrs, timeout=timeout)

    def send_cmd(
        self,
        slot_id: int,
        key: bytes,
        counter: int,
        cmd: str,
        args: Optional[dict[str, Any]] = None,
        as_json: bool = False,
        nonce: Optional[bytes] = None,
        timeout: float = 10.0,
    ) -> Tuple[dict[str, Any], bytes, bytes]:
        if nonce is None:
            nonce = self.require_challenge()
        body_obj: dict[str, Any] = {"cmd": cmd}
        if args is not None:
            body_obj["args"] = args
        pt = json.dumps(body_obj, separators=(",", ":")).encode("utf-8")
        frame = seal_frame(key, DIR_CLIENT_CMD, slot_id, counter, nonce, pt)
        status, resp_data, ctype = self.send_raw_frame("/api/cmd", frame, as_json=as_json, timeout=timeout)
        require(status == 200, f"cmd '{cmd}' HTTP {status}: {resp_data.decode('utf-8', errors='replace')}")
        if as_json:
            require("json" in ctype.lower(), f"expected JSON content-type, got {ctype}")
            wrapper = json.loads(resp_data.decode("utf-8"))
            require(wrapper.get("ok") is True and "frame" in wrapper, f"unexpected JSON wrapper: {wrapper}")
            resp_frame = base64.b64decode(wrapper["frame"])
        else:
            resp_frame = resp_data
        _, resp_pt = open_frame(
            key,
            resp_frame,
            expect_dir=DIR_ESP_RESP,
            expect_slot=slot_id,
            expect_counter=counter,
            expect_nonce=make_response_nonce(nonce),
        )
        return json.loads(resp_pt.decode("utf-8")), frame, resp_frame

    def upload_ota(
        self,
        slot_id: int,
        key: bytes,
        counter: int,
        firmware_bytes: bytes,
        sha256_hex: str,
        timeout: float = 90.0,
    ) -> Tuple[int, Optional[dict[str, Any]], bytes]:
        nonce = self.require_challenge()
        auth_obj = {
            "cmd": "ota_upload",
            "args": {"size": len(firmware_bytes), "sha256": sha256_hex},
        }
        pt = json.dumps(auth_obj, separators=(",", ":")).encode("utf-8")
        auth_frame = seal_frame(key, DIR_CLIENT_CMD, slot_id, counter, nonce, pt)
        hdrs = {
            "Content-Type": "application/octet-stream",
            "X-MJGate-Auth": base64.b64encode(auth_frame).decode("ascii"),
        }
        status, resp_data, ctype = self.request(
            "POST", "/api/ota/upload", body=firmware_bytes, headers=hdrs, timeout=timeout
        )
        if "octet-stream" in ctype.lower() and len(resp_data) >= ENVELOPE_HDR_LEN + ENVELOPE_TAG_LEN:
            _, resp_pt = open_frame(
                key,
                resp_data,
                expect_dir=DIR_ESP_RESP,
                expect_slot=slot_id,
                expect_counter=counter,
                expect_nonce=make_response_nonce(nonce),
            )
            return status, json.loads(resp_pt.decode("utf-8")), resp_data
        try:
            return status, json.loads(resp_data.decode("utf-8")), resp_data
        except Exception:
            return status, None, resp_data


def run_phase_a(client: MJGateClient, pin: str) -> dict[str, Any]:
    print("\n=== Phase A: Pre-pairing Checks ===")
    try:
        mdns_ip = socket.gethostbyname("mjgate.local")
        print(f"  [PASS] mDNS mjgate.local -> {mdns_ip}")
    except OSError as exc:
        print(f"  [WARN] mDNS mjgate.local lookup failed ({exc}); continuing with --host={client.host}")

    status, info = client.get_info()
    require(status == 200, f"GET /api/info returned HTTP {status}")
    require(info.get("device_id") == EXPECTED_DEVICE_ID, f"device_id mismatch: {info}")
    require(info.get("model") == EXPECTED_MODEL, f"model mismatch: {info}")
    require(info.get("proto") == PROTO_VER, f"proto mismatch: {info}")
    require(info.get("locked_out") is False, f"device is currently locked out: {info}")
    print(f"  [PASS] GET /api/info -> {json.dumps(info, separators=(',', ':'))}")

    s1, n1, o1 = client.get_challenge()
    s2, n2, o2 = client.get_challenge()
    require(s1 == 200 and n1 is not None and len(n1) == 12, f"challenge #1 failed: {s1} {o1}")
    require(s2 == 200 and n2 is not None and len(n2) == 12, f"challenge #2 failed: {s2} {o2}")
    require(o1.get("ttl_ms") == 15000 and o2.get("ttl_ms") == 15000, f"unexpected ttl_ms: {o1} {o2}")
    require(n1 != n2, "consecutive challenges were identical!")
    print(f"  [PASS] GET /api/challenge x2 distinct 12B nonces (ttl_ms=15000)")

    if not info.get("pair_open") and not info.get("slot0_bound"):
        pk = derive_pair_key(pin, n1)
        pt = b'{"cmd":"pair_bind","args":{"name":"PrecheckTest"}}'
        frame = seal_frame(pk, DIR_PAIR_BIND, 0, 1, n1, pt)
        st, body, _ = client.send_raw_frame("/api/pair/bind", frame, as_json=False)
        body_txt = body.decode("utf-8", errors="replace")
        require(st == 401 and "ERR_AUTH_FAILED" in body_txt, f"expected 401 ERR_AUTH_FAILED when pair closed, got {st} {body_txt}")
        st_i, info_after = client.get_info()
        require(st_i == 200 and info_after.get("locked_out") is False, f"device locked out after closed-window test: {info_after}")
        print(f"  [PASS] Closed-window pair_bind rejected (HTTP 401, locked_out=false)")
    else:
        print(f"  [INFO] Skipping closed-window rejection (pair_open={info.get('pair_open')}, slot0_bound={info.get('slot0_bound')})")

    return info


def run_phase_b_and_c(
    client: MJGateClient,
    pin: str,
    ota_bin: pathlib.Path,
    skip_lockout: bool,
    skip_ota: bool,
    keep_slot0: bool,
    expect_fw: Optional[str],
    info: dict[str, Any],
) -> None:
    print("\n=== Phase B: Full Encrypted E2E (Pairing, Control, RBAC, Anti-Replay, Lockout) ===")
    require(not info.get("slot0_bound"), "Slot 0 is already bound! Delete Slot 0 (or factory reset) before running E2E.")
    require(info.get("pair_open") is True, "Pairing window is CLOSED. Run 'pair open 180' on TTL (or hold K1 3s) and retry.")

    # 1. Negative pair_bind with wrong PIN
    bad_nonce = client.require_challenge()
    bad_pk = derive_pair_key("00000000", bad_nonce)
    bad_frame = seal_frame(bad_pk, DIR_PAIR_BIND, 0, 1, bad_nonce, b'{"cmd":"pair_bind","args":{"name":"WrongPin"}}')
    st, body, _ = client.send_raw_frame("/api/pair/bind", bad_frame, as_json=False)
    require(st == 401, f"wrong PIN pair_bind should return 401, got {st} {body!r}")
    print("  [PASS] B1: Wrong PIN pair_bind rejected (HTTP 401)")

    # 2. Positive pair_bind with real PIN
    pair_nonce = client.require_challenge()
    pk = derive_pair_key(pin, pair_nonce)
    bind_pt = b'{"cmd":"pair_bind","args":{"name":"E2EAdmin"}}'
    bind_frame = seal_frame(pk, DIR_PAIR_BIND, 0, 1, pair_nonce, bind_pt)
    st, resp_data, _ = client.send_raw_frame("/api/pair/bind", bind_frame, as_json=False)
    require(st == 200, f"valid pair_bind failed HTTP {st}: {resp_data!r}")
    _, bind_resp_pt = open_frame(
        pk,
        resp_data,
        expect_dir=DIR_PAIR_RESP,
        expect_slot=0,
        expect_counter=1,
        expect_nonce=make_response_nonce(pair_nonce),
    )
    bind_resp = json.loads(bind_resp_pt.decode("utf-8"))
    require(bind_resp.get("ok") is True and bind_resp.get("slot_id") == 0 and bind_resp.get("role") == "ADMIN", f"bad pair_bind resp: {bind_resp}")
    slot0_key = base64.b64decode(bind_resp["key_b64"])
    require(len(slot0_key) == 16, f"unexpected slot0_key len: {len(slot0_key)}")
    admin = SlotSession(0, slot0_key, int(bind_resp["next_counter"]))

    st_i, info2 = client.get_info()
    require(st_i == 200 and info2.get("slot0_bound") is True and info2.get("pair_open") is False, f"unexpected post-pair /api/info: {info2}")
    print(f"  [PASS] B2: Valid pair_bind succeeded (slot=0 ADMIN, next_counter={admin.peek_next()}, slot0_bound=true, pair_open=false)")

    cleaned = False
    try:
        # 3. Encrypted status via JSON wrapper
        status_resp, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "status", as_json=True)
        require(status_resp.get("ok") is True and status_resp.get("sta_ok") is True, f"status failed: {status_resp}")
        initial_part = status_resp["ota_part"]
        print(f"  [PASS] B3: JSON-wrapped encrypted status (part={initial_part}, fw={status_resp['fw']}, rssi={status_resp['rssi']}dBm, ip={status_resp['sta_ip']})")

        # 4. relay_trigger CH1 (octet-stream)
        t_ch1 = time.monotonic()
        r1, replay_frame, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "relay_trigger", {"ch": 1}, as_json=False)
        require(r1.get("ok") is True and r1.get("ch") == 1 and r1.get("on") is True, f"CH1 trigger failed: {r1}")
        print("  [PASS] B4: relay_trigger CH1 -> ok=true, on=true")

        # 5. Immediate CH1 cooldown reject (< 800ms)
        r1_dup, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "relay_trigger", {"ch": 1}, as_json=False)
        require(r1_dup.get("ok") is False and r1_dup.get("err") == "ERR_COOLDOWN", f"expected ERR_COOLDOWN, got {r1_dup}")
        print("  [PASS] B5: Immediate duplicate CH1 rejected with ERR_COOLDOWN")

        # 6. Wait 1.0s then relay_trigger CH2
        time.sleep(1.0)
        r2, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "relay_trigger", {"ch": 2}, as_json=False)
        require(r2.get("ok") is True and r2.get("ch") == 2 and r2.get("on") is True, f"CH2 trigger failed: {r2}")
        print("  [PASS] B6: relay_trigger CH2 -> ok=true, on=true")

        # 7. RBAC tests with temporary Slot 1 USER
        add_resp, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "key_add", {"role": "USER", "name": "E2EUser"})
        require(add_resp.get("ok") is True and add_resp.get("slot_id") == 1, f"key_add failed: {add_resp}")
        user = SlotSession(int(add_resp["slot_id"]), base64.b64decode(add_resp["key_b64"]), 1)

        u_ping, _, _ = client.send_cmd(user.slot_id, user.key, user.next_counter(), "ping")
        require(u_ping.get("ok") is True, f"USER ping failed: {u_ping}")

        elapsed_ch1 = time.monotonic() - t_ch1
        if elapsed_ch1 < 1.0:
            time.sleep(1.0 - elapsed_ch1)
        u_ch1, _, _ = client.send_cmd(user.slot_id, user.key, user.next_counter(), "relay_trigger", {"ch": 1})
        require(u_ch1.get("ok") is True and u_ch1.get("ch") == 1, f"USER CH1 trigger failed: {u_ch1}")

        u_list, _, _ = client.send_cmd(user.slot_id, user.key, user.next_counter(), "key_list")
        require(u_list.get("ok") is False and u_list.get("err") == "ERR_FORBIDDEN", f"USER key_list should be forbidden: {u_list}")

        ota_st, ota_obj, _ = client.upload_ota(user.slot_id, user.key, user.next_counter(), b"0123456789abcdef", "0" * 64, timeout=15.0)
        require(ota_st == 403 and isinstance(ota_obj, dict) and ota_obj.get("err") == "ERR_FORBIDDEN", f"USER OTA should return 403 ERR_FORBIDDEN, got {ota_st} {ota_obj}")

        del_resp, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "key_del", {"slot_id": user.slot_id})
        require(del_resp.get("ok") is True, f"key_del slot 1 failed: {del_resp}")

        rev_nonce = client.require_challenge()
        rev_frame = seal_frame(user.key, DIR_CLIENT_CMD, user.slot_id, user.next_counter(), rev_nonce, b'{"cmd":"ping"}')
        st, body, _ = client.send_raw_frame("/api/cmd", rev_frame)
        require(st == 401, f"revoked USER slot should return 401, got {st} {body!r}")
        print("  [PASS] B7: RBAC (USER allow ping/CH1, deny key_list & OTA 403, key_del revoke -> 401)")

        # 8. Anti-replay & tamper tests
        st, body, _ = client.send_raw_frame("/api/cmd", replay_frame)
        require(st == 401, f"verbatim replay should return 401, got {st} {body!r}")

        tamp_nonce = client.require_challenge()
        tamp_frame = bytearray(seal_frame(admin.key, DIR_CLIENT_CMD, admin.slot_id, admin.peek_next(), tamp_nonce, b'{"cmd":"ping"}'))
        tamp_frame[-1] ^= 0x01
        st, body, _ = client.send_raw_frame("/api/cmd", bytes(tamp_frame))
        require(st == 401, f"tampered GCM tag should return 401, got {st} {body!r}")

        stale_nonce = client.require_challenge()
        stale_frame = seal_frame(admin.key, DIR_CLIENT_CMD, admin.slot_id, admin.peek_next() - 1, stale_nonce, b'{"cmd":"ping"}')
        st, body, _ = client.send_raw_frame("/api/cmd", stale_frame)
        require(st == 401, f"stale counter should return 401, got {st} {body!r}")

        ok_ping, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "ping")
        require(ok_ping.get("ok") is True, f"recovery ping failed: {ok_ping}")
        print("  [PASS] B8: Anti-replay (nonce reuse, GCM 1-bit tamper, stale counter) all HTTP 401; valid ping resets counter")

        # 9. Brute-force lockout (5 consecutive failures -> 10s HTTP 429)
        if skip_lockout:
            print("  [SKIP] B9: Brute-force lockout test skipped (--skip-lockout)")
        else:
            for i in range(5):
                fn = client.require_challenge()
                ff = bytearray(seal_frame(admin.key, DIR_CLIENT_CMD, admin.slot_id, admin.peek_next(), fn, b'{"cmd":"ping"}'))
                ff[-1] ^= 0x80
                st, _, _ = client.send_raw_frame("/api/cmd", bytes(ff))
                require(st == 401, f"lockout probe #{i + 1} expected 401, got {st}")
            st429, _, o429 = client.get_challenge()
            require(
                st429 == 429 and o429.get("err") == "ERR_LOCKED_OUT" and int(o429.get("retry_ms", 0)) > 0,
                f"expected HTTP 429 ERR_LOCKED_OUT, got {st429} {o429}",
            )
            retry_ms = int(o429["retry_ms"])
            wait_s = retry_ms / 1000.0 + 0.8
            print(f"  [PASS] B9a: 5 failures triggered HTTP 429 ERR_LOCKED_OUT (retry_ms={retry_ms}); waiting {wait_s:.1f}s...")
            time.sleep(wait_s)
            ok_ping2, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "ping")
            require(ok_ping2.get("ok") is True, f"post-lockout ping failed: {ok_ping2}")
            print("  [PASS] B9b: Lockout expired cleanly; Admin ping succeeded")

        # 10. Pre-OTA Audit log check (limit=6 fits inside v1.0.0 1088B response cap)
        logs_resp, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "logs_get", {"limit": 6})
        require(logs_resp.get("ok") is True, f"logs_get failed: {logs_resp}")
        actions = {e.get("action") for e in logs_resp.get("logs", [])}
        expected_actions = {"AUTH_FAIL"}
        if not skip_lockout:
            expected_actions.add("LOCKOUT")
        missing = expected_actions - actions
        require(not missing, f"missing expected pre-OTA audit log actions: {sorted(missing)}; present={sorted(actions)}")
        print(f"  [PASS] B10: Pre-OTA audit logs verified ({len(logs_resp['logs'])} entries, contains {sorted(expected_actions)})")

        # Phase C: Encrypted HTTP OTA upload + partition swap + auto-confirm
        if skip_ota:
            print("\n=== Phase C: Skipped (--skip-ota) ===")
        else:
            print("\n=== Phase C: Encrypted HTTP OTA Upload & Rollback-Confirm Verification ===")
            require(ota_bin.is_file(), f"OTA binary not found: {ota_bin}")

            # Read firmware image upfront for both negative header/SHA and full upload tests
            fw_data = ota_bin.read_bytes()
            fw_sha = hashlib.sha256(fw_data).hexdigest()

            # C1a: Invalid ESP32 image magic rejection (first byte != 0xE9)
            bad_st, bad_obj, bad_raw = client.upload_ota(admin.slot_id, admin.key, admin.next_counter(), b"0123456789abcdef", "0" * 64, timeout=30.0)
            require(
                isinstance(bad_obj, dict)
                and bad_obj.get("ok") is False
                and bad_obj.get("err") == "ERR_OTA_FAILED",
                f"C1a non-ESP32 magic OTA unexpected resp: st={bad_st} obj={bad_obj} raw={bad_raw!r}",
            )
            print(f"  [PASS] C1a: Non-ESP32 magic OTA payload rejected early ({bad_obj})")

            # C1b: Valid 0xE9 header + wrong SHA-256 rejection
            sha_st, sha_obj, sha_raw = client.upload_ota(admin.slot_id, admin.key, admin.next_counter(), fw_data[:4096], "0" * 64, timeout=30.0)
            require(
                isinstance(sha_obj, dict)
                and sha_obj.get("ok") is False
                and sha_obj.get("err") == "ERR_OTA_FAILED"
                and "SHA-256" in sha_obj.get("msg", ""),
                f"C1b negative SHA-256 OTA unexpected resp: st={sha_st} obj={sha_obj} raw={sha_raw!r}",
            )
            os_chk, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "ota_status")
            require(os_chk.get("part") == initial_part, f"partition changed after rejected OTA: {os_chk}")
            print(f"  [PASS] C1b: Valid-header wrong SHA-256 OTA rejected ({sha_obj}); still on {initial_part}")

            # C2: Real full firmware.bin upload
            print(f"  [INFO] Uploading {ota_bin.name} ({len(fw_data):,} bytes, sha256={fw_sha[:16]}...)...")
            t_up = time.monotonic()
            up_st, up_obj, up_raw = client.upload_ota(admin.slot_id, admin.key, admin.next_counter(), fw_data, fw_sha, timeout=120.0)
            dt_up = time.monotonic() - t_up
            require(
                up_st == 200 and isinstance(up_obj, dict) and up_obj.get("ok") is True and up_obj.get("state") == "SUCCESS",
                f"real OTA upload failed: st={up_st} obj={up_obj} raw={up_raw!r}",
            )
            print(f"  [PASS] C2: Real OTA upload succeeded in {dt_up:.1f}s ({up_obj})")

            # C3: Wait for reboot & reconnect
            print("  [INFO] Waiting for ESP32 reboot and Wi-Fi reconnect...")
            time.sleep(4.0)
            online = False
            deadline = time.monotonic() + 30.0
            info_p: dict[str, Any] = {}
            while time.monotonic() < deadline:
                try:
                    st_p, info_p = client.get_info(timeout=3.0)
                    if st_p == 200 and info_p.get("device_id") == EXPECTED_DEVICE_ID:
                        online = True
                        break
                except Exception:
                    pass
                time.sleep(1.0)
            require(online, "ESP32 did not come back online within 30s after OTA reboot")
            if expect_fw is not None:
                require(info_p.get("fw") == expect_fw, f"/api/info fw mismatch after OTA: got {info_p.get('fw')}, want {expect_fw}")

            # C4: Verify partition swap + NVS Slot 0 persistence
            ota_after, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "ota_status")
            new_part = ota_after.get("part")
            require(new_part != initial_part, f"partition did not swap after OTA! before={initial_part} after={new_part}")
            if expect_fw is not None:
                require(ota_after.get("fw") == expect_fw, f"ota_status fw mismatch after OTA: got {ota_after.get('fw')}, want {expect_fw}")
            st_after, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "status")
            print(
                f"  [PASS] C3/C4: Rebooted onto {new_part} (was {initial_part}), fw={ota_after.get('fw')}, "
                f"pending_verify={ota_after.get('pending_verify')}, uptime_s={st_after.get('uptime_s')}"
            )

            # C5: Poll until OTA_CONFIRM_DELAY_MS auto-confirms image
            confirmed = not bool(ota_after.get("pending_verify"))
            confirm_deadline = time.monotonic() + 18.0
            while not confirmed and time.monotonic() < confirm_deadline:
                time.sleep(1.5)
                ota_poll, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "ota_status")
                if ota_poll.get("pending_verify") is False:
                    confirmed = True
                    break
            require(confirmed, "pending_verify did not clear to False within 18s after boot")
            print(f"  [PASS] C5: Auto-confirm rollback timer cleared pending_verify=false on {new_part}")

            # C6: Verify paginated logs_get (limit=64) & CONFIRMED_VALID audit entry
            logs_after, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "logs_get", {"limit": 64})
            require(logs_after.get("ok") is True, f"post-OTA logs_get limit=64 failed: {logs_after}")
            require(isinstance(logs_after.get("has_more"), bool), f"post-OTA logs_get missing bool has_more: {logs_after}")
            after_actions = [e.get("action") for e in logs_after.get("logs", [])]
            require("CONFIRMED_VALID" in after_actions, f"CONFIRMED_VALID missing from post-OTA logs: {after_actions}")
            print(
                f"  [PASS] C6: Post-OTA logs_get(limit=64) OK ({len(logs_after['logs'])} entries, "
                f"has_more={logs_after['has_more']}, CONFIRMED_VALID logged)"
            )

        # Cleanup Slot 0 unless --keep-slot0
        if keep_slot0:
            print("\n[INFO] Keeping Slot 0 bound (--keep-slot0)")
            cleaned = True
        else:
            del0, _, _ = client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "key_del", {"slot_id": 0})
            require(del0.get("ok") is True, f"cleanup key_del slot 0 failed: {del0}")
            st_end, info_end = client.get_info()
            require(
                st_end == 200
                and info_end.get("slot0_bound") is False
                and info_end.get("pair_open") is False
                and info_end.get("locked_out") is False,
                f"unexpected final /api/info after cleanup: {info_end}",
            )
            cleaned = True
            print(f"\n[PASS] Cleanup: Slot 0 deleted; device restored to clean unbound state ({info_end})")
    finally:
        if not cleaned and not keep_slot0:
            try:
                client.send_cmd(admin.slot_id, admin.key, admin.next_counter(), "key_del", {"slot_id": 0})
                print("[WARN] Emergency cleanup succeeded for Slot 0 after error.")
            except Exception as exc:
                print(f"[WARN] Emergency Slot 0 cleanup failed ({exc}); run 'keys del 0' on TTL if needed.")


def main() -> int:
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    default_ota = repo_root / "firmware" / "mj_gate_ctrl" / ".pio" / "build" / "esp32solo1" / "firmware.bin"

    ap = argparse.ArgumentParser(description="MJGate v1.0.0 E2E encrypted protocol & HTTP OTA verifier")
    ap.add_argument("--host", default="mjgate.local", help="Device hostname or IP (default: mjgate.local)")
    ap.add_argument("--port", type=int, default=80, help="HTTP port (default: 80)")
    ap.add_argument("--pin", default="48291736", help="8-digit Setup PIN (default: 48291736)")
    ap.add_argument("--ota-bin", type=pathlib.Path, default=default_ota, help="Path to firmware.bin for OTA test")
    ap.add_argument("--precheck-only", action="store_true", help="Run KAT + Phase A pre-pairing checks only")
    ap.add_argument("--skip-lockout", action="store_true", help="Skip the 10s brute-force lockout test")
    ap.add_argument("--skip-ota", action="store_true", help="Skip Phase C HTTP OTA upload verification")
    ap.add_argument("--keep-slot0", action="store_true", help="Leave Slot 0 bound after successful test")
    ap.add_argument("--expect-fw", default=None, help="Expected firmware version after OTA (e.g. 1.0.1)")
    args = ap.parse_args()

    try:
        verify_kats()
        client = MJGateClient(args.host, args.port)
        info = run_phase_a(client, args.pin)
        if args.precheck_only:
            print("\n=== PRECHECK OVERALL: PASS ===")
            return 0
        run_phase_b_and_c(client, args.pin, args.ota_bin, args.skip_lockout, args.skip_ota, args.keep_slot0, args.expect_fw, info)
        print("\n=== FULL E2E VERIFICATION OVERALL: PASS ===")
        return 0
    except TestFailure as exc:
        print(f"\n[FAIL] {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"\n[ERROR] {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
