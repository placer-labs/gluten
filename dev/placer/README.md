# Placer release builds

Release branch: `placer/v1.8.0`. It contains upstream `v1.8.0` plus our patches, which are also open as upstream PRs:
- `ShufflePartitionIdPassThrough` (`repartitionById`) native shuffle;
- the `ExtensionSingleRel` handler registry.

Releases are tagged `v1.8.0-placer.N`, and each release produces:

| Artifact | Contents |
|---|---|
| `gluten-velox-bundle-spark4.1_2.13-linux_amd64-<version>.jar` | The Spark 4.1 / Scala 2.13 bundle, with profiles `java-17 scala-2.13 backends-velox spark-4.1 iceberg`. |
| `gluten-celeborn-velox-spark4.1_2.13-<version>.jar` | Optional. The Celeborn shuffle classes, built against `CELEBORN_VERSION`. |
| Image `gluten-native-sdk:<version>` | `BUILD_IMAGE` plus everything an out-of-tree native library needs to build against this `libvelox.so`. See below. |

## Branch layout

`placer/v<upstream version>` is an upstream release tag plus a patch stack, in this order:

1. Code changes (`[VL]`, `[CORE]`, ...), each one a commit that can go upstream as a PR. Each has
   its own branch, and a change that builds on another is based on that branch.
2. `[PLACER]` commits on top: release tooling and CI only.

When a code change is added or amended, rebase the `[PLACER]` commits onto the new top of the
stack and force-push the branch (`--force-with-lease`). Tags stay on the commits they were
released from, so every release remains reproducible from its tag.

## Release in CI

Push a `v<gluten version>-placer.<n>` tag on the release branch. `.github/workflows/placer_release.yml` then:
1. builds the release with the scripts below, on a GitHub-hosted runner. vcpkg's binary packages and ccache are kept in the Actions cache; a cold build takes about 3.5 hours, and the vcpkg packages are half of it;
2. pushes the SDK image to `ghcr.io/<owner>/gluten-native-sdk:<version>`;
3. creates a GitHub Release on the tag with the jars, `SHA256SUMS` and `build-info.txt`.

A push to a `placer/v*` branch runs the same build without publishing. Actions caches are scoped to the ref that saved them, and a tag run can only restore its own and the default branch's, so the current release branch has to be the fork's default branch for releases to reuse the caches.

It uses only the workflow's `GITHUB_TOKEN`; the fork never pushes to an outside registry. The GHCR package has to be made public once, after its first push.

The tag also matches upstream's `build_release.yml` (`v*`), which builds bundles for every Spark version and keeps them only as workflow artifacts. Disable that workflow in the fork's Actions settings rather than editing it, so the release branch keeps rebasing cleanly.

## Inputs

`build-image.env` pins the inputs, and the build fails if they don't match:
- `BUILD_IMAGE`: the build image, pinned by digest;
- `VELOX_REV`: the Velox commit that `get-velox.sh` must resolve to.

## Build

Requirements: Docker, and an x86-64 machine with AVX2.

```bash
export VERSION=1.8.0-placer.N NUM_THREADS=60 CELEBORN_VERSION=0.7.0   # CELEBORN_VERSION is optional
dev/placer/run.sh <cache dir> build-release.sh
dev/placer/run.sh <cache dir> package-sdk.sh
dev/placer/build-sdk-image.sh <cache dir>
```

1. **`run.sh`:**
   - runs a script from this folder inside `BUILD_IMAGE`, with this checkout at `/work/gluten`;
   - `<cache dir>/{ccache,m2,out}` are mounted as `/ccache`, `/root/.m2` and `/out`;
   - refuses to run with uncommitted changes, and records `HEAD` as the build's commit.
2. **Outputs:** go to `<cache dir>/out/$VERSION/`: the jars, `SHA256SUMS`, `build-info.txt`, and the SDK tree.
3. **Celeborn:** the add-on only compiles against the Celeborn client API and doesn't bundle the client; at runtime it uses whichever client is in `$SPARK_HOME/jars`. So build against the stock release from Maven Central that the runtime client is based on, even if the runtime client is a patched build of it. A version that isn't on Maven Central must be installed in `<cache dir>/m2` first, with `mvn install:install-file`.
4. **Checkout:** use a real clone; a `git worktree` won't work. Inside the container, the worktree's `.git` file points outside the mount.

## SDK image layout

- **Headers:** every directory on Gluten's include path, at its original absolute path: Velox and Gluten headers, generated protobuf headers, vcpkg includes, and the JDK.
- **`/work/gluten/cpp/build/releases/`:** `libvelox.so`, `libgluten.so` and the bundled shared libraries.
- **The static vcpkg libraries `libvelox.so` hides symbols from:** `folly`, `fmt`, `glog`, `gflags`, `double-conversion`.
- **`/opt/gluten-sdk/gluten-flags.cmake`:** defines
  - `GLUTEN_CXX_COMPILER`;
  - `GLUTEN_COMPILE_OPTIONS`, taken from the compile command Gluten's build used for `SubstraitToVeloxPlan.cc`;
  - `GLUTEN_LIB_DIR`;
  - `GLUTEN_STATIC_DEPS`.
- **`/opt/gluten-sdk/`** also holds the release jars, `build-info.txt` and `SHA256SUMS`.

A consumer includes `gluten-flags.cmake` before `project()`. It compiles with `GLUTEN_COMPILE_OPTIONS` and links against the `.so` files in `GLUTEN_LIB_DIR` plus `GLUTEN_STATIC_DEPS`.
