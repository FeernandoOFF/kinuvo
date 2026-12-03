#!/bin/sh
set -eu

root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$root"

./gradlew -q --console=plain :apps:web:wasmJsBrowserDistribution :apps:cli:bootJar

web="$root/apps/web/build/dist/wasmJs/productionExecutable"
jar="$root/apps/cli/build/libs/cli-jvm-executable.jar"
staging=$(mktemp -d)
trap 'rm -rf "$staging"' EXIT HUP INT TERM
cp -R "$web" "$staging/web"
printf '%s' "${KINUVO_VERSION:-dev}" > "$staging/kinuvo-version"
jar uf "$jar" -C "$staging" web -C "$staging" kinuvo-version

if [ "$(uname -s)" = Darwin ] || [ "$(uname -m)" = x86_64 ]; then
    "$root/scripts/build-local-voice.sh"
    mkdir -p "$staging/server-voice"
    cp -R "$root/build/voice-worker/." "$staging/server-voice/"
    jar uf "$jar" -C "$staging" server-voice
fi

printf '\nServer with web app: %s\n' "$jar"
