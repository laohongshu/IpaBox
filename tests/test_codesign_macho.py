#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit and structural tests for scripts/codesign-macho.py and build/guest/ipabox-daemon."""

from __future__ import annotations

import hashlib
import importlib.util
import plistlib
import struct
import subprocess
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CODESIGN_PY = ROOT / "scripts" / "codesign-macho.py"
MACHO_EDIT_PY = ROOT / "scripts" / "macho-edit.py"

spec = importlib.util.spec_from_file_location("codesign_macho", CODESIGN_PY)
assert spec and spec.loader
codesign_macho = importlib.util.module_from_spec(spec)
spec.loader.exec_module(codesign_macho)

edit_spec = importlib.util.spec_from_file_location("macho_edit", MACHO_EDIT_PY)
assert edit_spec and edit_spec.loader
macho_edit = importlib.util.module_from_spec(edit_spec)
edit_spec.loader.exec_module(macho_edit)


def test_der_matches_known_good_prefix() -> None:
    ents = {
        "platform-application": True,
        "com.apple.private.security.no-sandbox": True,
        "com.apple.private.security.container-manager": True,
        "com.apple.private.MobileContainerManager.allowed": True,
        "com.apple.lsapplicationworkspace.rebuildappdatabases": True,
        "com.apple.private.coreservices.canmaplsdatabase": True,
    }
    der = codesign_macho.encode_der_entitlements(ents)
    expected_hex = (
        "fade71720000013570820129020101b082012230390c34636f6d2e6170706c652e6c736170706c"
        "69636174696f6e776f726b73706163652e72656275696c646170706461746162617365730101ff"
        "30350c30636f6d2e6170706c652e707269766174652e4d6f62696c65436f6e7461696e65724d"
        "616e616765722e616c6c6f7765640101ff30340c2f636f6d2e6170706c652e70726976617465"
        "2e636f726573657276696365732e63616e6d61706c7364617461626173650101ff30310c2c63"
        "6f6d2e6170706c652e707269766174652e73656375726974792e636f6e7461696e65722d6d61"
        "6e616765720101ff302a0c25636f6d2e6170706c652e707269766174652e7365637572697479"
        "2e6e6f2d73616e64626f780101ff30190c14706c6174666f726d2d6170706c69636174696f6e0101ff"
    )
    assert der.hex() == expected_hex, f"DER mismatch:\n got={der.hex()}\n exp={expected_hex}"


def test_der_string_array_entitlement() -> None:
    ents = {
        "com.apple.private.tcc.allow": ["kTCCServicePhotos", "kTCCServicePhotosAdd"],
    }
    der = codesign_macho.encode_der_entitlements(ents)
    assert b"com.apple.private.tcc.allow" in der
    assert b"\x30" in der
    assert b"\x0c\x11kTCCServicePhotos\x0c\x14kTCCServicePhotosAdd" in der


def test_der_matches_upstream_apk_if_present() -> None:
    apk = Path("/mnt/c/work2/iDroid/build/apk/upstream/iDroid-1266b87.apk")
    if not apk.is_file():
        apk = Path("c:/work2/iDroid/build/apk/upstream/iDroid-1266b87.apk")
    if not apk.is_file():
        return
    with zipfile.ZipFile(apk) as z:
        data = z.read("assets/installer/idroid-installd")
    _, _, _, _, ncmds, _, _, _ = struct.unpack_from("<IIIIIIII", data, 0)
    off = 32
    cs = None
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", data, off)
        if cmd == 0x1D:
            doff, dsize = struct.unpack_from("<II", data, off + 8)
            cs = data[doff : doff + dsize]
            break
        off += cmdsize
    assert cs is not None
    _, _, count = struct.unpack_from(">III", cs, 0)
    xml_blob = der_blob = None
    for i in range(count):
        _, boff = struct.unpack_from(">II", cs, 12 + i * 8)
        bmagic, blen = struct.unpack_from(">II", cs, boff)
        if bmagic == 0xFADE7171:
            xml_blob = cs[boff + 8 : boff + blen]
        elif bmagic == 0xFADE7172:
            der_blob = cs[boff : boff + blen]
    assert xml_blob and der_blob
    reencoded = codesign_macho.encode_der_entitlements(plistlib.loads(xml_blob))
    assert reencoded == der_blob


def test_built_daemon_if_present() -> None:
    daemon = ROOT / "build" / "guest" / "ipabox-daemon"
    if not daemon.is_file():
        print("skip built daemon checks (not yet built)")
        return
    data = daemon.read_bytes()
    magic, cputype, _, filetype, ncmds, sizeofcmds, _, _ = struct.unpack_from("<IIIIIIII", data, 0)
    assert magic == 0xFEEDFACF
    assert cputype == 0x0100000C
    assert filetype == 2  # MH_EXECUTE

    off = 32
    linkedit_fs = linkedit_off = None
    codesig_off = codesig_sz = None
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", data, off)
        if cmd == 0x19:
            seg = data[off + 8 : off + 24].split(b"\x00", 1)[0].decode()
            if seg == "__LINKEDIT":
                _, _, linkedit_off, linkedit_fs = struct.unpack_from("<QQQQ", data, off + 24)
        elif cmd == 0x1D:
            codesig_off, codesig_sz = struct.unpack_from("<II", data, off + 8)
        off += cmdsize
    assert off == 32 + sizeofcmds
    assert codesig_off is not None and codesig_sz is not None
    assert linkedit_off is not None and linkedit_fs is not None
    assert (codesig_off - linkedit_off) + codesig_sz == linkedit_fs
    assert codesig_off + codesig_sz == len(data)

    cs = data[codesig_off : codesig_off + codesig_sz]
    s_magic, _, count = struct.unpack_from(">III", cs, 0)
    assert s_magic == 0xFADE0CC0
    found = {}
    for i in range(count):
        btype, boff = struct.unpack_from(">II", cs, 12 + i * 8)
        bmagic, blen = struct.unpack_from(">II", cs, boff)
        found[btype] = (bmagic, cs[boff : boff + blen])

    cd_magic, cd_bytes = found[0]
    assert cd_magic == 0xFADE0C02
    hash_off, ident_off, n_special, n_code, code_limit = struct.unpack_from(">IIIII", cd_bytes, 16)
    assert code_limit == codesig_off
    assert n_special == 7
    ident = cd_bytes[ident_off:].split(b"\x00", 1)[0].decode()
    assert ident in ("ipabox-daemon", "com.apple.ipabox-daemon"), f"Unexpected ident: {ident}"

    for idx in range(n_code):
        start = idx * 16384
        end = min(start + 16384, code_limit)
        expected = hashlib.sha256(data[start:end]).digest()
        actual = cd_bytes[hash_off + idx * 32 : hash_off + (idx + 1) * 32]
        assert actual == expected, f"Code slot {idx} hash mismatch"

    xml_magic, xml_bytes = found[5]
    der_magic, der_bytes = found[7]
    assert xml_magic == 0xFADE7171 and der_magic == 0xFADE7172
    ents = plistlib.loads(xml_bytes[8:])
    for required in (
        "platform-application",
        "com.apple.private.security.no-sandbox",
        "com.apple.private.security.container-manager",
        "com.apple.private.MobileContainerManager.allowed",
        "com.apple.lsapplicationworkspace.rebuildappdatabases",
        "com.apple.private.coreservices.canmaplsdatabase",
        "com.apple.frontboard.launchapplications",
        "com.apple.springboard.launchapplications",
        "com.apple.backboardd.launchapplications",
        "com.apple.photos.bourgeoisie",
        "com.apple.private.assets.accessible-cache",
    ):
        assert ents.get(required) is True, f"Missing entitlement {required}"
    tcc_allow = ents.get("com.apple.private.tcc.allow")
    assert isinstance(tcc_allow, list) and "kTCCServicePhotos" in tcc_allow and "kTCCServicePhotosAdd" in tcc_allow
    assert codesign_macho.encode_der_entitlements(ents) == der_bytes

    llvm_nm = Path("/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm")
    if llvm_nm.is_file():
        res = subprocess.run([str(llvm_nm), "-u", str(daemon)], capture_output=True, text=True, check=True)
        undef = res.stdout.strip().splitlines()
        assert undef, "Expected dynamically linked iOS symbols"
        forbidden = [line for line in undef if "NSConcreteStackBlock" in line or "Block_copy" in line]
        assert not forbidden, f"Unexpected stack block runtime deps: {forbidden}"


def test_dylib_superblob_without_entitlements() -> None:
    sb = codesign_macho.build_superblob(b"\xaa" * 20480, "test-dylib", None, None, 16384, exec_seg_flags=0)
    smagic, slen, count = struct.unpack_from(">III", sb, 0)
    assert smagic == 0xFADE0CC0
    assert slen == len(sb)
    assert count == 3
    slots = {}
    for i in range(count):
        btype, boff = struct.unpack_from(">II", sb, 12 + i * 8)
        bmagic, blen = struct.unpack_from(">II", sb, boff)
        slots[btype] = (bmagic, sb[boff : boff + blen])
    assert set(slots.keys()) == {0x0, 0x2, 0x10000}
    cd_magic, cd = slots[0]
    assert cd_magic == 0xFADE0C02
    _, _, n_special, n_code, code_limit = struct.unpack_from(">IIIII", cd, 16)
    assert n_special == 2
    assert n_code == 2
    assert code_limit == 20480
    _, _, exec_flags = struct.unpack_from(">QQQ", cd, 64)
    assert exec_flags == 0


def test_custom_guest_optimizations_if_present() -> None:
    custom_dir = ROOT / "build" / "custom-daemons"
    reg_dylib = custom_dir / "ipa-register.dylib"
    flt_dylib = custom_dir / "ipabox-flutter.dylib"
    back_dylib = custom_dir / "ipabox-back.dylib"
    installd = custom_dir / "idroid-installd"
    board_bin = ROOT / "build" / "guest" / "IPABoard.app" / "ipa-board"
    if not (reg_dylib.is_file() and flt_dylib.is_file() and back_dylib.is_file() and installd.is_file() and board_bin.is_file()):
        print("skip custom guest optimization checks (not yet built)")
        return

    for dylib_path, expected_id in (
        (reg_dylib, "ipa-register"),
        (flt_dylib, "ipabox-flutter"),
        (back_dylib, "ipabox-back"),
    ):
        raw = dylib_path.read_bytes()
        magic, cputype, cpusubtype, filetype, ncmds, sizeofcmds, _, _ = struct.unpack_from("<8I", raw, 0)
        assert (magic, cputype, cpusubtype, filetype) == (0xFEEDFACF, 0x0100000C, 0x80000002, 6)
        off = 32
        codesig_off = codesig_sz = None
        for _ in range(ncmds):
            cmd, cmdsize = struct.unpack_from("<II", raw, off)
            if cmd == 0x1D:
                codesig_off, codesig_sz = struct.unpack_from("<II", raw, off + 8)
            off += cmdsize
        assert off == 32 + sizeofcmds
        assert codesig_off is not None and codesig_sz is not None
        assert codesig_off + codesig_sz == len(raw)
        cs = raw[codesig_off : codesig_off + codesig_sz]
        _, _, count = struct.unpack_from(">III", cs, 0)
        assert count == 3
        _, cd_off = struct.unpack_from(">II", cs, 12)
        _, cd_len = struct.unpack_from(">II", cs, cd_off)
        cd = cs[cd_off : cd_off + cd_len]
        hash_off, ident_off, n_special, n_code, code_limit = struct.unpack_from(">IIIII", cd, 16)
        assert n_special == 2 and code_limit == codesig_off
        ident = cd[ident_off:].split(b"\x00", 1)[0].decode()
        assert ident == expected_id
        for idx in range(n_code):
            chunk = raw[idx * 16384 : min((idx + 1) * 16384, code_limit)]
            assert cd[hash_off + idx * 32 : hash_off + (idx + 1) * 32] == hashlib.sha256(chunk).digest()

    inst_raw = installd.read_bytes()
    _, _, _, filetype, ncmds, _, _, _ = struct.unpack_from("<8I", inst_raw, 0)
    assert filetype == 2
    weak_libs = []
    off = 32
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", inst_raw, off)
        if cmd == 0x80000018:
            weak_libs.append(inst_raw[off + 24 : off + cmdsize].split(b"\x00", 1)[0].decode())
        off += cmdsize
    assert "/usr/libexec/ipa-register.dylib" in weak_libs
    ents = macho_edit.extract_xml_entitlements(inst_raw)
    assert ents.get("com.apple.private.coreservices.can-register-install-results") is True
    assert ents.get("com.apple.private.mobileinstall.allowedSPI") == [
        "CopyContainerizedAppInfoForLaunchServices"
    ]
    assert ents.get("com.apple.lsapplicationworkspace.rebuildappdatabases") is True

    board_raw = board_bin.read_bytes()
    b_magic, b_cpu, _, b_ft, _, _, _, _ = struct.unpack_from("<8I", board_raw, 0)
    assert (b_magic, b_cpu, b_ft) == (0xFEEDFACF, 0x0100000C, 2)
    b_ents = macho_edit.extract_xml_entitlements(board_raw)
    assert b_ents.get("com.apple.assertiond.system-shell") is True
    assert b_ents.get("com.apple.frontboard.launchapplications") is True


def main() -> int:
    test_der_matches_known_good_prefix()
    test_der_string_array_entitlement()
    test_der_matches_upstream_apk_if_present()
    test_dylib_superblob_without_entitlements()
    test_built_daemon_if_present()
    test_custom_guest_optimizations_if_present()
    print("OK: codesign_macho checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
