#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Mach-O header & entitlement helper for IpaBox guest binaries.

Commands:
  macho-edit.py arm64e <file>
      Marks a thin arm64 Mach-O binary/dylib as arm64e (0x80000002).
  macho-edit.py weak <file> <install_name>
      Adds LC_LOAD_WEAK_DYLIB for <install_name> once into Mach-O header padding.
  macho-edit.py merge-entitlements <macho_file> <extra_plist> <out_plist>
      Extracts existing XML entitlements from <macho_file>'s LC_CODE_SIGNATURE,
      merges <extra_plist> entries on top, and writes <out_plist>.
"""

from __future__ import annotations

import plistlib
import struct
import sys
from pathlib import Path

MH_MAGIC_64 = 0xFEEDFACF
CPU_TYPE_ARM64 = 0x0100000C
CPU_SUBTYPE_ARM64E_ABI = 0x80000002
LC_SEGMENT_64 = 0x19
LC_CODE_SIGNATURE = 0x1D
LC_LOAD_WEAK_DYLIB = 0x80000018
CSMAGIC_EMBEDDED_SIGNATURE = 0xFADE0CC0
CSMAGIC_EMBEDDED_ENTITLEMENTS = 0xFADE7171


def _iter_commands(buf: bytes | bytearray):
    magic, cputype = struct.unpack_from("<II", buf, 0)
    if (magic, cputype) != (MH_MAGIC_64, CPU_TYPE_ARM64):
        raise ValueError(f"Not a thin arm64 Mach-O: magic={magic:#x} cputype={cputype:#x}")
    ncmds, sizeofcmds = struct.unpack_from("<II", buf, 16)
    at = 32
    for _ in range(ncmds):
        cmd, length = struct.unpack_from("<II", buf, at)
        yield cmd, at, length
        at += length
    if at != 32 + sizeofcmds:
        raise ValueError("Corrupt Mach-O load commands")


def mark_arm64e(buf: bytearray) -> None:
    list(_iter_commands(buf))
    struct.pack_into("<I", buf, 8, CPU_SUBTYPE_ARM64E_ABI)


def add_weak_dylib(buf: bytearray, library: str) -> None:
    name = library.encode("utf-8") + b"\x00"
    name += b"\x00" * (-len(name) % 8)
    first_data = len(buf)
    for cmd, at, length in _iter_commands(buf):
        if cmd == LC_LOAD_WEAK_DYLIB and bytes(buf[at + 24 : at + length]) == name:
            return
        if cmd == LC_SEGMENT_64:
            for sect in range(at + 72, at + length, 80):
                offset = struct.unpack_from("<I", buf, sect + 48)[0]
                if offset:
                    first_data = min(first_data, offset)
    ncmds, sizeofcmds = struct.unpack_from("<II", buf, 16)
    new_cmd = struct.pack("<IIIIII", LC_LOAD_WEAK_DYLIB, 24 + len(name), 24, 2, 0, 0) + name
    end = 32 + sizeofcmds
    if end + len(new_cmd) > first_data or any(buf[end : end + len(new_cmd)]):
        raise ValueError("No free header padding for LC_LOAD_WEAK_DYLIB")
    buf[end : end + len(new_cmd)] = new_cmd
    struct.pack_into("<II", buf, 16, ncmds + 1, sizeofcmds + len(new_cmd))


def extract_xml_entitlements(buf: bytes) -> dict:
    for cmd, at, _ in _iter_commands(buf):
        if cmd == LC_CODE_SIGNATURE:
            doff, dsize = struct.unpack_from("<II", buf, at + 8)
            cs = buf[doff : doff + dsize]
            smagic, _, count = struct.unpack_from(">III", cs, 0)
            if smagic != CSMAGIC_EMBEDDED_SIGNATURE:
                raise ValueError(f"Unexpected code signature magic {smagic:#x}")
            for i in range(count):
                _, boff = struct.unpack_from(">II", cs, 12 + i * 8)
                bmagic, blen = struct.unpack_from(">II", cs, boff)
                if bmagic == CSMAGIC_EMBEDDED_ENTITLEMENTS:
                    return plistlib.loads(cs[boff + 8 : boff + blen])
    return {}


def main(argv: list[str]) -> int:
    if len(argv) == 2 and argv[0] == "arm64e":
        p = Path(argv[1])
        buf = bytearray(p.read_bytes())
        mark_arm64e(buf)
        p.write_bytes(buf)
        return 0
    if len(argv) == 3 and argv[0] == "weak":
        p = Path(argv[1])
        buf = bytearray(p.read_bytes())
        add_weak_dylib(buf, argv[2])
        p.write_bytes(buf)
        return 0
    if len(argv) == 4 and argv[0] == "merge-entitlements":
        macho_path, extra_path, out_path = Path(argv[1]), Path(argv[2]), Path(argv[3])
        merged = extract_xml_entitlements(macho_path.read_bytes())
        extra = plistlib.loads(extra_path.read_bytes())
        merged.update(extra)
        out_path.write_bytes(plistlib.dumps(merged, fmt=plistlib.FMT_XML, sort_keys=True))
        return 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
