#!/bin/sh
# Runs a Gradle application task from the checkout root and forwards the remaining arguments to the app.
#   scripts/gradle-run.sh :apps:cli:run serve --host 127.0.0.1
set -eu
cd "$(dirname "$0")/.."
task=${1:?usage: gradle-run.sh <task> [app args...]}
shift
[ "$#" -gt 0 ] || exec ./gradlew -q --console=plain "$task"
args=
for arg in "$@"; do
  case $arg in
    *\'*) quoted="\"$arg\"" ;;
    *) quoted="'$arg'" ;;
  esac
  args="$args $quoted"
done
exec ./gradlew -q --console=plain "$task" --args="${args# }"
