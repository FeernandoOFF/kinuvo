#!/bin/sh
set -eu
kinuvo_project_root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
[ "${1:-}" = --skip-local-voice ] || "$kinuvo_project_root/scripts/build-local-voice.sh"
mkdir -p "$kinuvo_project_root/build"
source="$kinuvo_project_root/client/ui/native/macos"
library="$kinuvo_project_root/build/libKinuvoSpeech.dylib"
swiftc -O -emit-library -module-name KinuvoSpeech -module-cache-path "$kinuvo_project_root/build/swift-module-cache" \
    "$source/Bridge.swift" "$source/Speech.swift" "$source/LocalSpeech.swift" -o "$library"
codesign --force --sign - "$library" >&2
# Remove the rejected capture helper from earlier development builds.
rm -f "$kinuvo_project_root/build/KinuvoSpeech.app/Contents/MacOS/KinuvoSpeech" "$kinuvo_project_root/build/KinuvoSpeech.app/Contents/Info.plist"
printf '%s\n' "$library"
