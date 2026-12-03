#!/usr/bin/env bash
# Builds release artifacts into dist/; cli targets this machine's OS and architecture. The desktop app is packaged by Gradle (:apps:desktop:packageDistributionForCurrentOS).
#   scripts/package.sh jar [VERSION]         kinuvo.jar: the Server and CLI with the web app, for any Java 25+
#   scripts/package.sh cli [VERSION] [JAR]   kinuvo-<os>-<arch>.tar.gz (.zip on Windows): bin/kinuvo, lib/kinuvo.jar, runtime/
# JAVA_HOME must be a JetBrains Runtime 25 SDK (jlink, jpackage and jmods).
set -euo pipefail
cd "$(dirname "$0")/.."

target=${1:?jar or cli}
version=${2:-dev}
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

java_home=${JAVA_HOME:?Set JAVA_HOME to a JetBrains Runtime 25 SDK}
java_major=$(sed -n 's/^JAVA_VERSION="\([0-9]*\).*/\1/p' "$java_home/release")
[ "${java_major:-0}" -ge 25 ] || { echo "Packaging requires Java 25+: $java_home" >&2; exit 1; }
# From jdeps --print-module-deps, plus service-loaded jdk.zipfs and jdk.charsets.
modules=java.base,java.desktop,java.instrument,java.logging,java.management,jdk.management,java.naming,java.net.http,jdk.httpserver,jdk.unsupported,jdk.zipfs,jdk.charsets,jdk.localedata
dist=$PWD/dist
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$dist"

# Uncompressed modules make a smaller download (the archive compresses better) and start faster.
runtime() { # runtime <dir> [jlink args]
  "$java_home/bin/jlink" --add-modules "$modules" --strip-debug --no-header-files --no-man-pages \
    --compress zip-0 --output "$@"
}

archive() { # archive <dir-to-pack> <name-without-extension>
  if [ "$os" = windows ]; then
    (cd "$(dirname "$1")" && powershell -NoProfile -Command "Compress-Archive -Path '$(basename "$1")' -DestinationPath '$(cygpath -w "$dist/$2.zip")' -Force")
  else
    tar -C "$(dirname "$1")" -czf "$dist/$2.tar.gz" "$(basename "$1")"
  fi
}

allow_native_access() { # Skiko, QuickJS and Rive load native libraries
  printf 'Enable-Native-Access: ALL-UNNAMED\n' > "$work/native-access.mf"
  "$java_home/bin/jar" ufm "$1" "$work/native-access.mf"
}

tailcat_library() { # platform
  case "$1" in
    macos-arm64 | macos-x64) printf '%s/libKinuvoTailcat.dylib\n' "$1" ;;
    linux-arm64 | linux-x64) printf '%s/libKinuvoTailcat.so\n' "$1" ;;
    windows-x64) printf '%s/KinuvoTailcat.dll\n' "$1" ;;
  esac
}

copy_tailcat() { # platform destination
  local library
  library=$(tailcat_library "$1")
  [ -n "$library" ] || return 0
  local source=libs/tailcat/prebuilt/$library
  [ -f "$source" ] || { echo "Missing $source; run mise run libs:fetch" >&2; exit 1; }
  mkdir -p "$2"
  cp "$source" "$2/"
}

package_jar() {
  KINUVO_VERSION=$version ./package-server.sh
  cp apps/cli/build/libs/cli-jvm-executable.jar "$dist/kinuvo.jar"
  # The JAR is portable, so it carries every desktop Tailcat library whatever host packages it.
  local platform natives=$work/tailcat/BOOT-INF/classes/natives
  for platform in macos-arm64 macos-x64 linux-arm64 linux-x64 windows-x64; do
    copy_tailcat "$platform" "$natives/$platform"
  done
  cp libs/tailcat/LICENSE.tailcat libs/tailcat/LICENSE.tailpocket "$natives/"
  (cd "$work/tailcat" && "$java_home/bin/jar" uf "$dist/kinuvo.jar" BOOT-INF/classes)
  if [ -n "${KINUVO_VOICE_WORKERS:-}" ]; then
    (cd "$KINUVO_VOICE_WORKERS" && "$java_home/bin/jar" uf "$dist/kinuvo.jar" server-voice)
  else
    bundle_voice "$dist/kinuvo.jar"
  fi
  allow_native_access "$dist/kinuvo.jar"
}

bundle_voice() {
  if [ "$os" = macos ] || [ "$arch" = x64 ]; then
    ./scripts/build-local-voice.sh
    mkdir -p "$work/voice/server-voice"
    cp -R build/voice-worker/. "$work/voice/server-voice/"
    (cd "$work/voice" && "$java_home/bin/jar" uf "$1" server-voice)
  fi
}

package_cli() {
  local jar=${1:-}
  if [ -z "$jar" ]; then
    package_jar
    jar=$dist/kinuvo.jar
  fi
  local app=$work/kinuvo
  mkdir -p "$app/bin" "$app/lib"
  cp "$jar" "$app/lib/kinuvo.jar"
  bundle_voice "$app/lib/kinuvo.jar"
  python3 scripts/package-natives.py "$app/lib/kinuvo.jar" "$os" "$arch"
  if [ -n "$(tailcat_library "$os-$arch")" ]; then
    copy_tailcat "$os-$arch" "$app/lib"
    cp libs/tailcat/LICENSE.tailcat libs/tailcat/LICENSE.tailpocket "$app/lib/"
  fi
  runtime "$app/runtime" --include-locales en
  rm -rf "$app/runtime/lib/fonts"
  if [ "$os" = windows ]; then
    printf '@echo off\r\n"%%~dp0..\\runtime\\bin\\java.exe" %%KINUVO_JAVA_OPTS%% -jar "%%~dp0..\\lib\\kinuvo.jar" %%*\r\n' > "$app/bin/kinuvo.cmd"
  else
    cat > "$app/bin/kinuvo" <<'EOF'
#!/bin/sh
self=$0
while [ -L "$self" ]; do
  link=$(readlink "$self")
  case $link in /*) self=$link ;; *) self=$(dirname "$self")/$link ;; esac
done
home=$(cd "$(dirname "$self")/.." && pwd)
exec "$home/runtime/bin/java" ${KINUVO_JAVA_OPTS:-} -jar "$home/lib/kinuvo.jar" "$@"
EOF
    chmod +x "$app/bin/kinuvo"
  fi
  archive "$app" "kinuvo-$os-$arch"
}

case $target in
  jar) package_jar ;;
  cli) package_cli "${3:-}" ;;
  *) echo "Unknown target: $target (jar or cli)" >&2; exit 1 ;;
esac
ls -lh "$dist"
