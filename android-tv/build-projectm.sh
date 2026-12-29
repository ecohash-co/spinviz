#!/bin/bash
# Cross-compile vendored libprojectM (projectm-upstream/ submodule) for Android
# and drop the resulting .so files into projectm-renderer/src/main/jniLibs/{abi}/.
#
# Runs inside the existing sendspin-builder container (NDK 27.0.12077973,
# CMake 3.22.1, ninja already present). Creates the container on first run
# by reusing build.sh's setup path.
#
# Usage:
#   ./build-projectm.sh           # build both arm64-v8a and armeabi-v7a
#   ./build-projectm.sh arm64     # build arm64-v8a only
#   ./build-projectm.sh clean     # remove build dirs
#
# On success, jniLibs/{abi}/libprojectM-4.so and libprojectM-4-playlist.so
# are overwritten. The previous 4.1.0 binaries are preserved in a backup
# directory so regression diffs remain possible.

set -e

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
CONTAINER_NAME="sendspin-builder"
NDK_VERSION="27.0.12077973"
ANDROID_API=21

# Resolve paths inside the container (sendspin-builder mounts PROJECT_DIR at /project).
SRC_DIR_C="/project/projectm-upstream"
JNILIBS_C="/project/projectm-renderer/src/main/jniLibs"
BACKUP_DIR_C="/project/projectm-renderer/src/main/jniLibs.4.1.0-baseline"

ABIS=("arm64-v8a" "armeabi-v7a")
case "${1:-}" in
    arm64)   ABIS=("arm64-v8a") ;;
    armv7)   ABIS=("armeabi-v7a") ;;
    clean)
        docker exec "$CONTAINER_NAME" bash -c "rm -rf ${SRC_DIR_C}/build-android-*"
        echo "Removed build dirs."
        exit 0
        ;;
    "") ;;
    *)
        echo "Usage: $0 [arm64|armv7|clean]"
        exit 1
        ;;
esac

# Ensure the builder container exists; fall through to build.sh's setup block
# by invoking build.sh shell-less (it creates the container and installs NDK).
if ! docker ps --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$"; then
    if docker ps -a --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$"; then
        docker start "$CONTAINER_NAME" >/dev/null
        sleep 2
    else
        echo "Builder container does not exist. Run ./build.sh once first to create it."
        exit 1
    fi
fi

# Snapshot the 4.1.0 baseline once — lets us diff newly-dead vs newly-live
# presets after the swap. Idempotent: only copies if target missing.
docker exec "$CONTAINER_NAME" bash -c "
    if [ ! -d ${BACKUP_DIR_C} ]; then
        cp -r ${JNILIBS_C} ${BACKUP_DIR_C}
        echo 'Snapshotted 4.1.0 baseline → jniLibs.4.1.0-baseline/'
    fi
"

for ABI in "${ABIS[@]}"; do
    echo ""
    echo "=== Building libprojectM for ${ABI} ==="
    BUILD_DIR_C="${SRC_DIR_C}/build-android-${ABI}"

    docker exec "$CONTAINER_NAME" bash -c "
        set -e
        export ANDROID_NDK_ROOT=/opt/android-sdk/ndk/${NDK_VERSION}
        export PATH=/opt/android-sdk/cmake/3.22.1/bin:\$PATH

        mkdir -p ${BUILD_DIR_C}
        cd ${BUILD_DIR_C}

        cmake ${SRC_DIR_C} \
            -G Ninja \
            -DCMAKE_TOOLCHAIN_FILE=\${ANDROID_NDK_ROOT}/build/cmake/android.toolchain.cmake \
            -DANDROID_ABI=${ABI} \
            -DANDROID_PLATFORM=android-${ANDROID_API} \
            -DANDROID_STL=c++_shared \
            -DCMAKE_BUILD_TYPE=Release \
            -DBUILD_SHARED_LIBS=ON \
            -DENABLE_PLAYLIST=ON \
            -DENABLE_SYSTEM_PROJECTM_EVAL=OFF \
            -DENABLE_SYSTEM_GLM=OFF \
            -DENABLE_SDL_UI=OFF \
            -DBUILD_TESTING=OFF \
            -DENABLE_VERBOSE_LOGGING=ON \
            -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
            -DCMAKE_SHARED_LINKER_FLAGS='-Wl,-z,max-page-size=16384'

        ninja -j\$(nproc) projectM projectM_playlist
    "

    # Copy stripped shared libs into jniLibs, following any versioned soname
    # symlinks so we end up with the bare libprojectM-4.so Android expects.
    docker exec "$CONTAINER_NAME" bash -c "
        set -e
        mkdir -p ${JNILIBS_C}/${ABI}
        for name in libprojectM-4 libprojectM-4-playlist; do
            # CMake may emit libfoo.so + libfoo.so.SOVERSION + libfoo.so.VERSION.
            # Find the actual file (not symlink) and copy as the bare name.
            src=\$(find ${BUILD_DIR_C} -maxdepth 4 -name \"\${name}.so\" -type f 2>/dev/null | head -1)
            if [ -z \"\$src\" ]; then
                # Fall back: versioned file (Android packaging won't pick it up,
                # but we can still rename).
                src=\$(find ${BUILD_DIR_C} -maxdepth 4 -name \"\${name}.so.*\" -type f 2>/dev/null | head -1)
            fi
            if [ -z \"\$src\" ]; then
                echo \"ERROR: could not find built \${name}.so under ${BUILD_DIR_C}\"
                exit 1
            fi
            cp \"\$src\" ${JNILIBS_C}/${ABI}/\${name}.so
            # Strip DWARF debug info — it balloons the .so ~12× with no
            # runtime benefit. Dynamic symbol table (what the JNI linker
            # needs) is preserved by --strip-all.
            /opt/android-sdk/ndk/${NDK_VERSION}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip \
                --strip-all ${JNILIBS_C}/${ABI}/\${name}.so
            echo \"  ${ABI}/\${name}.so ← \$(basename \$src) (\$(stat -c%s ${JNILIBS_C}/${ABI}/\${name}.so) bytes after strip)\"
        done
    "
done

echo ""
echo "=== Sync headers from submodule → cpp/include/projectM-4/ ==="
# The JNI bridge compiles against a vendored copy of the projectM-4 headers.
# Keep it in lock-step with the submodule (static headers) + whatever the
# latest build produced (generated headers: *_export.h, version.h). We use
# the arm64-v8a build dir as the source of truth for generated headers —
# contents are identical between ABIs.
INC_DST_C="/project/projectm-renderer/src/main/cpp/include/projectM-4"
GEN_SRC_CORE_C="/project/projectm-upstream/build-android-arm64-v8a/src/api/include/projectM-4"
GEN_SRC_PL_C="/project/projectm-upstream/build-android-arm64-v8a/src/playlist/include/projectM-4"
STATIC_SRC_C="/project/projectm-upstream/src/api/include/projectM-4"
docker exec "$CONTAINER_NAME" bash -c "
    set -e
    mkdir -p ${INC_DST_C}
    cp ${STATIC_SRC_C}/*.h ${INC_DST_C}/
    cp ${GEN_SRC_CORE_C}/*.h ${INC_DST_C}/
    cp ${GEN_SRC_PL_C}/*.h ${INC_DST_C}/
    echo '  headers synced: '\$(ls ${INC_DST_C}/*.h | wc -l)' files'
"

# 16KB page-size compliance (Play Console requirement): every LOAD segment
# must be aligned to 0x4000. ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES only aligns
# 64-bit ABIs, so the explicit -Wl,-z,max-page-size=16384 linker flag above
# covers armeabi-v7a too — the companion app's uploads were rejected while any
# unaligned ABI was present, and the Sony BRAVIA targets are armv7-only.
echo ""
echo "=== Verify 16KB page alignment (all ABIs) ==="
docker exec "$CONTAINER_NAME" bash -c "
    export PATH=/opt/android-sdk/ndk/${NDK_VERSION}/toolchains/llvm/prebuilt/linux-x86_64/bin:\$PATH
    fail=0
    for abi in ${ABIS[*]}; do
        for name in libprojectM-4 libprojectM-4-playlist; do
            sopath=${JNILIBS_C}/\$abi/\$name.so
            [ -f \"\$sopath\" ] || continue
            aligns=\$(llvm-readelf -l \"\$sopath\" | awk '/LOAD/{print \$NF}' | sort -u)
            echo \"  \$abi/\$name.so LOAD align: \$aligns\"
            if echo \"\$aligns\" | grep -qv 0x4000; then
                echo \"  ERROR: not 16KB-aligned — Play Console will reject this build\"
                fail=1
            fi
        done
    done
    exit \$fail
"

echo ""
echo "=== Verify exports ==="
docker exec "$CONTAINER_NAME" bash -c "
    export PATH=/opt/android-sdk/ndk/${NDK_VERSION}/toolchains/llvm/prebuilt/linux-x86_64/bin:\$PATH
    for abi in ${ABIS[*]}; do
        for name in libprojectM-4 libprojectM-4-playlist; do
            sopath=${JNILIBS_C}/\$abi/\$name.so
            [ -f \"\$sopath\" ] || continue
            echo \"--- \$abi/\$name.so ---\"
            llvm-readelf --dyn-symbols \"\$sopath\" 2>/dev/null | grep -E 'projectm_set_log_callback|projectm_set_log_level|projectm_get_version_string' || echo '  (symbols not found)'
        done
    done
"

echo ""
echo "Done. Rebuild the APK with ./build.sh for the new binary to ship."
