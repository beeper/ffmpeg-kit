#!/bin/bash
set -euo pipefail

upstream=https://github.com/FFmpeg/FFmpeg

source scripts/source.sh
current=$(get_library_source ffmpeg 2)
line=$(grep -oE '^n[0-9]+\.[0-9]+' <<< "$current")

latest=$(git ls-remote --tags --refs "$upstream" "refs/tags/${line}.*" |
  sed 's|.*refs/tags/||' |
  { grep -E "^${line//./\\.}(\.[0-9]+)?$" || true; } |
  sort -V | tail -1)

newer_line=$(git ls-remote --tags --refs "$upstream" 'refs/tags/n[0-9]*.[0-9]*' |
  sed 's|.*refs/tags/||' |
  { grep -E '^n[0-9]+\.[0-9]+$' || true; } |
  sort -V | tail -1)
if [ -n "$newer_line" ] && [ "$(printf '%s\n%s\n' "${line}" "${newer_line}" | sort -V | tail -1)" != "$line" ]; then
  echo "::notice::FFmpeg ${newer_line} is out; the bump job only follows the ${line} line, so moving to ${newer_line} is a manual bump."
fi

{
  echo "current=$current"
  echo "latest=${latest:-$current}"
  if [ -n "$latest" ] && [ "$(printf '%s\n%s\n' "$current" "$latest" | sort -V | tail -1)" != "$current" ]; then
    echo "needs_bump=true"
  else
    echo "needs_bump=false"
  fi
} >> "$BUMP_OUTPUT"
