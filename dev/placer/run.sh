#!/bin/bash
# Runs a dev/placer script inside the pinned build image, with this checkout at /work/gluten.
# usage: dev/placer/run.sh <cache dir> <script> [args...]
#   <cache dir> holds ccache/, m2/, vcpkg/ (binary packages) and out/ across builds.
#   env passed through: VERSION, NUM_THREADS, CELEBORN_VERSION, CCACHE_MAXSIZE
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
CACHE=$(mkdir -p "$1" && cd "$1" && pwd)
SCRIPT=$2
shift 2
# shellcheck source=build-image.env
source "$REPO/dev/placer/build-image.env"
mkdir -p "$CACHE/ccache" "$CACHE/m2" "$CACHE/out" "$CACHE/vcpkg"
GLUTEN_COMMIT=$(git -C "$REPO" rev-parse HEAD)
[ -z "$(git -C "$REPO" status --porcelain --untracked-files=no)" ] || { echo "uncommitted changes in $REPO" >&2; exit 1; }
set +e
docker run --rm \
  -e GLUTEN_COMMIT="$GLUTEN_COMMIT" \
  -e VERSION="${VERSION:?set VERSION, e.g. 1.8.0-placer.1}" \
  -e NUM_THREADS="${NUM_THREADS:-$(nproc)}" \
  -e CELEBORN_VERSION="${CELEBORN_VERSION:-}" \
  -e CCACHE_MAXSIZE="${CCACHE_MAXSIZE:-80G}" \
  -e VCPKG_BINARY_SOURCES="clear;files,/var/cache/vcpkg,read;files,/vcpkg-archives,readwrite" \
  -e VELOX_REV="$VELOX_REV" -e BUILD_IMAGE="$BUILD_IMAGE" \
  -v "$REPO:/work/gluten" -v "$CACHE/ccache:/ccache" -v "$CACHE/m2:/root/.m2" -v "$CACHE/out:/out" -v "$CACHE/vcpkg:/vcpkg-archives" \
  "$BUILD_IMAGE" bash "/work/gluten/dev/placer/$SCRIPT" "$@"
rc=$?
# The image runs as root; hand the tree and caches back to the calling user.
docker run --rm -v "$REPO:/r" -v "$CACHE:/c" "$BUILD_IMAGE" chown -R "$(id -u):$(id -g)" /r /c
exit $rc
