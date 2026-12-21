#!/usr/bin/env bash
set -euo pipefail
repo=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$repo"
if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
  printf '%s\n' 'Build this package on x86_64 Linux with JDK 21.' >&2
  exit 2
fi
version=$(sed -n 's/^app\.version=\([0-9.]*\).*/\1/p' src/main/resources/app-version.properties)
[[ $version =~ ^[0-9]+(\.[0-9]+){3}$ ]]
name="ZI-Ops-$version-linux-x86_64.tar.gz"
out="$repo/dist/$version"
mkdir -p "$out"
[[ ! -e "$out/$name" ]] || { printf 'Already exists: %s\n' "$out/$name" >&2; exit 1; }
bash ./gradlew --no-daemon --console=plain '-Pkotlin.compiler.execution.strategy=in-process' \
  run --args=--self-test createDistributable "$@"
appdir="$repo/build/compose/binaries/main/app/ZI-Ops"
launcher="$appdir/bin/ZI-Ops"
[[ -x $launcher ]] || { printf 'Expected Linux launcher not found: %s\n' "$launcher" >&2; exit 1; }
if [[ ${ZI_OPS_UI_TEST:-0} == 1 ]]; then
  timeout 45s "$launcher" --ui-self-test --software-render
fi
staged=$(mktemp "$out/.zi-ops-linux.XXXXXXXX")
trap 'rm -f -- "$staged"' EXIT
tar -C "$(dirname -- "$appdir")" -czf "$staged" "$(basename -- "$appdir")"
ln -- "$staged" "$out/$name"
printf 'Linux archive: %s\n' "$out/$name"
