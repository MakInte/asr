#!/usr/bin/env bash
# Fails if any native library in the APK is not 16 KB-page aligned (08 §1.1 rule 5).
# Usage: tools/check-16kb-alignment.sh path/to/app.apk
set -euo pipefail
apk="$1"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
bt="$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)"

# 1. Zip entries for .so files must be stored uncompressed at 16 KB boundaries.
"$bt/zipalign" -c -P 16 -v 4 "$apk" > /dev/null

# 2. Every LOAD segment of every .so must be aligned to at least 2**14.
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
unzip -q -o "$apk" 'lib/*' -d "$tmp" 2>/dev/null || { echo "No native libraries: OK"; exit 0; }
objdump="$(command -v llvm-objdump || ls "$sdk"/ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-objdump 2>/dev/null | tail -1 || true)"
[ -n "$objdump" ] || { echo "llvm-objdump not found" >&2; exit 2; }
bad=0
while IFS= read -r so; do
  # Lines look like: LOAD off 0x... vaddr 0x... paddr 0x... align 2**14
  if "$objdump" -p "$so" | awk '/LOAD/ { split($NF, a, "\\*\\*"); if (a[2] < 14) exit 1 }'; then :; else
    echo "NOT 16 KB aligned: ${so#$tmp/}"; bad=1
  fi
done < <(find "$tmp/lib" -name '*.so')
[ "$bad" = 0 ] && echo "All native libraries are 16 KB aligned"
exit "$bad"
