#!/bin/bash
set -euo pipefail

version=$(sed -n 's/^ *version = "\(.*\)"$/\1/p' tools/android/build.gradle)

{
  echo "release_version=$version"
  echo "release_tag=android-$version"
} >> "$BUMP_OUTPUT"
