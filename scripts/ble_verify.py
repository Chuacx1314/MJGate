#!/usr/bin/env python3
"""PC-side BLE GATT & encrypted protocol verifier for MJGate v1.0.1.

Uses bleak (zero OS Bluetooth pairing / bonding) and reuses crypto helpers
from scripts/e2e_verify.py. Matches firmware/mj_gate_ctrl/src/ble_service.cpp
and docs/APP_PROTOCOL_SPEC.md byte-for-byte.
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import json
import pathlib
import sys
import time
from typing import Any, List, Optional, Tuple

from bleak import BleakClient, BleakScanner

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from e2e_verify import (  # noqa: E402
    DIR_CLIENT_CMD,
    DIR_ESP_RESP,
    DIR_PAIR_BIND,
    DIR_PAIR_RESP,
    EXPECTED_DEVICE_ID,
    PROTO_VER,
    SlotSession,
    TestFailure,
    derive_pair_key,
    make_response_nonce,
    open_frame,
    require,
    seal_frame,
    verify_kats,
)

SVC_UUID = "7b9a0001-4d4a-4741-9445-503247415445"
CHR_INFO_UUID = "7b9a0002-4d4a-4741-9445-503247415445"
CHR_TX_UUID = "7b9a0003-4d4a-4741-9445-503247415445"
CHR_RX_UUID = "7b9a0004-4d4a-4741-9445-503247415445"

BLE_COMPANY_ID = 0xFFFF
BLE_SVC_DATA_UUID = "00004d4a-0000-1000-8000-00805f9b34fb"
TARGET_NAME = f"MJGate-{EXPECTED_DEVICE_ID[-4:]}"
TARGET_MAC_BYTES = bytes.fromhex(EXPECTED_DEVICE_ID.lower())

CHUNK_START = 0x01
CHUNK_END = 0x02

FLAG_DEFS = [
    (0x01, "WIFI_STA"),
    (0x02, "AP_ON"),
    (0x04, "PAIR_OPEN"),
    (0x08, "CH1_ON"),
    (0x10, "CH2_ON"),
    (0x20, "LOCKED_OUT"),
    (0x40, "SLOT0_BOUND"),
]


def decode_flags(flags: int) -> str:
    names = [name for bit, name in FLAG_DEFS if flags & bit]
    return "|".join(names) if names else "NONE"


def chunk_frame(payload: bytes, mtu: int) -> List[bytes]:
    if not payload:
        raise ValueError("cannot chunk empty payload")
    att_max = min(max(mtu - 3, 20), 240)
    max_chunk = (att_max - 3) if att_max > 3 else 17
    chunks: List[bytes] = []
    off = 0
    seq = 0
    total = len(payload)
    while off < total:
        part = payload[off : off + max_chunk]
        flags = 0
        if off == 0:
            flags |= CHUNK_START
        if off + len(part) >= total:
            flags |= CHUNK_END
        chunks.append(bytes([flags, seq & 0xFF, len(part)]) + part)
        off += len(part)
        seq += 1
    return chunks


class BleChunkReassembler:
    def __init__(self) -> None:
        self._buf = bytearray()
        self._expected_seq = 0
        self._in_frame = False

    def reset(self) -> None:
        self._buf.clear()
        self._expected_seq = 0
        self._in_frame = False

    def feed(self, pkt: bytes) -> Optional[bytes]:
        if len(pkt) < 3:
            self.reset()
            return None
        flags, seq, chunk_len = pkt[0], pkt[1], pkt[2]
        if chunk_len > len(pkt) - 3:
            self.reset()
            return None
        if flags & CHUNK_START:
            self._buf.clear()
            self._expected_seq = 0
            self._in_frame = True
        if not self._in_frame or seq != self._expected_seq:
            self.reset()
            return None
        self._buf.extend(pkt[3 : 3 + chunk_len])
        self._expected_seq = (self._expected_seq + 1) & 0xFF
        if flags & CHUNK_END:
            out = bytes(self._buf)
            self.reset()
            return out
        return None


def verify_kat4() -> None:
    payload = bytes(range(45))
    chunks = chunk_frame(payload, mtu=23)
    expected = [
        bytes.fromhex("010011000102030405060708090a0b0c0d0e0f10"),
        bytes.fromhex("0001111112131415161718191a1b1c1d1e1f2021"),
        bytes.fromhex("02020b22232425262728292a2b2c"),
    ]
    require(chunks == expected, f"KAT4 chunk mismatch: got {[c.hex() for c in chunks]}")
    re = BleChunkReassembler()
    assembled = None
    for c in chunks:
        assembled = re.feed(c)
    require(assembled == payload, "KAT4 reassembly round-trip mismatch")
    print("  [PASS] KAT4 BLE MTU=23 3-chunk split & reassembly")


def decode_mjg1_token(token_str: str) -> dict[str, Any]:
    s = token_str.strip()
    require(s.startswith("MJG1:"), "token must start with 'MJG1:'")
    b64 = s[5:]
    pad = "=" * ((4 - (len(b64) % 4)) % 4)
    raw = base64.urlsafe_b64decode(b64 + pad)
    obj = json.loads(raw.decode("utf-8"))
    require(obj.get("v") == 1, f"unsupported MJG1 version: {obj}")
    require("s" in obj and "k" in obj, f"missing slot/key fields in MJG1 token: {obj}")
    return obj


def parse_info_challenge(raw: bytes) -> Tuple[int, int, bytes, bytes]:
    require(len(raw) == 20, f"INFO_CHALLENGE expected 20B, got {len(raw)}B: {raw.hex()}")
    return raw[0], raw[1], raw[2:8], raw[8:20]


async def read_info_challenge(client: BleakClient) -> Tuple[int, int, bytes, bytes]:
    raw = bytes(await client.read_gatt_char(CHR_INFO_UUID))
    ver, flags, mac, nonce = parse_info_challenge(raw)
    require(ver == PROTO_VER, f"INFO_CHALLENGE proto_ver mismatch: got {ver}, want {PROTO_VER}")
    require(mac == TARGET_MAC_BYTES, f"INFO_CHALLENGE MAC mismatch: got {mac.hex()}, want {TARGET_MAC_BYTES.hex()}")
    return ver, flags, mac, nonce


async def send_ble_frame(
    client: BleakClient,
    rx_queue: "asyncio.Queue[bytes]",
    frame: bytes,
    chunk_mtu: int,
    timeout: float = 8.0,
) -> bytes:
    while not rx_queue.empty():
        try:
            rx_queue.get_nowait()
        except asyncio.QueueEmpty:
            break

    chunks = chunk_frame(frame, mtu=chunk_mtu)
    for idx, ch in enumerate(chunks):
        await client.write_gatt_char(CHR_TX_UUID, ch, response=True)
        if idx + 1 < len(chunks):
            await asyncio.sleep(0.02)

    deadline = time.monotonic() + timeout
    while True:
        remain = deadline - time.monotonic()
        if remain <= 0:
            raise TestFailure(f"timed out after {timeout:.1f}s waiting for CMD_RX Notify response")
        try:
            return await asyncio.wait_for(rx_queue.get(), timeout=remain)
        except asyncio.TimeoutError:
            raise TestFailure(f"timed out after {timeout:.1f}s waiting for CMD_RX Notify response")


async def ble_encrypted_cmd(
    client: BleakClient,
    rx_queue: "asyncio.Queue[bytes]",
    session: SlotSession,
    cmd: str,
    args: Optional[dict[str, Any]],
    chunk_mtu: int,
) -> Tuple[dict[str, Any], int]:
    _, _, _, nonce = await read_info_challenge(client)
    ctr = session.next_counter()
    body: dict[str, Any] = {"cmd": cmd}
    if args is not None:
        body["args"] = args
    pt = json.dumps(body, separators=(",", ":")).encode("utf-8")
    frame = seal_frame(session.key, DIR_CLIENT_CMD, session.slot_id, ctr, nonce, pt)
    resp_frame = await send_ble_frame(client, rx_queue, frame, chunk_mtu=chunk_mtu)
    _, resp_pt = open_frame(
        session.key,
        resp_frame,
        expect_dir=DIR_ESP_RESP,
        expect_slot=session.slot_id,
        expect_counter=ctr,
        expect_nonce=make_response_nonce(nonce),
    )
    return json.loads(resp_pt.decode("utf-8")), len(resp_frame)


async def scan_target(timeout: float):
    print(f"\n=== BLE Step 1: Scanning for {TARGET_NAME} ({timeout:.1f}s) ===")
    found = await BleakScanner.discover(timeout=timeout, return_adv=True)
    for addr, (dev, adv) in found.items():
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        name = adv.local_name or dev.name or ""
        if SVC_UUID in uuids or name == TARGET_NAME:
            return dev, adv
    raise TestFailure(f"Could not find {TARGET_NAME} / service {SVC_UUID} within {timeout:.1f}s")


async def run_ble(args: argparse.Namespace) -> int:
    verify_kats()
    verify_kat4()

    dev, adv = await scan_target(args.timeout)
    uuids = [u.lower() for u in (adv.service_uuids or [])]
    name = adv.local_name or dev.name or ""
    mfr = (adv.manufacturer_data or {}).get(BLE_COMPANY_ID)
    svc_data = None
    for k, v in (adv.service_data or {}).items():
        if k.lower() == BLE_SVC_DATA_UUID:
            svc_data = bytes(v)
            break

    print(f"  [PASS] Found BLE device: addr={dev.address} name='{name}' rssi={adv.rssi}dBm")
    require(SVC_UUID in uuids, f"Primary Adv missing 128-bit service UUID {SVC_UUID}; got {uuids}")
    print(f"  [PASS] Primary Adv contains 128-bit Service UUID: {SVC_UUID}")
    require(mfr == TARGET_MAC_BYTES, f"Manufacturer Data 0xFFFF mismatch: got {mfr.hex() if mfr else None}, want {TARGET_MAC_BYTES.hex()}")
    print(f"  [PASS] Manufacturer Data 0xFFFF == {mfr.hex().upper()}")
    if svc_data is not None:
        require(len(svc_data) == 2 and svc_data[0] == PROTO_VER, f"unexpected Service Data 0x4D4A: {svc_data.hex()}")
        print(f"  [PASS] ScanRsp Service Data 0x4D4A: proto=v{svc_data[0]} flags=0x{svc_data[1]:02X} ({decode_flags(svc_data[1])})")
    else:
        print("  [INFO] ScanRsp Service Data 0x4D4A not surfaced by Windows scanner cache (non-fatal)")

    print("\n=== BLE Step 2: Direct GATT Connect (No OS Pairing / Bonding) ===")
    async with BleakClient(dev, timeout=15.0) as client:
        require(client.is_connected, "BleakClient failed to connect")
        mtu = int(getattr(client, "mtu_size", 23) or 23)
        print(f"  [PASS] Connected directly without OS pairing (addr={client.address}, negotiated MTU={mtu})")

        svc = client.services.get_service(SVC_UUID)
        require(svc is not None, f"GATT service {SVC_UUID} missing")
        chr_info = svc.get_characteristic(CHR_INFO_UUID)
        chr_tx = svc.get_characteristic(CHR_TX_UUID)
        chr_rx = svc.get_characteristic(CHR_RX_UUID)
        require(chr_info is not None and "read" in chr_info.properties, f"INFO_CHALLENGE missing/not readable: {chr_info}")
        require(
            chr_tx is not None and ("write" in chr_tx.properties or "write-without-response" in chr_tx.properties),
            f"CMD_TX missing/not writable: {chr_tx}",
        )
        require(chr_rx is not None and "notify" in chr_rx.properties, f"CMD_RX missing/not notifiable: {chr_rx}")
        print(
            f"  [PASS] GATT table verified: "
            f"INFO({chr_info.properties}), TX({chr_tx.properties}), RX({chr_rx.properties})"
        )

        # Read INFO_CHALLENGE twice
        v1, f1, m1, n1 = await read_info_challenge(client)
        v2, f2, m2, n2 = await read_info_challenge(client)
        require(n1 != n2, "consecutive BLE INFO_CHALLENGE nonces were identical!")
        print(
            f"  [PASS] INFO_CHALLENGE x2: 20B proto=v{v2} mac={m2.hex().upper()} "
            f"flags=0x{f2:02X} ({decode_flags(f2)}) distinct 12B nonces"
        )
        print(f"         nonce1={n1.hex()} | nonce2={n2.hex()}")

        # Subscribe to CMD_RX Notify
        reassembler = BleChunkReassembler()
        rx_queue: asyncio.Queue[bytes] = asyncio.Queue()

        def on_notify(_sender: Any, data: bytearray) -> None:
            full = reassembler.feed(bytes(data))
            if full is not None:
                rx_queue.put_nowait(full)

        await client.start_notify(CHR_RX_UUID, on_notify)
        print("  [PASS] Subscribed to CMD_RX Notify (CCCD enabled)")

        # Send 4-byte malformed frame (total len < 36 -> silent drop, no fail_count bump)
        bad_pkt = bytes([0x03, 0x00, 0x04, 0x11, 0x22, 0x33, 0x44])
        await client.write_gatt_char(CHR_TX_UUID, bad_pkt, response=True)
        got_unexpected = False
        try:
            await asyncio.wait_for(rx_queue.get(), timeout=0.8)
            got_unexpected = True
        except asyncio.TimeoutError:
            pass
        require(not got_unexpected, "received unexpected Notify response for malformed 4-byte packet")
        _, f_after, _, _ = await read_info_challenge(client)
        require((f_after & 0x20) == 0, f"LOCKED_OUT flag unexpectedly set after malformed packet: 0x{f_after:02X}")
        print(
            f"  [PASS] Malformed 4-byte frame silently dropped; link healthy "
            f"(flags=0x{f_after:02X} {decode_flags(f_after)})"
        )

        # Optional encrypted BLE tests
        if args.token:
            print("\n=== BLE Step 3: Encrypted Commands via MJG1 Token ===")
            tok = decode_mjg1_token(args.token)
            slot_id = int(tok["s"])
            key = base64.b64decode(tok["k"])
            require(len(key) == 16, f"MJG1 key must be 16B, got {len(key)}B")
            session = SlotSession(slot_id, key, args.counter)

            ping_r, ping_len = await ble_encrypted_cmd(client, rx_queue, session, "ping", None, chunk_mtu=23)
            require(ping_r.get("ok") is True, f"BLE ping failed: {ping_r}")
            print(f"  [PASS] BLE ping (forced MTU=23 17B chunks, resp={ping_len}B): {ping_r}")

            st_r, st_len = await ble_encrypted_cmd(client, rx_queue, session, "status", None, chunk_mtu=mtu)
            require(st_r.get("ok") is True, f"BLE status failed: {st_r}")
            print(
                f"  [PASS] BLE status (native MTU={mtu}, resp={st_len}B): "
                f"fw={st_r.get('fw')} part={st_r.get('ota_part')} link={st_r.get('link')} rssi={st_r.get('rssi')}dBm"
            )

            if args.trigger:
                tr_r, _ = await ble_encrypted_cmd(client, rx_queue, session, "relay_trigger", {"ch": 1}, chunk_mtu=23)
                require(tr_r.get("ok") is True and tr_r.get("ch") == 1, f"BLE CH1 trigger failed: {tr_r}")
                print(f"  [PASS] BLE relay_trigger CH1 (forced MTU=23): {tr_r}")

        elif args.pair:
            print("\n=== BLE Step 3: Full Encrypted BLE E2E (PairBind -> Status -> Trigger -> Logs -> Cleanup) ===")
            require((f_after & 0x40) == 0, "Slot 0 is already bound! Run 'keys del 0' first (or use --token).")
            require((f_after & 0x04) != 0, "Pair window is CLOSED! Run 'pair open 180' (or hold K1 3s) first.")

            _, _, _, pair_nonce = await read_info_challenge(client)
            pk = derive_pair_key(args.pin, pair_nonce)
            bind_pt = b'{"cmd":"pair_bind","args":{"name":"BLEVerify"}}'
            bind_frame = seal_frame(pk, DIR_PAIR_BIND, 0, 1, pair_nonce, bind_pt)
            bind_resp_frame = await send_ble_frame(client, rx_queue, bind_frame, chunk_mtu=23)
            _, bind_resp_pt = open_frame(
                pk,
                bind_resp_frame,
                expect_dir=DIR_PAIR_RESP,
                expect_slot=0,
                expect_counter=1,
                expect_nonce=make_response_nonce(pair_nonce),
            )
            bind_resp = json.loads(bind_resp_pt.decode("utf-8"))
            require(bind_resp.get("ok") is True and bind_resp.get("slot_id") == 0, f"BLE pair_bind failed: {bind_resp}")
            slot0_key = base64.b64decode(bind_resp["key_b64"])
            session = SlotSession(0, slot0_key, int(bind_resp["next_counter"]))
            print(
                f"  [PASS] BLE pair_bind (forced MTU=23 17B chunks): "
                f"slot=0 ADMIN, next_counter={session.peek_next()}"
            )

            cleaned = False
            try:
                st_r, st_len = await ble_encrypted_cmd(client, rx_queue, session, "status", None, chunk_mtu=23)
                require(st_r.get("ok") is True, f"BLE status failed: {st_r}")
                print(
                    f"  [PASS] BLE status (forced MTU=23, resp={st_len}B): "
                    f"fw={st_r.get('fw')} part={st_r.get('ota_part')} link={st_r.get('link')}"
                )

                tr_r, _ = await ble_encrypted_cmd(client, rx_queue, session, "relay_trigger", {"ch": 1}, chunk_mtu=23)
                require(tr_r.get("ok") is True and tr_r.get("ch") == 1, f"BLE CH1 trigger failed: {tr_r}")
                print(f"  [PASS] BLE relay_trigger CH1 (forced MTU=23): {tr_r}")

                lg_r, lg_len = await ble_encrypted_cmd(
                    client, rx_queue, session, "logs_get", {"limit": 20}, chunk_mtu=mtu
                )
                require(lg_r.get("ok") is True and isinstance(lg_r.get("has_more"), bool), f"BLE logs_get failed: {lg_r}")
                print(
                    f"  [PASS] BLE multi-chunk logs_get(limit=20, native MTU={mtu}, resp={lg_len}B): "
                    f"{len(lg_r.get('logs', []))} entries, has_more={lg_r.get('has_more')}"
                )

                if args.keep_slot0:
                    print("  [INFO] Keeping Slot 0 bound (--keep-slot0)")
                    cleaned = True
                else:
                    del_r, _ = await ble_encrypted_cmd(
                        client, rx_queue, session, "key_del", {"slot_id": 0}, chunk_mtu=23
                    )
                    require(del_r.get("ok") is True, f"BLE cleanup key_del 0 failed: {del_r}")
                    _, f_end, _, _ = await read_info_challenge(client)
                    require((f_end & 0x40) == 0, f"SLOT0_BOUND bit still set after key_del: 0x{f_end:02X}")
                    cleaned = True
                    print(f"  [PASS] BLE cleanup: Slot 0 deleted (flags=0x{f_end:02X} {decode_flags(f_end)})")
            finally:
                if not cleaned and not args.keep_slot0:
                    try:
                        await ble_encrypted_cmd(client, rx_queue, session, "key_del", {"slot_id": 0}, chunk_mtu=23)
                        print("  [WARN] Emergency BLE Slot 0 cleanup succeeded.")
                    except Exception as exc:
                        print(f"  [WARN] Emergency BLE Slot 0 cleanup failed ({exc}); run 'keys del 0' on TTL.")

        await client.stop_notify(CHR_RX_UUID)

    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="MJGate BLE GATT & encrypted protocol verifier")
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--scan-only", action="store_true", help="Read-only Adv/GATT/INFO_CHALLENGE/Notify check")
    mode.add_argument("--token", default=None, help="MJG1:... token for encrypted BLE ping/status test")
    mode.add_argument("--pair", action="store_true", help="Full BLE pair_bind + encrypted E2E (requires unbound + pair_open)")
    ap.add_argument("--counter", type=int, default=1, help="Starting counter for --token mode (default: 1)")
    ap.add_argument("--trigger", action="store_true", help="Also trigger CH1 in --token mode")
    ap.add_argument("--pin", default="48291736", help="8-digit Setup PIN for --pair mode (default: 48291736)")
    ap.add_argument("--keep-slot0", action="store_true", help="Leave Slot 0 bound after --pair mode")
    ap.add_argument("--timeout", type=float, default=8.0, help="BLE scan timeout in seconds (default: 8.0)")
    args = ap.parse_args()

    try:
        rc = asyncio.run(run_ble(args))
        print("\n=== BLE VERIFICATION OVERALL: PASS ===")
        return rc
    except TestFailure as exc:
        print(f"\n[FAIL] {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"\n[ERROR] {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
