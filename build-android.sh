#!/bin/sh
set -e

./android.sh \
  --enable-android-media-codec \
  --enable-android-zlib \
  --enable-dav1d \
  --enable-lame \
  --enable-libtheora \
  --enable-libvpx \
  --enable-libwebp \
  --enable-openh264 \
  --enable-opus \
  "$@"
