#!/bin/bash
set -euo pipefail

tag=$1
upstream=https://github.com/FFmpeg/FFmpeg
gradle_files=(tools/android/build.gradle android/ffmpeg-kit-android-lib/build.gradle)

line_of() { grep -oE '^n[0-9]+\.[0-9]+' <<< "$1"; }
newer() { [ "$1" != "$2" ] && [ "$(printf '%s\n%s\n' "$1" "$2" | sort -V | tail -1)" = "$2" ]; }
refuse() { echo "::error::$1"; exit 5; }

git fetch -q origin vendor/fftools
unsynced=$(git log origin/vendor/fftools..HEAD --format='%h %s' --grep='^Import fftools from FFmpeg ')
[ -z "$unsynced" ] || refuse "main has fftools imports that vendor/fftools doesn't hold yet, so the sync has to run first: $unsynced"

source scripts/source.sh
current=$(get_library_source ffmpeg 2)

[ "$(line_of "$tag")" = "$(line_of "$current")" ] ||
  refuse "$tag is not on the $(line_of "$current") line that this branch ships ($current)"
newer "$current" "$tag" || refuse "$tag is not newer than $current, the version this branch builds"

imported=$(git log origin/vendor/fftools --format=%s | sed -n 's/^Import fftools from FFmpeg //p' | sort -V | tail -1)
[ -n "$imported" ] || refuse "origin/vendor/fftools has no 'Import fftools from FFmpeg <tag>' commit to compare against"
newer "$imported" "$tag" || refuse "$tag is not newer than $imported, the newest fftools import on vendor/fftools"

work=$(mktemp -d)
git clone -q --filter=blob:none --no-checkout "$upstream" "$work/ffmpeg"
for ref in "$current" "$tag"; do
  git -C "$work/ffmpeg" rev-parse -q --verify "refs/tags/$ref^{commit}" > /dev/null
done
commit=$(git -C "$work/ffmpeg" rev-parse "refs/tags/$tag^{commit}")

structural=$(git -C "$work/ffmpeg" diff --name-status --diff-filter=ADR "$current" "$tag" -- fftools)
if [ -n "$structural" ]; then
  echo "::warning::fftools files were added, removed or renamed between $current and $tag"
  echo "$structural"
  exit 3
fi

patch=tools/protocols/libavformat_file.patch
if [ -f "$patch" ]; then
  mkdir -p "$work/patchcheck/libavformat"
  git -C "$work/ffmpeg" show "$tag:libavformat/file.c" > "$work/patchcheck/libavformat/file.c"
  (cd "$work/patchcheck" && git apply --check "$OLDPWD/$patch") || {
    echo "::warning::$patch no longer applies to libavformat/file.c at $tag"
    exit 3
  }
fi

git worktree add -q --detach "$work/vendor" origin/vendor/fftools
for dir in android/ffmpeg-kit-android-lib/src/main/cpp apple/src; do
  for f in "$work/vendor/$dir"/fftools_*; do
    name=$(basename "$f" | sed 's/^fftools_//')
    path=$name
    git -C "$work/ffmpeg" cat-file -e "$tag:fftools/$path" 2> /dev/null || path=$(echo "$name" | sed 's|_|/|')
    git -C "$work/ffmpeg" show "$tag:fftools/$path" > "$f"
  done
done
git -C "$work/vendor" add -A
git -C "$work/vendor" diff --cached --quiet && refuse "The $tag fftools are identical to the ones on vendor/fftools"
git -C "$work/vendor" commit -q -m "Import fftools from FFmpeg $tag" -m "Upstream: $upstream $tag ($commit)"
vendor_commit=$(git -C "$work/vendor" rev-parse HEAD)

git merge -q -X no-renames --no-edit "$vendor_commit" || {
  git merge --abort
  echo "::warning::Merging the $tag fftools conflicts with ffmpeg-kit's changes"
  exit 3
}

sed -i "/^  ffmpeg)\$/,/;;/{s|SOURCE_REPO_URL=.*|SOURCE_REPO_URL=\"$upstream\"|;s|SOURCE_ID=.*|SOURCE_ID=\"$tag\"|}" scripts/source.sh
git add scripts/source.sh
git commit -q -m "Android: build FFmpeg $tag" -m "Upstream: $upstream $tag ($commit)"

published=$(sed -n 's/^ *version = "\(.*\)"$/\1/p' tools/android/build.gradle)
series=$(line_of "$tag")
series=${series#n}
build=0
[ "${published%-*}" != "$series" ] || build=${published##*-}
newest=$(git tag --list "android-${series}-*" | sed "s/^android-${series}-//" | sort -n | tail -1)
[ -z "$newest" ] || [ "$newest" -le "$build" ] || build=$newest
release="${series}-$(( build + 1 ))"
for file in "${gradle_files[@]}"; do
  sed -i "s/^\( *version = \)\"[^\"]*\"\$/\1\"$release\"/" "$file"
done
git commit -q -m "Android: publish as $release" -- "${gradle_files[@]}"

{
  echo "release_version=$release"
  echo "release_tag=android-$release"
  echo "previous_tag=android-$published"
  echo "artifact=ffmpeg-kit-$release"
  echo "compare_url=https://github.com/FFmpeg/FFmpeg/compare/$current...$tag"
  echo "summary=FFmpeg $current to $tag, as com.beeper:ffmpeg-kit:$release"
} >> "$BUMP_OUTPUT"
