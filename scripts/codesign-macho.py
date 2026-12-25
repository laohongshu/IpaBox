#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Ad-hoc Apple Mach-O code signer with XML + DER entitlements.

Updates LC_CODE_SIGNATURE and __LINKEDIT on an arm64/arm64e Mach-O binary so both
iDroid/IpaBox ikernel (codesign.cpp csops) and iOS dyld see a valid CodeDirectory
and embedded entitlements without needing macOS codesign.
"""

from __future__ import annotations

import hashlib
import plistlib
import struct
import sys
from pathlib import Path

MH_MAGIC_64 = 0xFEEDFACF
LC_SEGMENT_64 = 0x19
LC_CODE_SIGNATURE = 0x1D

CSMAGIC_EMBEDDED_SIGNATURE = 0xFADE0CC0
CSMAGIC_REQUIREMENTS = 0xFADE0C01
CSMAGIC_CODEDIRECTORY = 0xFADE0C02
CSMAGIC_EMBEDDED_ENTITLEMENTS = 0xFADE7171
CSMAGIC_EMBEDDED_DER_ENTITLEMENTS = 0xFADE7172
CSMAGIC_BLOBWRAPPER = 0xFADE0B01

CSSLOT_CODEDIRECTORY = 0x0
CSSLOT_REQUIREMENTS = 0x2
CSSLOT_ENTITLEMENTS = 0x5
CSSLOT_DER_ENTITLEMENTS = 0x7
CSSLOT_SIGNATURESLOT = 0x10000

CS_ADHOC = 0x2
CS_EXECSEG_MAIN_BINARY = 0x1
MH_EXECUTE = 0x2
PAGE_SHIFT = 14
PAGE_SIZE = 1 << PAGE_SHIFT


def _der_len(n: int) -> bytes:
    if n < 0x80:
        return bytes([n])
    raw = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(raw)]) + raw


def _der_tlv(tag: int, body: bytes) -> bytes:
    return bytes([tag]) + _der_len(len(body)) + body


def encode_der_entitlements(entitlements: dict) -> bytes:
    """Encode Apple CE entitlements plist dict into a 0xfade7172 DER blob."""
    items = bytearray()
    for key in sorted(entitlements.keys(), key=lambda s: s.encode("utf-8")):
        val = entitlements[key]
        k_der = _der_tlv(0x0C, key.encode("utf-8"))
        if isinstance(val, bool):
            v_der = _der_tlv(0x01, b"\xff" if val else b"\x00")
        elif isinstance(val, str):
            v_der = _der_tlv(0x0C, val.encode("utf-8"))
        elif isinstance(val, list):
            arr = bytearray()
            for item in val:
                if not isinstance(item, str):
                    raise ValueError(f"Unsupported entitlement array item for {key}: {type(item)}")
                arr.extend(_der_tlv(0x0C, item.encode("utf-8")))
            v_der = _der_tlv(0x30, bytes(arr))
        else:
            raise ValueError(f"Unsupported entitlement value type for {key}: {type(val)}")
        items.extend(_der_tlv(0x30, k_der + v_der))
    dict_ctx = _der_tlv(0xB0, bytes(items))
    app_body = _der_tlv(0x02, b"\x01") + dict_ctx
    der_payload = _der_tlv(0x70, app_body)
    return struct.pack(">II", CSMAGIC_EMBEDDED_DER_ENTITLEMENTS, len(der_payload) + 8) + der_payload


def _wrap_blob(magic: int, payload: bytes) -> bytes:
    return struct.pack(">II", magic, len(payload) + 8) + payload


def build_superblob(
    code_bytes: bytes,
    ident: str,
    xml_bytes: bytes | None,
    der_blob: bytes | None,
    exec_seg_limit: int,
    exec_seg_flags: int = CS_EXECSEG_MAIN_BINARY,
) -> bytes:
    xml_blob = _wrap_blob(CSMAGIC_EMBEDDED_ENTITLEMENTS, xml_bytes) if xml_bytes is not None else None
    req_blob = struct.pack(">III", CSMAGIC_REQUIREMENTS, 12, 0)
    cms_blob = struct.pack(">II", CSMAGIC_BLOBWRAPPER, 8)

    has_ents = xml_blob is not None and der_blob is not None
    n_special = 7 if has_ents else 2
    code_limit = len(code_bytes)
    n_code = (code_limit + PAGE_SIZE - 1) // PAGE_SIZE

    ident_bytes = ident.encode("utf-8") + b"\x00"
    cd_header_size = 88  # CS_CodeDirectory v0x20400
    ident_offset = cd_header_size
    hash_offset = ident_offset + len(ident_bytes) + n_special * 32
    cd_total_size = hash_offset + n_code * 32

    cd_header = struct.pack(
        ">9I4B4I4Q",
        CSMAGIC_CODEDIRECTORY,
        cd_total_size,
        0x00020400,
        CS_ADHOC,
        hash_offset,
        ident_offset,
        n_special,
        n_code,
        code_limit,
        32,  # hashSize (SHA-256)
        2,   # hashType (SHA-256)
        0,   # platform
        PAGE_SHIFT,
        0,   # spare2
        0,   # scatterOffset
        0,   # teamOffset
        0,   # spare3
        0,   # codeLimit64
        0,   # execSegBase
        exec_seg_limit,
        exec_seg_flags,
    )
    assert len(cd_header) == cd_header_size

    special_slots: dict[int, bytes] = {
        2: hashlib.sha256(req_blob).digest(),
    }
    if has_ents and xml_blob is not None and der_blob is not None:
        special_slots[5] = hashlib.sha256(xml_blob).digest()
        special_slots[7] = hashlib.sha256(der_blob).digest()

    special_bytes = bytearray()
    for slot_idx in range(n_special, 0, -1):
        special_bytes.extend(special_slots.get(slot_idx, b"\x00" * 32))

    code_hashes = bytearray()
    for off in range(0, code_limit, PAGE_SIZE):
        code_hashes.extend(hashlib.sha256(code_bytes[off : off + PAGE_SIZE]).digest())

    cd_blob = cd_header + ident_bytes + bytes(special_bytes) + bytes(code_hashes)
    assert len(cd_blob) == cd_total_size

    blobs = [
        (CSSLOT_CODEDIRECTORY, cd_blob),
        (CSSLOT_REQUIREMENTS, req_blob),
    ]
    if has_ents and xml_blob is not None and der_blob is not None:
        blobs.append((CSSLOT_ENTITLEMENTS, xml_blob))
        blobs.append((CSSLOT_DER_ENTITLEMENTS, der_blob))
    blobs.append((CSSLOT_SIGNATURESLOT, cms_blob))
    index_size = 12 + len(blobs) * 8
    total_size = index_size + sum(len(b) for _, b in blobs)

    out = bytearray(struct.pack(">III", CSMAGIC_EMBEDDED_SIGNATURE, total_size, len(blobs)))
    cur_off = index_size
    for btype, bdata in blobs:
        out.extend(struct.pack(">II", btype, cur_off))
        cur_off += len(bdata)
    for _, bdata in blobs:
        out.extend(bdata)
    return bytes(out)


def sign_macho(binary_path: Path, entitlements_path: Path | None, ident: str | None = None) -> int:
    raw = bytearray(binary_path.read_bytes())
    xml_bytes: bytes | None = None
    der_blob: bytes | None = None
    if entitlements_path is not None:
        xml_bytes = entitlements_path.read_bytes()
        ent_dict = plistlib.loads(xml_bytes)
        der_blob = encode_der_entitlements(ent_dict)

    magic, _, _, filetype, ncmds, sizeofcmds, _, _ = struct.unpack_from("<IIIIIIII", raw, 0)
    if magic != MH_MAGIC_64:
        raise ValueError(f"Expected thin 64-bit Mach-O ({hex(MH_MAGIC_64)}), got {hex(magic)}")
    exec_seg_flags = CS_EXECSEG_MAIN_BINARY if filetype == MH_EXECUTE else 0

    off = 32
    linkedit_cmd_off = None
    linkedit_fileoff = 0
    codesig_cmd_off = None
    codesig_dataoff = None
    text_filesize = 0

    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", raw, off)
        if cmd == LC_SEGMENT_64:
            segname = raw[off + 8 : off + 24].split(b"\x00", 1)[0].decode("utf-8", "replace")
            _, vmsize, fileoff, filesize = struct.unpack_from("<QQQQ", raw, off + 24)
            if segname == "__TEXT":
                text_filesize = filesize
            elif segname == "__LINKEDIT":
                linkedit_cmd_off = off
                linkedit_fileoff = fileoff
        elif cmd == LC_CODE_SIGNATURE:
            codesig_cmd_off = off
            codesig_dataoff = struct.unpack_from("<I", raw, off + 8)[0]
        off += cmdsize
        if off > 32 + sizeofcmds:
            break

    if linkedit_cmd_off is None or codesig_cmd_off is None or codesig_dataoff is None:
        raise ValueError("Mach-O missing __LINKEDIT or LC_CODE_SIGNATURE (link with -adhoc_codesign)")

    ident_str = ident or binary_path.name
    probe = build_superblob(bytes(raw[:codesig_dataoff]), ident_str, xml_bytes, der_blob, text_filesize, exec_seg_flags)
    padded_sig_size = (len(probe) + 15) & ~15
    new_linkedit_filesize = (codesig_dataoff - linkedit_fileoff) + padded_sig_size
    new_linkedit_vmsize = (new_linkedit_filesize + PAGE_SIZE - 1) & ~(PAGE_SIZE - 1)

    struct.pack_into("<I", raw, codesig_cmd_off + 12, padded_sig_size)
    struct.pack_into("<Q", raw, linkedit_cmd_off + 32, new_linkedit_vmsize)
    struct.pack_into("<Q", raw, linkedit_cmd_off + 48, new_linkedit_filesize)

    superblob = build_superblob(bytes(raw[:codesig_dataoff]), ident_str, xml_bytes, der_blob, text_filesize, exec_seg_flags)
    assert len(superblob) <= padded_sig_size
    padded = superblob + b"\x00" * (padded_sig_size - len(superblob))

    signed = bytes(raw[:codesig_dataoff]) + padded
    binary_path.write_bytes(signed)
    return len(signed)


def main() -> int:
    if len(sys.argv) < 3:
        print(f"Usage: {sys.argv[0]} <macho-binary> <entitlements.plist|--none> [identifier]", file=sys.stderr)
        return 2
    binary_path = Path(sys.argv[1])
    ent_arg = sys.argv[2]
    ent_path = None if ent_arg in ("-", "--none", "--no-entitlements") else Path(ent_arg)
    ident = sys.argv[3] if len(sys.argv) >= 4 else None
    total = sign_macho(binary_path, ent_path, ident)
    print(f"Signed {binary_path} ({total} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
