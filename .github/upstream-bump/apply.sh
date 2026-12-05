#!/bin/bash
set -euo pipefail

tag=$1
upstream=https://github.com/FFmpeg/FFmpeg
gradle_files=(tools/android/build.gradle android/ffmpeg-kit-android-lib/build.gradle)

source scripts/source.sh
current=$(get_library_source ffmpeg 2)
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

git fetch -q origin vendor/fftools
git worktree add -q -B vendor/fftools "$work/vendor" origin/vendor/fftools
for dir in android/ffmpeg-kit-android-lib/src/main/cpp apple/src; do
  for f in "$work/vendor/$dir"/fftools_*; do
    name=$(basename "$f" | sed 's/^fftools_//')
    path=$name
    git -C "$work/ffmpeg" cat-file -e "$tag:fftools/$path" 2> /dev/null || path=$(echo "$name" | sed 's|_|/|')
    git -C "$work/ffmpeg" show "$tag:fftools/$path" > "$f"
  done
done
git -C "$work/vendor" add -A
if git -C "$work/vendor" diff --cached --quiet; then
  echo "::notice::vendor/fftools already holds the $tag fftools"
else
  git -C "$work/vendor" commit -q -m "Import fftools from FFmpeg $tag" -m "Upstream: $upstream $tag ($commit)"
fi
if ! git merge-base --is-ancestor vendor/fftools HEAD; then
  git merge -q -X no-renames --no-edit vendor/fftools || {
    git merge --abort
    echo "::warning::Merging the $tag fftools conflicts with ffmpeg-kit's changes"
    exit 3
  }
fi

sed -i "/^  ffmpeg)\$/,/;;/{s|SOURCE_REPO_URL=.*|SOURCE_REPO_URL=\"$upstream\"|;s|SOURCE_ID=.*|SOURCE_ID=\"$tag\"|}" scripts/source.sh
git add scripts/source.sh
git commit -q -m "Android: build FFmpeg $tag" -m "Upstream: $upstream $tag ($commit)"

published=$(sed -n 's/^ *version = "\(.*\)"$/\1/p' tools/android/build.gradle)
series=${published%-*}
newest=$(git tag --list "android-${series}-*" | sed "s/^android-${series}-//" | sort -n | tail -1)
build=${published##*-}
[ -z "$newest" ] || [ "$newest" -le "$build" ] || build=$newest
release="${series}-$(( build + 1 ))"
for file in "${gradle_files[@]}"; do
  sed -i "s/^\( *version = \)\"[^\"]*\"\$/\1\"$release\"/" "$file"
done
git commit -q -m "Android: publish as $release" -- "${gradle_files[@]}"

{
  echo "release_version=$release"
  echo "release_tag=android-$release"
  echo "push_refs=vendor/fftools"
  echo "previous_tag=android-$published"
  echo "artifact=ffmpeg-kit-$release"
  echo "compare_url=https://github.com/FFmpeg/FFmpeg/compare/$current...$tag"
  echo "summary=FFmpeg $current to $tag, as com.beeper:ffmpeg-kit:$release"
} >> "$BUMP_OUTPUT"
