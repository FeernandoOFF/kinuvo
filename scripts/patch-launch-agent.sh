#!/bin/sh
# Adds the launchd keys the Nucleus launchAgents DSL lacks to the login service agent in a Kinuvo.app.
#   scripts/patch-launch-agent.sh <path/to/Kinuvo.app>
set -eu
plist=${1:?Kinuvo.app}/Contents/Library/LaunchAgents/dev.kinuvo.server.plist
[ -f "$plist" ] || exit 0
for key in AssociatedBundleIdentifiers EnvironmentVariables ThrottleInterval; do
  /usr/libexec/PlistBuddy -c "Delete :$key" "$plist" 2>/dev/null || true
done
/usr/libexec/PlistBuddy \
  -c 'Add :AssociatedBundleIdentifiers array' \
  -c 'Add :AssociatedBundleIdentifiers:0 string dev.kinuvo.desktop' \
  -c 'Add :EnvironmentVariables dict' \
  -c 'Add :EnvironmentVariables:PATH string /opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin' \
  -c 'Add :ThrottleInterval integer 10' \
  "$plist"
