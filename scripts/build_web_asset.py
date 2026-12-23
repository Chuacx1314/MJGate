#!/usr/bin/env python3
"""Validate pure-JS AES-128-GCM in emergency.html via Node.js (KAT1-3 + tamper + UTF-8)
and emit compressed firmware/mj_gate_ctrl/src/web/emergency.html.gz.
"""

from __future__ import annotations

import gzip
import pathlib
import subprocess
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parents[1]
SRC_HTML = REPO_ROOT / "firmware" / "mj_gate_ctrl" / "src" / "web" / "emergency.html"
OUT_GZ = REPO_ROOT / "firmware" / "mj_gate_ctrl" / "src" / "web" / "emergency.html.gz"


def extract_crypto_js(html: str) -> str:
    begin = "/* MJG_CRYPTO_BEGIN */"
    end = "/* MJG_CRYPTO_END */"
    i = html.find(begin)
    j = html.find(end)
    if i < 0 or j < 0 or j <= i:
        raise RuntimeError("Missing MJG_CRYPTO_BEGIN/END markers in emergency.html")
    return html[i + len(begin) : j].strip()


def run_node_kat(js_code: str) -> None:
    test_driver = r"""
const assert = require("assert");
const hexToBytes = (h) => new Uint8Array(Buffer.from(h, "hex"));
const bytesToHex = (b) => Buffer.from(b).toString("hex");
""" + "\n" + js_code + r"""

const C = globalThis.MJGCrypto;
assert(C, "MJGCrypto not exported");

// KAT 1: CMD REQ
const key1 = hexToBytes("00112233445566778899aabbccddeeff");
const nonce1 = hexToBytes("a1b2c3d4e5f60718293a4b5c");
const pt1 = C.utf8Enc('{"cmd":"relay_trigger","args":{"ch":1}}');
const exp1 = "010101002a000000a1b2c3d4e5f60718293a4b5c3d95c3ccd2b4fe439009ccd82747510214c881876382d8bdfb5bd0e971c9879c9faba5ee19ff302ea8cbd983af923a3590b12855c9248b";
const got1 = C.sealFrame(key1, 0x01, 1, 42, nonce1, pt1);
assert.strictEqual(bytesToHex(got1), exp1, "KAT1 mismatch!");

// KAT 2: CMD RESP (nonce[11] ^ 0xFF)
const exp2 = hexToBytes("010201002a000000a1b2c3d4e5f60718293a4ba3e95d2cd0f3bc0bf6dd9dacf19df5472953948f2cb81e99a6861448067248aaeb7ec3");
const pt2 = C.openFrame(key1, exp2, 0x02, 1, 42, nonce1);
assert.strictEqual(C.utf8Dec(pt2), '{"ok":true,"ch":1}', "KAT2 mismatch!");

// Tamper rejection
const bad = new Uint8Array(exp2);
bad[bad.length - 1] ^= 0x01;
assert.throws(() => C.openFrame(key1, bad, 0x02, 1, 42, nonce1), "Tamper not rejected!");

// Nonce flip rejection
const badNonce = new Uint8Array(exp2);
badNonce[19] ^= 0x01;
assert.throws(() => C.openFrame(key1, badNonce, 0x02, 1, 42, nonce1), "Bad nonce flip not rejected!");

// KAT 3: PairBind frame using derived pair_key
const pairKey = hexToBytes("349c9d70ebfa80000c2f90d76aa4f414");
const nonce3 = hexToBytes("102132435465768798a9bacb");
const pt3 = C.utf8Enc('{"cmd":"pair_bind","args":{"name":"OwnerPhone"}}');
const exp3 = "0103000001000000102132435465768798a9bacbab0a6f3546db5b14e782f62338b81a78123c6b583e9267c58933984a99c1458c4587b6ff190935fe8224ecc754567daa27230743111a3d7cbaf56d31de95b1d0";
const got3 = C.sealFrame(pairKey, 0x03, 0, 1, nonce3, pt3);
assert.strictEqual(bytesToHex(got3), exp3, "KAT3 mismatch!");

// UTF-8 Chinese round-trip
const zhPt = C.utf8Enc('{"cmd":"net_set","args":{"ble_name":"大门控制器测试"}}');
const zhFrame = C.sealFrame(key1, 0x01, 1, 99, nonce1, zhPt);
const zhRespNonce = new Uint8Array(nonce1); zhRespNonce[11] ^= 0xff;
const zhResp = C.sealFrame(key1, 0x02, 1, 99, zhRespNonce, zhPt);
assert.strictEqual(C.utf8Dec(C.openFrame(key1, zhResp, 0x02, 1, 99, nonce1)), '{"cmd":"net_set","args":{"ble_name":"大门控制器测试"}}');
assert(zhFrame.length === 20 + zhPt.length + 16);

// MJG1: Base64URL (no padding) round-trip
const sampleJson = JSON.stringify({
  v: 1, id: "844693E6F7E0", s: 2, r: "A", n: "测试手机",
  k: Buffer.from(key1).toString("base64"), l1: "大门", l2: "单扇门"
});
const tok = "MJG1:" + Buffer.from(sampleJson, "utf8").toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const parsed = C.parseToken(tok);
assert.strictEqual(parsed.devId, "844693E6F7E0");
assert.strictEqual(parsed.slotId, 2);
assert.strictEqual(parsed.role, "ADMIN");
assert.strictEqual(parsed.name, "测试手机");
assert.strictEqual(parsed.l1, "大门");
assert.strictEqual(bytesToHex(parsed.key), "00112233445566778899aabbccddeeff");

console.log("[PASS] Node.js JS AES-128-GCM KAT1/KAT2/KAT3 + tamper + nonce-flip + UTF-8 + MJG1 all passed!");
"""
    proc = subprocess.run(["node", "-"], input=test_driver.encode("utf-8"), capture_output=True, timeout=15)
    sys.stdout.write(proc.stdout.decode("utf-8", errors="replace"))
    if proc.returncode != 0:
        sys.stderr.write(proc.stderr.decode("utf-8", errors="replace"))
        raise SystemExit(proc.returncode)


def main() -> int:
    html = SRC_HTML.read_text(encoding="utf-8")
    js_code = extract_crypto_js(html)
    run_node_kat(js_code)

    raw_bytes = html.encode("utf-8")
    gz_bytes = gzip.compress(raw_bytes, compresslevel=9, mtime=0)
    OUT_GZ.write_bytes(gz_bytes)
    print(f"[OK] Built {OUT_GZ.name}: raw={len(raw_bytes):,}B -> gzip={len(gz_bytes):,}B ({len(gz_bytes)/len(raw_bytes)*100:.1f}%)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
