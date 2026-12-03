#!/usr/bin/env bash
# Stages the natives and the voice worker the desktop app reads from compose.application.resources.dir.
# Gradle runs this before :apps:desktop:createDistributable; the output is the nativeDistributions appResourcesRootDir.
#   scripts/stage-desktop-resources.sh <output-directory>
set -euo pipefail
cd "$(dirname "$0")/.."

out=${1:?output directory}
case "$(uname -s)" in
  Darwin) os=macos ;;
  Linux) os=linux ;;
  MINGW* | MSYS* | CYGWIN*) os=windows ;;
  *) echo "Unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64 | amd64) arch=x64 ;;
  arm64 | aarch64) arch=arm64 ;;
  *) echo "Unsupported architecture: $(uname -m)" >&2; exit 1 ;;
esac

rm -rf "$out"
mkdir -p "$out/common"
dest=$out/common

case "$os-$arch" in
  macos-*) tailcat=libKinuvoTailcat.dylib ;;
  linux-*) tailcat=libKinuvoTailcat.so ;;
  windows-x64) tailcat=KinuvoTailcat.dll ;;
  *) tailcat= ;;
esac
if [ -n "$tailcat" ]; then
  [ -f "libs/tailcat/prebuilt/$os-$arch/$tailcat" ] || { echo "Missing libs/tailcat/prebuilt/$os-$arch/$tailcat; run mise run libs:fetch" >&2; exit 1; }
  cp "libs/tailcat/prebuilt/$os-$arch/$tailcat" libs/tailcat/LICENSE.tailcat libs/tailcat/LICENSE.tailpocket "$dest/"
fi

if [ "$os" = macos ] || [ "$arch" = x64 ]; then
  ./scripts/build-local-voice.sh
  cp -R build/voice-worker "$dest/"
fi

case $os in
  macos)
    for build in speech apple service; do ./scripts/build-mac-$build.sh > /dev/null; done
    cp build/libKinuvoSpeech.dylib build/libKinuvoApple.dylib build/libKinuvoService.dylib "$dest/" ;;
  windows)
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build-windows-speech.ps1 -OutputPath "$(cygpath -w "$dest/KinuvoSpeech.exe")" ;;
esac
