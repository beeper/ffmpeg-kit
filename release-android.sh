#!/bin/bash
set -euo pipefail

# Sets the publication version, commits it and creates the android-<version>
# tag that the android release workflow publishes from.

usage() {
  echo "Usage: $0 <version>, e.g. $0 8.1-2" >&2
  exit 1
}

[ $# -eq 1 ] || usage
VERSION=$1
[[ ${VERSION} =~ ^[0-9]+(\.[0-9]+)*-[0-9]+$ ]] || usage
TAG="android-${VERSION}"
# android.sh replaces the library's build.gradle with this one before building.
GRADLE_FILE=tools/android/build.gradle
LIB_GRADLE_FILE=android/ffmpeg-kit-android-lib/build.gradle

cd "$(dirname "$0")"

if [ -n "$(git status --porcelain)" ]; then
  echo "The working tree has uncommitted changes." >&2
  exit 1
fi
if ! git symbolic-ref -q HEAD > /dev/null; then
  echo "HEAD is detached; check out the branch to release from." >&2
  exit 1
fi
if git rev-parse -q --verify "refs/tags/${TAG}" > /dev/null; then
  echo "Tag ${TAG} already exists." >&2
  exit 1
fi

KIT_VERSION=$(sed -n 's/^ *versionName "\(.*\)"$/\1/p' "${GRADLE_FILE}")
NATIVE_KIT_VERSION=$(sed -n 's/^#define FFMPEG_KIT_VERSION "\(.*\)"$/\1/p' android/ffmpeg-kit-android-lib/src/main/cpp/ffmpegkit.h)
if [ "${VERSION%-*}" != "${KIT_VERSION}" ] || [ "${KIT_VERSION}" != "${NATIVE_KIT_VERSION}" ]; then
  echo "${VERSION} doesn't match the ffmpeg-kit version (versionName \"${KIT_VERSION}\", FFMPEG_KIT_VERSION \"${NATIVE_KIT_VERSION}\")." >&2
  exit 1
fi

CURRENT=$(sed -n 's/^ *version = "\(.*\)"$/\1/p' "${GRADLE_FILE}")
if [ "$(printf '%s\n' "${CURRENT}" | wc -l)" -ne 1 ] || [ -z "${CURRENT}" ]; then
  echo "Expected exactly one version line in ${GRADLE_FILE}." >&2
  exit 1
fi

for file in "${GRADLE_FILE}" "${LIB_GRADLE_FILE}"; do
  sed -i.bak "s/^\( *version = \)\"[^\"]*\"$/\1\"${VERSION}\"/" "${file}"
  rm "${file}.bak"
done
if [ -n "$(git status --porcelain)" ]; then
  git commit -q -m "Android: publish as ${VERSION}" -- "${GRADLE_FILE}" "${LIB_GRADLE_FILE}"
fi
git tag -a "${TAG}" -m "Android ${VERSION}"

echo "Tagged ${TAG}. Publish it with:"
echo "  git push --atomic origin HEAD ${TAG}"
