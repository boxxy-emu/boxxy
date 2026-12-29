#!/bin/bash
# Draws the Halo 2 backup scene's layers into the app (needs clang++ and cwebp).
set -e
cd "$(dirname "$0")"
out="$PWD/../../app/src/main/res/drawable-nodpi"
tmp=$(mktemp -d)
clang++ -std=c++17 -O3 -ffast-math -o "$tmp/scene" scene.cpp
(cd "$tmp" && ./scene 1240 1080 4)
mkdir -p "$out"
for layer in back mist; do
    cwebp -quiet -q 92 -m 6 -sharp_yuv -alpha_q 95 "$tmp/$layer.pam" -o "$out/halo2_scene_$layer.webp"
done
rm -r "$tmp"
