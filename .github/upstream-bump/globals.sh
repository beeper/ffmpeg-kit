#!/bin/bash
set -euo pipefail
export LC_ALL=C

old=$1
new=$2
library=libffmpegkit.so

nm=$(find "${ANDROID_SDK_ROOT:-/nonexistent}/ndk" -name llvm-nm -type f 2> /dev/null | sort | tail -1 || true)
nm=${nm:-nm}

work=$(mktemp -d)
status=0
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
  for side in old new; do
    aar=${!side}
    mkdir -p "$work/$side"
    unzip -q -o "$aar" "jni/$abi/$library" -d "$work/$side"
    "$nm" --defined-only "$work/$side/jni/$abi/$library" |
      awk '$2 ~ /^[bBdD]$/ && $3 !~ /^\$/ { print $3 }' | sort -u > "$work/$side/$abi.symbols"
  done
  added=$(comm -13 "$work/old/$abi.symbols" "$work/new/$abi.symbols")
  if [ -n "$added" ]; then
    status=1
    printf '%s\n' "$added" | sed "s/^/$abi /" >> "$work/added.txt"
  fi
done

if [ "$status" -ne 0 ]; then
  names=$(awk '{ print $2 }' "$work/added.txt" | sort -u)
  {
    echo "New mutable globals in the fftools copies of $library since the previous release:"
    echo
    printf '%s\n' "$names" | sed 's/^/- `/; s/$/`/'
    echo
    echo "Each one needs a reset in \`ffmpeg_var_cleanup()\`, \`ffmpeg_opt_var_cleanup()\` or \`ffprobe_var_cleanup()\` (or a reason it doesn't), otherwise a worker keeps its value into the next execution. Check them, then mark this PR ready by hand."
  } > "${GLOBALS_REPORT:-$work/report.md}"
  cat "${GLOBALS_REPORT:-$work/report.md}"
  echo "::error::$(printf '%s\n' "$names" | wc -l) new mutable global symbol(s) in $library, see the job summary"
  exit 6
fi

echo "No new mutable globals in $library."
