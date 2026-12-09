#!/bin/sh
# Builds, installs and launches the iOS app through its Xcode project, which runs Gradle for the Kotlin framework.
#   scripts/run-ios.sh [-p iosSimulatorArm64|iosArm64] [--device-id <simulator or device id>]
set -eu
cd "$(dirname "$0")/.."
platform=iosSimulatorArm64
device=
while [ "$#" -gt 0 ]; do
    case $1 in
        -p) platform=${2:?-p needs a value}; shift 2 ;;
        --device-id) device=${2:?--device-id needs a value}; shift 2 ;;
        *) echo "Unknown argument: $1" >&2; exit 2 ;;
    esac
done
bundle=com.feernandooff.kinuvo
derived=build/ios-derived
case $platform in
    iosSimulatorArm64)
        [ -n "$device" ] || device=$(xcrun simctl list devices booted -j | python3 -I -c 'import json,sys
d=[x["udid"] for v in json.load(sys.stdin)["devices"].values() for x in v if x["state"]=="Booted"]
print(d[0] if d else "")')
        [ -n "$device" ] || { echo "Boot a simulator or pass --device-id" >&2; exit 1; }
        xcodebuild -project apps/ios/module.xcodeproj -scheme ios -configuration Debug -destination "id=$device" -derivedDataPath "$derived" build
        xcrun simctl install "$device" "$derived/Build/Products/Debug-iphonesimulator/Kinuvo.app"
        xcrun simctl launch "$device" "$bundle" ;;
    iosArm64)
        [ -n "$device" ] || { echo "Pass --device-id (xcrun devicectl list devices)" >&2; exit 1; }
        xcodebuild -project apps/ios/module.xcodeproj -scheme ios -configuration Debug -destination "id=$device" -derivedDataPath "$derived" -allowProvisioningUpdates build
        xcrun devicectl device install app --device "$device" "$derived/Build/Products/Debug-iphoneos/Kinuvo.app"
        xcrun devicectl device process launch --device "$device" "$bundle" ;;
    *) echo "Unknown platform: $platform" >&2; exit 2 ;;
esac
