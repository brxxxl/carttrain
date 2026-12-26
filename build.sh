#!/bin/sh
# Builds CartTrain.jar against the Paper server itself (the plugin moves the carts through the server's own classes).
#   PAPER=/path/to/server ./build.sh
# PAPER is the folder of a Paper server that has started once: it holds versions/ and libraries/.
set -e
cd "$(dirname "$0")"
: "${PAPER:?folder of a Paper server that has started once}"
CP=$(find "$PAPER/versions" "$PAPER/libraries" -name '*.jar' | tr '\n' ':')
rm -rf out && mkdir out
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 25 -nowarn -cp "$CP" -d out src/carttrain/*.java
cp src/plugin.yml src/config.yml LICENSE out/
rm -f CartTrain.jar
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" cf CartTrain.jar -C out .
ls -la CartTrain.jar
