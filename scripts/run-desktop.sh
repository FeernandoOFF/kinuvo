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
speech_java=${JAVA_HOME:-}
case "$speech_java" in *jbr*) ;; *) speech_java= ;; esac
find_speech_java() {
    for release in "$HOME/.gradle/jdks/"*/*/Contents/Home/release "$HOME/.gradle/jdks/"*/Contents/Home/release; do
        [ -f "$release" ] || continue
        grep -q 'IMPLEMENTOR="JetBrains' "$release" || continue
        case "$(head -n 1 "$release")" in
            'JAVA_VERSION="25.'*) printf '%s\n' "${release%/release}"; return ;;
        esac
    done
}
if [ -z "$speech_java" ]; then speech_java=$(find_speech_java); fi
if [ -z "$speech_java" ]; then
    # Gradle provisions a JetBrains Runtime 25 toolchain for the desktop module.
    ./gradlew -q --console=plain -Pkinuvo.jbr=true :apps:desktop:compileKotlin
    speech_java=$(find_speech_java)
fi
[ -n "$speech_java" ] || { echo 'Set JAVA_HOME to a JetBrains Runtime 25 SDK to package macOS Voice chat.' >&2; exit 1; }
JAVA_HOME="$speech_java" KINUVO_DESKTOP_APP_IMAGE=1 ./scripts/package.sh desktop
umask 077
mkdir -p "$KINUVO_HOME/logs"
exec python3 scripts/launch-desktop.py "$PWD/dist/Kinuvo.app" "$@"
