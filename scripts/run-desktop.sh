#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
export KINUVO_HOME="${KINUVO_HOME:-$HOME/.kinuvo}"
export KINUVO_EMBEDDED_PORT="${KINUVO_EMBEDDED_PORT:-8787}"
if [ "$(uname -s)" != Darwin ]; then
    case "$(uname -s)" in
        MINGW* | MSYS* | CYGWIN*) powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build-windows-speech.ps1 ;;
    esac
    for argument in "$@"; do
        [ "$argument" = --compose-hot-reload ] && exec ./gradlew -q --console=plain :apps:desktop:hotRun
    done
    exec ./scripts/gradle-run.sh :apps:desktop:run "$@"
fi
for argument in "$@"; do
    if [ "$argument" = --compose-hot-reload ]; then
        ./scripts/build-mac-speech.sh >/dev/null
        ./scripts/build-mac-apple.sh >/dev/null
        # The desktop module adds -XstartOnFirstThread and native access to the hot-reload JVM on macOS.
        exec ./gradlew -q --console=plain :apps:desktop:hotRun
    fi
done
# Launch the host app through LaunchServices so it owns in-process TCC requests.
./gradlew -q --console=plain :apps:desktop:createDistributable
umask 077
mkdir -p "$KINUVO_HOME/logs"
exec python3 scripts/launch-desktop.py "$PWD/apps/desktop/build/compose/binaries/main/app/Kinuvo.app" "$@"
