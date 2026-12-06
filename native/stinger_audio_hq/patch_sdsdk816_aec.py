"""
Stinger Call Echo Fix: surgical, verified patcher for Carlinkit Tbox Ultra /system/bin/sdsdk816.

Root causes fixed:
1. WebRTC AEC ExtendedFilter default: 0 (12 partitions / 48 ms tail) -> 1 (32 partitions / 128 ms tail, 16-block lookahead)
   File offset 0xa151c (VA 0xa251c, ARM): mov r1, #0 (e3a01000) -> mov r1, #1 (e3a01001)
2. WebRTC AEC DelayAgnostic default: 0 (disabled, rigid hardcoded 260ms WBS / 180ms NBS) -> 1 (automatic 0..500 ms tracking)
   File offset 0xa155c (VA 0xa255c, ARM): mov r1, #0 (e3a01000) -> mov r1, #1 (e3a01001)
3. WebRTC AGC fixed compression gain: +9 dB -> +3 dB (prevents amplifying residual echo & overdriving remote earpiece)
   File offset 0xf42a6 (VA 0xf52a6, Thumb): movs r1, #9 (2109) -> movs r1, #3 (2103)
4. WebRTC AGC target level: 3 (-3 dBFS, near-clipping) -> 9 (-9 dBFS, clean telephony headroom w/ limiter active)
   File offset 0x1ac9ac (VA 0x1af9ac, .data): 0x03 -> 0x09

Deployed via BootGuard-guarded bind mount (/system/etc/stinger_audio/sdsdk816.aecfix -> /system/bin/sdsdk816);
stock /system/bin/sdsdk816 remains untouched.
"""
import argparse
import hashlib
import os
import shutil
import subprocess
import sys

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OUT_PATH = os.path.join(SCRIPT_DIR, "build", "sdsdk816.aecfix")

PATCHES = [
    # (name, file_offset, expected_old_bytes, new_bytes)
    ("ExtendedFilter default 0->1 (VA 0xa251c)", 0xA151C, bytes.fromhex("0010a0e3"), bytes.fromhex("0110a0e3")),
    ("DelayAgnostic  default 0->1 (VA 0xa255c)", 0xA155C, bytes.fromhex("0010a0e3"), bytes.fromhex("0110a0e3")),
    ("AGC compression_gain_db 9->3 (VA 0xf52a6)", 0xF42A6, bytes.fromhex("0921"), bytes.fromhex("0321")),
    ("AGC target_level_dbfs 3->9 (VA 0x1af9ac)", 0x1AC9AC, bytes.fromhex("03"), bytes.fromhex("09")),
]

def find_objdump(explicit: str | None) -> str | None:
    if explicit and os.path.isfile(explicit):
        return explicit
    return shutil.which("llvm-objdump")

def main():
    parser = argparse.ArgumentParser(description="Surgical WebRTC AEC/AGC patcher for Carlinkit sdsdk816")
    parser.add_argument("stock_path", help="Path to stock /system/bin/sdsdk816 pulled from device")
    parser.add_argument("-o", "--out", default=DEFAULT_OUT_PATH, help="Output path for patched binary")
    parser.add_argument("--objdump", default=None, help="Optional path to llvm-objdump for verification")
    args = parser.parse_args()

    with open(args.stock_path, "rb") as f:
        data = bytearray(f.read())

    orig_sha = hashlib.sha256(data).hexdigest()
    print(f"Stock sdsdk816: {len(data)} bytes, SHA-256={orig_sha[:16]}...")

    for name, off, old, new in PATCHES:
        actual = bytes(data[off : off + len(old)])
        if actual != old:
            raise RuntimeError(f"Mismatch at {name} (off=0x{off:x}): expected {old.hex()}, got {actual.hex()}")
        data[off : off + len(new)] = new
        print(f"  PATCHED {name}: {old.hex()} -> {new.hex()}")

    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "wb") as f:
        f.write(data)

    new_sha = hashlib.sha256(data).hexdigest()
    print(f"Wrote {args.out} ({len(data)} bytes, SHA-256={new_sha[:16]}...)")

    objdump = find_objdump(args.objdump)
    if objdump:
        print("\n=== Disassembly Verification (ARM 0xa2514..0xa2568) ===")
        print(subprocess.check_output(
            [objdump, "-d", "--start-address=0xa2514", "--stop-address=0xa2568", args.out],
            text=True, errors="ignore",
        ).strip())

        print("\n=== Disassembly Verification (Thumb 0xf52a0..0xf52b0) ===")
        print(subprocess.check_output(
            [objdump, "-d", "--triple=thumbv7a-linux-androideabi", "--start-address=0xf52a0", "--stop-address=0xf52b0", args.out],
            text=True, errors="ignore",
        ).strip())

if __name__ == "__main__":
    main()
