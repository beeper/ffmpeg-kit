#!/bin/bash
set -euo pipefail

source scripts/source.sh
version=$(sed -n 's/^ *version = "\(.*\)"$/\1/p' tools/android/build.gradle)
latest=$(get_library_source ffmpeg 2)
current=$(git show HEAD^1:scripts/source.sh | sed -n '/^  ffmpeg)$/,/;;/s/^ *SOURCE_ID="\(.*\)"$/\1/p')

{
  echo "release_version=$version"
  echo "release_tag=android-$version"
  echo "published_url=https://maven.pkg.github.com/$GITHUB_REPOSITORY/com/beeper/ffmpeg-kit/$version/ffmpeg-kit-$version.pom"
  echo "latest=$latest"
  echo "current=$current"
} >> "$BUMP_OUTPUT"
