#!/bin/bash
# Release build: Velox + Gluten native libraries, the Spark 4.1 bundle jar and, optionally, the
# Celeborn add-on jar. Runs inside BUILD_IMAGE through run.sh.
# env: VERSION, VELOX_REV, GLUTEN_COMMIT, BUILD_IMAGE, NUM_THREADS, CELEBORN_VERSION (optional),
#      CCACHE_MAXSIZE (default 80G)
set -euo pipefail
export NUM_THREADS
export CCACHE_DIR=/ccache
export CCACHE_MAXSIZE=${CCACHE_MAXSIZE:-80G}
git config --global --add safe.directory "*"
source /opt/rh/gcc-toolset-13/enable
cd /work/gluten
OUT=/out/$VERSION
rm -rf "$OUT" && mkdir -p "$OUT"
MVN_PROFILES="-Pjava-17 -Pscala-2.13 -Pbackends-velox -Pspark-4.1 -Piceberg"

stamp() { echo "=== $(date -u +%FT%TZ) $*"; }

stamp "get-velox"
(cd ep/build-velox/src && ./get-velox.sh)
ACTUAL_VELOX=$(git -C ep/build-velox/build/velox_ep rev-parse HEAD)
[ "$ACTUAL_VELOX" = "$VELOX_REV" ] || { echo "velox is $ACTUAL_VELOX, expected $VELOX_REV" >&2; exit 2; }

stamp "native build"
# Same flags as dev/release/build-release.sh.
./dev/builddeps-veloxbe.sh --enable_vcpkg=ON --build_arrow=OFF --build_tests=OFF --build_benchmarks=OFF \
  --build_examples=OFF --enable_s3=ON --enable_gcs=ON --enable_hdfs=ON --enable_abfs=ON
ccache -s || true

stamp "java 17"
yum install -y -q java-17-openjdk-devel
JAVAC=$(rpm -ql java-17-openjdk-devel | grep -m1 '/bin/javac$')
export JAVA_HOME=$(dirname "$(dirname "$(readlink -f "$JAVAC")")")
export PATH=$JAVA_HOME/bin:$PATH
java -version

stamp "bundle"
./build/mvn -B -ntp clean install $MVN_PROFILES -DskipTests -Dmaven.source.skip
cp package/target/gluten-velox-bundle-spark4.1_2.13-linux_amd64-*.jar \
  "$OUT/gluten-velox-bundle-spark4.1_2.13-linux_amd64-$VERSION.jar"

if [ -n "${CELEBORN_VERSION:-}" ]; then
  stamp "celeborn add-on ($CELEBORN_VERSION)"
  # The bundle has no Celeborn integration; libvelox.so already exports the JNI side, so only the
  # JVM classes are built. spark-4.1 doesn't set spark.major.version, which would pick the Spark 3 client.
  ./build/mvn -B -ntp -q $MVN_PROFILES -Pceleborn -Dspark.major.version=4 -Dceleborn.version="$CELEBORN_VERSION" \
    -DskipTests -Dmaven.source.skip -pl backends-velox -am package
  STAGE=$(mktemp -d)
  cp -r gluten-celeborn/target/classes/. "$STAGE/"
  VC=backends-velox/target/scala-2.13/classes
  (cd $VC && find org/apache/gluten/vectorized -name 'CelebornPartitionWriterJniWrapper*.class'
    find org/apache/spark/shuffle -maxdepth 1 -name '*Celeborn*.class') | while read -r f; do
    mkdir -p "$STAGE/$(dirname "$f")" && cp "$VC/$f" "$STAGE/$f"
  done
  mkdir -p "$STAGE/META-INF/services"
  cp backends-velox/src-celeborn/main/resources/META-INF/services/* "$STAGE/META-INF/services/"
  (cd "$STAGE" && jar cf "$OUT/gluten-celeborn-velox-spark4.1_2.13-$VERSION.jar" .)
fi

stamp "metadata"
cat > "$OUT/build-info.txt" <<EOF
version=$VERSION
gluten_commit=$GLUTEN_COMMIT
velox_rev=$VELOX_REV
build_image=$BUILD_IMAGE
celeborn_version=${CELEBORN_VERSION:-}
maven_profiles=$MVN_PROFILES
built_at=$(date -u +%FT%TZ)
EOF
(cd "$OUT" && sha256sum ./*.jar > SHA256SUMS && cat SHA256SUMS)
stamp "done"
