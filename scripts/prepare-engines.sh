#!/usr/bin/env bash
# Assemble the published Android ARM64 runtime from the upstream release.
set -euo pipefail
cd "$(dirname "$0")/.."
out=app/build/runtime
cache=${POCKETORCA_DOWNLOAD_CACHE:-"${XDG_CACHE_HOME:-$HOME/.cache}/pocketorca"}
mkdir -p "$cache" "$out"
fetch() {
    local name=$1 url=$2 hash=$3
    if ! echo "$hash  $cache/$name" | sha256sum --check --status; then
        curl --fail --location --retry 2 "$url" -o "$cache/$name.part"
        echo "$hash  $cache/$name.part" | sha256sum -c -
        mv "$cache/$name.part" "$cache/$name"
    fi
}
fetch base-1.5.3.apk https://github.com/PocketOrca/PocketOrca-LLM/releases/download/v1.5.3/PocketOrca-LLM-v1.5.3-release.apk dfc2ad54f1508c3adf02021514fc859e62d26e7093559f2c3fa6f5fbc1f233f1
fetch sherpa.aar https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.15/sherpa-onnx-1.12.15.aar 6994c53380846107b0363fee02fa9db6176c61c746a2315893c6b01e7f6d4c1d
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
unzip -qo "$cache/base-1.5.3.apk" 'lib/arm64-v8a/*' -d "$tmp"
dst="$tmp/lib/arm64-v8a"
unzip -p "$cache/sherpa.aar" classes.jar > "$out/sherpa.jar"
mkdir -p "$out/jniLibs/arm64-v8a"
cp "$dst"/* "$out/jniLibs/arm64-v8a/"
