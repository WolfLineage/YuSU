#!/usr/bin/env python3
"""Verify sidecar firmware ARM64 Image headers and size caps."""
import struct
import sys

CHECKS = [
    (0x10000, "outer"),
    (0x100000, "inner"),
]


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: verify_image.py <outer.bin> <inner.bin>", file=sys.stderr)
        return 2
    for path, (cap, label) in zip(sys.argv[1:], CHECKS):
        data = open(path, "rb").read()
        if len(data) < 64:
            raise SystemExit(f"{label}: too small ({len(data)} bytes)")
        magic = struct.unpack_from("<I", data, 56)[0]
        if magic != 0x644D5241:
            raise SystemExit(f"{label}: bad ARM64 Image magic 0x{magic:08x}")
        image_size = struct.unpack_from("<Q", data, 16)[0]
        if len(data) > cap:
            raise SystemExit(f"{label}: size {len(data)} exceeds cap {cap}")
        print(f"{path}: {len(data)} bytes, header image_size=0x{image_size:x}, magic ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
