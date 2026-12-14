#!/bin/bash
# Packages what an out-of-tree library needs to compile and link against this build's libvelox.so:
# the headers on Gluten's include path, the release .so files, the static libraries whose symbols
# libvelox.so hides, and gluten-flags.cmake with the exact compiler and options. Files keep their
# absolute paths, so the flags work unchanged in an image built FROM the same BUILD_IMAGE.
# Runs inside BUILD_IMAGE through run.sh, after build-release.sh.
# env: VERSION
set -euo pipefail
source /opt/rh/gcc-toolset-13/enable
cd /work/gluten
OUT=/out/$VERSION
SDK=$OUT/sdk
META=$SDK/opt/gluten-sdk
rm -rf "$SDK" && mkdir -p "$META"

bash dev/placer/gen-build-flags.sh cpp/build velox SubstraitToVeloxPlan.cc "$META/gluten-flags.cmake"

dirs=$(sed -n 's/^set(GLUTEN_COMPILE_OPTIONS "\(.*\)")$/\1/p' "$META/gluten-flags.cmake" | tr ';' '\n' |
  sed -n -e 's/^-I//p' -e 's/^SHELL:-isystem //p' | sort -u)
VCPKG_INCLUDE=$(echo "$dirs" | grep -m1 '/vcpkg_installed/[^/]*/include$')
VCPKG_LIB=$(dirname "$VCPKG_INCLUDE")/lib

cd /
for d in $dirs; do
  [ -d "$d" ] || { echo "skip missing include dir $d"; continue; }
  d=$(realpath "$d")
  # vcpkg and system include dirs hold only headers, some without an extension: copy them whole.
  # Source trees (Velox, Gluten) get their headers only.
  if [[ "$d" == */vcpkg_installed/* || "$d" != /work/gluten/* ]]; then
    cp -a --parents "${d#/}" "$SDK/"
  else
    find "${d#/}" -type f \( -name '*.h' -o -name '*.hpp' -o -name '*.hh' -o -name '*.hxx' -o -name '*.tcc' \
      -o -name '*.inc' -o -name '*.ipp' -o -name '*.def' \) -print0 | xargs -0 -r cp --parents -t "$SDK/"
  fi
done

STATIC_LIBS=""
for l in folly fmt glog gflags double-conversion; do
  f=$VCPKG_LIB/lib$l.a
  [ -f "$f" ] || { echo "missing $f" >&2; exit 1; }
  cp --parents "${f#/}" "$SDK/"
  STATIC_LIBS="$STATIC_LIBS${STATIC_LIBS:+;}$f"
done
cp -a --parents work/gluten/cpp/build/releases "$SDK/"

{
  echo "set(GLUTEN_LIB_DIR \"/work/gluten/cpp/build/releases\")"
  echo "set(GLUTEN_STATIC_DEPS \"$STATIC_LIBS\")"
} >> "$META/gluten-flags.cmake"
cp "$OUT"/*.jar "$OUT/build-info.txt" "$OUT/SHA256SUMS" "$META/"
du -sh "$SDK"
