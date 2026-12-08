#!/bin/bash
set -euo pipefail

newer() { [ "$1" != "$2" ] && [ "$(printf '%s\n%s\n' "$1" "$2" | sort -V | tail -1)" = "$2" ]; }

git fetch -q origin vendor/fftools
imported=$(git log origin/vendor/fftools --format=%s | sed -n 's/^Import fftools from FFmpeg //p' | sort -V | tail -1)

while read -r commit subject; do
  [ -n "$commit" ] || continue
  git merge-base --is-ancestor "$commit" origin/vendor/fftools && continue
  tag=${subject#Import fftools from FFmpeg }
  git merge-base --is-ancestor origin/vendor/fftools "$commit" ||
    { echo "::error::$commit ($tag) was not made on top of vendor/fftools, so it can't be fast-forwarded. Redo the import."; exit 1; }
  newer "$imported" "$tag" ||
    { echo "::error::$tag is not newer than $imported on vendor/fftools, refusing to move the branch"; exit 1; }
  outside=$(git diff --name-only "$commit^" "$commit" | grep -vE '(^|/)fftools_[^/]*$' || true)
  [ -z "$outside" ] ||
    { echo "::error::$commit ($tag) touches files other than fftools copies: $outside"; exit 1; }
  git push origin "$commit:refs/heads/vendor/fftools"
  git fetch -q origin vendor/fftools
  imported=$tag
  echo "vendor/fftools now holds the $tag import ($commit)." >> "$GITHUB_STEP_SUMMARY"
done < <(git log origin/main --reverse --format='%H %s' --grep='^Import fftools from FFmpeg ')
