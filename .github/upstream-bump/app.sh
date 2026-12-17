#!/bin/bash
set -euo pipefail

app=$1
version=$2
file=android/gradle/libs.versions.toml

sed -i "s|^\(ffmpeg-kit = { module = \"com.beeper:ffmpeg-kit\", version = \")[^\"]*\"|\1$version\"|" "$app/$file"
if git -C "$app" diff --quiet -- "$file"; then
  echo "::warning::$file already points at $version"
  exit 4
fi

echo "app_title=Android: bump ffmpeg-kit to $version" >> "$BUMP_OUTPUT"
