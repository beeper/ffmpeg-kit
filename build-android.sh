#!/bin/sh
set -e

# Must match ndkVersion in tools/android/build.gradle and the NDK of
# beeper/beeper's Android app, which packages the first libc++_shared.so it
# finds among its AARs.
NDK_VERSION=28.1.13356709

DETECTED_NDK_VERSION=$(sed -n 's/^Pkg\.Revision *= *//p' "${ANDROID_NDK_ROOT}/source.properties" 2>/dev/null || true)
if [ "${DETECTED_NDK_VERSION}" != "${NDK_VERSION}" ]; then
  echo "ANDROID_NDK_ROOT must point to NDK ${NDK_VERSION} (found: ${DETECTED_NDK_VERSION:-none})." >&2
  echo "Install it with: sdkmanager \"ndk;${NDK_VERSION}\"" >&2
  for arg in "$@"; do
    case "${arg}" in
    --release | --full-release) exit 1 ;;
    esac
  done
  echo "Continuing because this is not a release build." >&2
fi

./android.sh \
  --enable-android-media-codec \
  --enable-android-zlib \
  --enable-dav1d \
  --enable-lame \
  --enable-libtheora \
  --enable-libvpx \
  --enable-libwebp \
  --enable-openh264 \
  --enable-opus \
  "$@"
