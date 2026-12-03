#!/bin/sh
# Builds, installs and launches the Android app: scripts/run-android.sh [--device-id <adb serial>]
set -eu
cd "$(dirname "$0")/.."
serial=
while [ "$#" -gt 0 ]; do
    case $1 in
        --device-id) serial=${2:?--device-id needs a value}; shift 2 ;;
        *) echo "Unknown argument: $1" >&2; exit 2 ;;
    esac
done
# AGP installs on every connected device unless one is selected.
[ -z "$serial" ] || export ANDROID_SERIAL=$serial
./gradlew -q --console=plain :apps:android:installDebug
adb shell am start -n com.feernandooff.kinuvo.full/dev.kinuvo.android.MainActivity
