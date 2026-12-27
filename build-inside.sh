#!/bin/sh
# Copyright Linkworks Inc.
# Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
# <https://polyformproject.org/licenses/strict/1.0.0>.
#
# Runs inside the JDK container (see build.sh, which copies everything in). /src is this folder,
# /engine-server-lib and /engine-extensions the engine's own libraries, /junit-console.jar JUnit,
# /testkeys the rule sets signed for the tests, /out the output folder.
set -eu
FAMILY=$1
VERSION=$2
RELEASE=$3
EXTRA=${4:-}
PLUGIN_VERSION=$(sed -n 's/.*String VERSION = "\(.*\)";.*/\1/p' /src/src/core/java/io/fivo/engineplugin/FivoCore.java)
CP=$(find /engine-server-lib /engine-extensions -name '*.jar' | sort | tr '\n' ':')
O=/out/$FAMILY
rm -rf "$O"
mkdir -p "$O/c-shared" "$O/c-server" "$O/c-test" "$O/fivo"

javac --release "$RELEASE" -nowarn -cp "$CP" -d "$O/c-shared" $(find /src/src/shared -name '*.java')
javac --release "$RELEASE" -nowarn -cp "$CP:$O/c-shared" -d "$O/c-server" $(find /src/src/core /src/src/engine "/src/src/$FAMILY" -name '*.java')

# The class file version, read from the file itself: 52 is Java 8, 61 is Java 17.
MAJOR=$(od -An -j6 -N2 -tu1 "$O/c-server/io/fivo/engineplugin/FivoCore.class" | awk '{print $1*256+$2}')
echo "class file version of the $FAMILY build: $MAJOR"
if [ "$RELEASE" = 8 ] && [ "$MAJOR" != 52 ]; then echo "not Java 8 class files" >&2; exit 1; fi

javac -nowarn -cp "$CP:$O/c-server:/junit-console.jar" -d "$O/c-test" $(find /src/src/test -name '*.java')
java -Dfivo.vectors=/src/vectors -Dfivo.testkeys=/testkeys -jar /junit-console.jar execute \
  -cp "$O/c-test:$O/c-server:$CP" --scan-class-path "$O/c-test" --fail-if-no-tests --disable-banner --details=summary

jar cf "$O/fivo/fivo-shared.jar" -C "$O/c-shared" .
jar cf "$O/fivo/fivo-server.jar" -C "$O/c-server" .
sed -e "s/@ENGINE_VERSION@/$VERSION/" -e "s/@PLUGIN_VERSION@/$PLUGIN_VERSION/" /src/plugin.xml.template > "$O/fivo/plugin.xml"
cp /src/LICENSE /src/NOTICE "$O/fivo/"
(cd "$O" && jar cMf "fivo-$FAMILY-$VERSION-$PLUGIN_VERSION.zip" fivo)

if [ "$EXTRA" = harness ]; then
  # Test-only parts: the stand-in plugins and the made-up channels. Never part of the product zip.
  mkdir -p "$O/c-other" "$O/c-tls" "$O/c-gen" "$O/m32r1aother" "$O/channels"
  javac --release "$RELEASE" -nowarn -cp "$CP" -d "$O/c-other" $(find /src/harness/other/src/io -name '*.java')
  # the settings class is only on the generator's class path, to write the made-up channel
  javac --release "$RELEASE" -nowarn -cp "$CP" -d "$O/c-tls" $(find /src/harness/other/src/org -name '*.java')
  jar cf "$O/m32r1aother/m32r1aother-server.jar" -C "$O/c-other" .
  sed "s/@ENGINE_VERSION@/$VERSION/" /src/harness/other/plugin.xml.template > "$O/m32r1aother/plugin.xml"
  (cd "$O" && jar cMf m32r1aother.zip m32r1aother)
  javac --release "$RELEASE" -nowarn -cp "$CP:$O/c-tls" -d "$O/c-gen" /src/harness/ChannelGen.java
  java -cp "$CP:$O/c-tls:$O/c-gen" ChannelGen "$O/channels" "$VERSION" "${FIVO_PLUGIN_PLANTED_WORD:-made up zebra words}" 2>"$O/channelgen.err" || { tail -20 "$O/channelgen.err"; exit 1; }
  rm -rf "$O/c-other" "$O/c-tls" "$O/c-gen"
fi
rm -rf "$O/c-shared" "$O/c-server" "$O/c-test"
echo "built $FAMILY $VERSION:"
(cd "$O" && sha256sum fivo-*.zip fivo/*.jar)
