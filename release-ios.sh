#!/bin/bash
set -euo pipefail

# Sets the ffmpeg-kit version, commits it and creates the <version> tag
# that the ios release workflow publishes from.

usage() {
  echo "Usage: $0 <version>, e.g. $0 9.1.1" >&2
  exit 1
}

[ $# -eq 1 ] || usage
VERSION=$1
[[ ${VERSION} =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || usage
TAG="${VERSION}"
CONFIG_FILE=apple/src/FFmpegKitConfig.m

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

if [ "$(grep -c '^NSString\* const FFmpegKitVersion = @"[^"]*";$' "${CONFIG_FILE}")" -ne 1 ]; then
  echo "Expected exactly one FFmpegKitVersion line in ${CONFIG_FILE}." >&2
  exit 1
fi

# The ffmpeg-kit version is the first two parts, e.g. 9.1 for 9.1.1.
sed -i.bak "s/^\(NSString\* const FFmpegKitVersion = @\"\)[^\"]*/\1${VERSION%.*}/" "${CONFIG_FILE}"
rm "${CONFIG_FILE}.bak"
if [ -n "$(git status --porcelain)" ]; then
  git commit -q -m "iOS: publish as ${VERSION}" -- "${CONFIG_FILE}"
fi
git tag -a "${TAG}" -m "iOS ${VERSION}"

echo "Tagged ${TAG}. Publish it with:"
echo "  git push --atomic origin HEAD ${TAG}"
