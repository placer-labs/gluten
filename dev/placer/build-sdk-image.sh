#!/bin/bash
# Builds the SDK image from <cache dir>/out/$VERSION after build-release.sh and package-sdk.sh.
# usage: VERSION=1.8.0-placer.1 dev/placer/build-sdk-image.sh <cache dir> [image name]
#   IMAGE_SOURCE: optional repo URL for the org.opencontainers.image.source label (the base
#   image's label points at apache/gluten; registries use it to link the package to a repo).
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
CTX=$1/out/${VERSION:?}
IMAGE=${2:-gluten-native-sdk}:$VERSION
source "$REPO/dev/placer/build-image.env"
GLUTEN_COMMIT=$(sed -n 's/^gluten_commit=//p' "$CTX/build-info.txt")
LABELS=()
[ -n "${IMAGE_SOURCE:-}" ] && LABELS=(--label "org.opencontainers.image.source=$IMAGE_SOURCE")
docker build -f "$REPO/dev/placer/Dockerfile.sdk" -t "$IMAGE" "${LABELS[@]}" \
  --build-arg BUILD_IMAGE="$BUILD_IMAGE" --build-arg VERSION="$VERSION" \
  --build-arg GLUTEN_COMMIT="$GLUTEN_COMMIT" --build-arg VELOX_REV="$VELOX_REV" "$CTX"
docker image inspect "$IMAGE" --format '{{.Id}} {{.Size}}'
