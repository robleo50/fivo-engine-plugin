#!/usr/bin/env bash
# Copyright Linkworks Inc.
# Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
# <https://polyformproject.org/licenses/strict/1.0.0>.
#
# Builds and unit-tests the Fivo engine plugin for one engine family against that engine's own
# libraries, in a JDK container.
#
#   FIVO_PLUGIN_WORK=<scratch folder outside the repo> ./build.sh mirth|oie [harness]
#
# Nothing is written into the repo. The engine libraries are never committed: they come from the
# official release at build time, checked by a checksum (the image digest for Mirth, the SHA-256
# of the release file for OIE). JUnit comes from Maven Central, checked by its SHA-256.
# With "harness" the test-only parts are built too (made-up channels, the stand-in plugin).
set -euo pipefail
FAMILY=${1:?mirth or oie}
EXTRA=${2:-}
WORK=${FIVO_PLUGIN_WORK:?set FIVO_PLUGIN_WORK to a scratch folder outside the repo}
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
NAMES=${FIVO_PLUGIN_NAMES:-fivo-plugin}
JDK_IMAGE='eclipse-temurin:17-jdk@sha256:1d0ac6d98a063ae0e3971141faa815077dbf7a76aff7759fd1123d7256307ca9'
MIRTH_IMAGE='nextgenhealthcare/connect:4.5.2@sha256:4afa295cfe7c5ffd596efee69594157fea87202e33d66bb4a98a52db4598f836'
OIE_URL='https://github.com/OpenIntegrationEngine/engine/releases/download/v4.7.0/oie_unix_4_7_0.tar.gz'
OIE_SHA256='ab08558873dc6be1e474afaacc46efe94d29c945cd3381c10d0ae548ecb429de'
JUNIT_URL='https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/1.10.2/junit-platform-console-standalone-1.10.2.jar'
JUNIT_SHA256='a1de557821293ce903c213c694165fff532cf92081bac4238b9e05b35f04f43f'
export MSYS_NO_PATHCONV=1
winpath() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }

mkdir -p "$WORK/engine" "$WORK/dl" "$WORK/dist" "$WORK/testkeys"
case "$FAMILY" in
  mirth)
    VERSION=4.5.2
    RELEASE=8
    LIBS="$WORK/engine/mirth"
    if [ ! -d "$LIBS/server-lib" ]; then
      mkdir -p "$LIBS"
      docker pull -q "$MIRTH_IMAGE" >/dev/null
      docker rm -f "$NAMES-extract" >/dev/null 2>&1 || true
      docker create --name "$NAMES-extract" "$MIRTH_IMAGE" >/dev/null
      docker cp "$NAMES-extract:/opt/connect/server-lib" "$(winpath "$LIBS")/server-lib"
      docker cp "$NAMES-extract:/opt/connect/extensions" "$(winpath "$LIBS")/extensions"
      docker rm "$NAMES-extract" >/dev/null
    fi
    ;;
  oie)
    VERSION=4.7.0
    RELEASE=17
    LIBS="$WORK/engine/oie/oie"
    TARBALL="$WORK/dl/oie_unix_4_7_0.tar.gz"
    [ -f "$TARBALL" ] || curl -fsSL -o "$TARBALL" "$OIE_URL"
    echo "$OIE_SHA256 *$TARBALL" | sha256sum -c - >/dev/null || { echo "checksum mismatch for the OIE release" >&2; exit 1; }
    if [ ! -d "$LIBS/server-lib" ]; then
      mkdir -p "$WORK/engine/oie"
      (cd "$WORK/dl" && tar --force-local -xzf oie_unix_4_7_0.tar.gz -C ../engine/oie)
    fi
    ;;
  *) echo "unknown family: $FAMILY" >&2; exit 2 ;;
esac

JUNIT="$WORK/dl/junit-console.jar"
[ -f "$JUNIT" ] || curl -fsSL -o "$JUNIT" "$JUNIT_URL"
echo "$JUNIT_SHA256 *$JUNIT" | sha256sum -c - >/dev/null || { echo "checksum mismatch for JUnit" >&2; exit 1; }

# The signature tests check rule sets signed by Node with the byte rule of the contract. The test
# key is made here, at run time, and is never committed.
node "$(winpath "$HERE/tools/sign-test-rules.mjs")" "$(winpath "$WORK/testkeys")"

# The build container gets its files by copy and gives the result back by copy: no folder of this
# machine is mounted, so the same script works where Docker runs beside the caller (CI runners).
C="$NAMES-build-$FAMILY"
docker rm -f "$C" >/dev/null 2>&1 || true
docker create --name "$C" "$JDK_IMAGE" sh /src/build-inside.sh "$FAMILY" "$VERSION" "$RELEASE" "$EXTRA" >/dev/null
docker cp "$(winpath "$HERE")/." "$C:/src"
docker cp "$(winpath "$LIBS")/server-lib" "$C:/engine-server-lib"
docker cp "$(winpath "$LIBS")/extensions" "$C:/engine-extensions"
docker cp "$(winpath "$JUNIT")" "$C:/junit-console.jar"
docker cp "$(winpath "$WORK/testkeys")" "$C:/testkeys"
STATUS=0
docker start -a "$C" || STATUS=$?
if [ "$STATUS" = 0 ]; then
  rm -rf "$WORK/dist/$FAMILY"
  docker cp "$C:/out/$FAMILY" "$(winpath "$WORK/dist")/$FAMILY"
fi
docker rm -f "$C" >/dev/null
exit "$STATUS"
