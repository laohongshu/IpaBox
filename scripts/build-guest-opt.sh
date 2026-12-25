#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds ipa-register.dylib, ipabox-flutter.dylib, and patches/re-signs idroid-installd
# from the upstream iDroid APK into build/custom-daemons/.
set -euo pipefail
cd "$(dirname "$0")/.."

OUT="build/custom-daemons"
TMP="build/guest-opt-tmp"
mkdir -p "$OUT" "$TMP"
trap 'rm -rf "$TMP"' EXIT

UPSTREAM_APK="${UPSTREAM_APK:-}"
if [[ -z "$UPSTREAM_APK" ]]; then
  UPSTREAM_APK=$(python3 - <<'PY'
import re
from pathlib import Path
text = Path("app/build.gradle.kts").read_text(encoding="utf-8")
m = re.search(r'file\("(build/upstream/[^"]+\.apk)"\)', text)
if not m:
    raise SystemExit("Could not detect default upstream APK from app/build.gradle.kts")
print(m.group(1))
PY
)
fi

if [[ ! -f "$UPSTREAM_APK" ]]; then
  echo "Missing upstream APK: $UPSTREAM_APK (set UPSTREAM_APK=...)" >&2
  exit 1
fi

build_dylib() {
  local src="$1"
  local install_name="$2"
  local ident="$3"
  local dst="$4"

  if [[ "$(uname -s)" == "Darwin" ]] && command -v xcrun >/dev/null 2>&1; then
    xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=17.0 -std=c99 -O2 -Wall -Wextra \
      -fno-stack-protector -dynamiclib -install_name "$install_name" "$src" -o "$dst"
    codesign -f -s - -i "$ident" "$dst"
  else
    local ndk_dir="${ANDROID_NDK:-/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29}"
    local bin="$ndk_dir/toolchains/llvm/prebuilt/linux-x86_64/bin"
    local clang="$bin/clang"
    local ld64="$bin/ld64.lld"
    if [[ ! -x "$clang" || ! -x "$ld64" ]]; then
      echo "Missing NDK clang/ld64.lld under $bin (set ANDROID_NDK)" >&2
      exit 1
    fi
    local obj="$TMP/${ident}.o"
    "$clang" -target arm64-apple-ios17.0 -std=c99 -ffreestanding -O2 -Wall -Wextra \
      -fno-stack-protector -c "$src" -o "$obj"
    "$ld64" -dylib -arch arm64 -platform_version ios 17.0.0 27.2.0 \
      -fixup_chains -adhoc_codesign -install_name "$install_name" \
      -o "$dst" "$obj" guest/ipabox-daemon/stubs/libSystem.B.tbd
    python3 scripts/macho-edit.py arm64e "$dst"
    python3 scripts/codesign-macho.py "$dst" --none "$ident"
  fi
  chmod 755 "$dst"
}

build_dylib \
  "guest/ipa-register/ipa-register.c" \
  "/usr/libexec/ipa-register.dylib" \
  "ipa-register" \
  "$TMP/ipa-register.dylib"

build_dylib \
  "guest/ipabox-flutter/ipabox-flutter.c" \
  "/usr/libexec/ipabox-flutter.dylib" \
  "ipabox-flutter" \
  "$TMP/ipabox-flutter.dylib"

build_dylib_blocks() {
  local src="$1"
  local install_name="$2"
  local ident="$3"
  local dst="$4"

  if [[ "$(uname -s)" == "Darwin" ]] && command -v xcrun >/dev/null 2>&1; then
    xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=17.0 -std=c99 -O2 -Wall -Wextra \
      -fblocks -fno-stack-protector -dynamiclib -install_name "$install_name" "$src" -o "$dst"
    codesign -f -s - -i "$ident" "$dst"
  else
    local ndk_dir="${ANDROID_NDK:-/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29}"
    local bin="$ndk_dir/toolchains/llvm/prebuilt/linux-x86_64/bin"
    local clang="$bin/clang"
    local ld64="$bin/ld64.lld"
    local obj="$TMP/${ident}.o"
    "$clang" -target arm64-apple-ios17.0 -std=c99 -ffreestanding -O2 -Wall -Wextra \
      -fblocks -fno-stack-protector -c "$src" -o "$obj"
    "$ld64" -dylib -arch arm64 -platform_version ios 17.0.0 27.2.0 \
      -fixup_chains -adhoc_codesign -install_name "$install_name" \
      -o "$dst" "$obj" guest/ipabox-daemon/stubs/libSystem.B.tbd
    python3 scripts/macho-edit.py arm64e "$dst"
    python3 scripts/codesign-macho.py "$dst" --none "$ident"
  fi
  chmod 755 "$dst"
}

build_dylib_blocks \
  "guest/ipabox-back/ipabox-back.c" \
  "/usr/libexec/ipabox-back.dylib" \
  "ipabox-back" \
  "$TMP/ipabox-back.dylib"

BOARD_OUT="build/guest/IPABoard.app"
mkdir -p "$BOARD_OUT"
if [[ "$(uname -s)" == "Darwin" ]] && command -v xcrun >/dev/null 2>&1; then
  xcrun -sdk iphoneos clang -arch arm64 -miphoneos-version-min=17.0 -std=c99 -O2 -Wall \
    -fblocks -fno-stack-protector guest/ipa-board/ipa-board.c -o "$TMP/ipa-board"
  codesign -f -s - -i com.apple.springboard --entitlements guest/ipa-board/entitlements.plist "$TMP/ipa-board"
else
  NDK_DIR="${ANDROID_NDK:-/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29}"
  BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
  "$BIN/clang" -target arm64-apple-ios17.0 -std=c99 -ffreestanding -O2 -Wall \
    -fblocks -fno-stack-protector -c guest/ipa-board/ipa-board.c -o "$TMP/ipa-board.o"
  "$BIN/ld64.lld" -arch arm64 -platform_version ios 17.0.0 27.2.0 \
    -execute -fixup_chains -adhoc_codesign -o "$TMP/ipa-board" \
    "$TMP/ipa-board.o" guest/ipabox-daemon/stubs/libSystem.B.tbd
  python3 scripts/codesign-macho.py "$TMP/ipa-board" guest/ipa-board/entitlements.plist com.apple.springboard
fi
chmod 755 "$TMP/ipa-board"
cp -f guest/ipa-board/Info.plist "$BOARD_OUT/Info.plist"
mv -f "$TMP/ipa-board" "$BOARD_OUT/ipa-board"

python3 - "$UPSTREAM_APK" "$TMP/idroid-installd" <<'PY'
import sys, zipfile
from pathlib import Path
with zipfile.ZipFile(sys.argv[1], "r") as z:
    for entry in ("assets/daemons/idroid-installd", "assets/installer/idroid-installd"):
        if entry in z.namelist():
            Path(sys.argv[2]).write_bytes(z.read(entry))
            print(f"Extracted {entry} from {sys.argv[1]}")
            break
    else:
        raise SystemExit("No idroid-installd found in upstream APK")
PY

python3 scripts/macho-edit.py merge-entitlements \
  "$TMP/idroid-installd" \
  "guest/ipa-register/extra-entitlements.plist" \
  "$TMP/installd-entitlements.plist"

python3 scripts/macho-edit.py weak "$TMP/idroid-installd" "/usr/libexec/ipa-register.dylib"
python3 scripts/codesign-macho.py "$TMP/idroid-installd" "$TMP/installd-entitlements.plist" "idroid-installd"
chmod 755 "$TMP/idroid-installd"

mv -f "$TMP/ipa-register.dylib" "$OUT/ipa-register.dylib"
mv -f "$TMP/ipabox-flutter.dylib" "$OUT/ipabox-flutter.dylib"
mv -f "$TMP/ipabox-back.dylib" "$OUT/ipabox-back.dylib"
mv -f "$TMP/idroid-installd" "$OUT/idroid-installd"

ls -lh "$OUT/idroid-installd" "$OUT/ipa-register.dylib" "$OUT/ipabox-flutter.dylib" "$OUT/ipabox-back.dylib" "$BOARD_OUT/ipa-board"
