#!/bin/bash
# Builds the SDK image from <cache dir>/out/$VERSION after build-release.sh and package-sdk.sh.
# usage: VERSION=1.8.0-placer.1 dev/placer/build-sdk-image.sh <cache dir> [image name]
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
CTX=$1/out/${VERSION:?}
IMAGE=${2:-gluten-native-sdk}:$VERSION
source "$REPO/dev/placer/build-image.env"
GLUTEN_COMMIT=$(sed -n 's/^gluten_commit=//p' "$CTX/build-info.txt")
docker build -f "$REPO/dev/placer/Dockerfile.sdk" -t "$IMAGE" \
  --build-arg BUILD_IMAGE="$BUILD_IMAGE" --build-arg VERSION="$VERSION" \
  --build-arg GLUTEN_COMMIT="$GLUTEN_COMMIT" --build-arg VELOX_REV="$VELOX_REV" "$CTX"
docker image inspect "$IMAGE" --format '{{.Id}} {{.Size}}'
