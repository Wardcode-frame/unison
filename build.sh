#!/usr/bin/env bash
# Builds, shrinks and signs the app with the SDK tools alone: no Gradle, no dependencies.
#   ./build.sh        app only     ./build.sh test   run the tests too
# Needs ANDROID_HOME and a JDK (17+). Signs with $KEYSTORE and $KEY_PASS, or a throwaway debug key.
set -euo pipefail
cd "$(dirname "$0")"

newest() { echo "$1/$(ls "$1" | grep -E "$2" | sort -V | tail -1)"; }
sdk=${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}
tools=$(newest "$sdk/build-tools" '^[0-9.]+$')
platform=$(newest "$sdk/platforms" '^android-(3[6-9]|[4-9][0-9])(\.[0-9]+)?$')/android.jar
code=${VERSION_CODE:-1}
name=${VERSION_NAME:-dev}

rm -rf build
mkdir -p build/{app,core,gen,dex,web}

if [ "${1:-}" = test ]; then
  javac -nowarn -d build/core src/core/unison/*.java test/unison/*.java 2>/dev/null ||
    javac -d build/core src/core/unison/*.java test/unison/*.java
  java -XX:TieredStopAtLevel=1 -XX:+UseSerialGC -cp build/core unison.Tests & java_test=$!
fi

# Comments and indentation stay in the source only.
sed -E 's/^ +//; /^\/\//d; /^$/d' web/index.html > build/web/index.html
if [ "${1:-}" = test ]; then node test/web.mjs build/web/index.html & web_test=$!; fi
"$tools/aapt2" compile --dir res -o build/res.zip
"$tools/aapt2" link -o build/app.zip -I "$platform" --manifest AndroidManifest.xml -A build/web \
  --java build/gen --custom-package unison --min-sdk-version 26 --target-sdk-version 36 \
  --version-code "$code" --version-name "$name" --no-auto-version --no-xml-namespaces build/res.zip
javac -g:none -nowarn -Xlint:-options --release 17 -XDstringConcat=inline -cp "$platform" -d build/app \
  build/gen/unison/R.java src/core/unison/*.java src/app/unison/*.java 2> >(grep -v '^Note:' >&2)
find build/app -name '*.class' > build/classes.txt
java -XX:TieredStopAtLevel=1 -cp "$tools/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 26 \
  --lib "$platform" --pg-conf shrink.pro --output build/dex @build/classes.txt
"$tools/aapt2" optimize --collapse-resource-names --shorten-resource-paths -o build/small.zip build/app.zip
unzip -q build/small.zip -d build/dex
# Android 11 and later refuse to install an app whose resource table is compressed.
(cd build/dex && zip -q -0 -X ../packed.zip resources.arsc && zip -q -r -9 -X -D ../packed.zip . -x resources.arsc)
"$tools/zipalign" -f -z 4 build/packed.zip build/aligned.apk

if [ -z "${KEYSTORE:-}" ]; then
  KEYSTORE=${TMPDIR:-/tmp}/unison-debug.jks KEY_PASS=unison
  [ -f "$KEYSTORE" ] || keytool -genkeypair -keystore "$KEYSTORE" -storepass unison -alias unison \
    -keyalg EC -groupname secp256r1 -validity 10000 -dname CN=Unison 2>/dev/null
fi
export KEY_PASS
java -XX:TieredStopAtLevel=1 -jar "$tools/lib/apksigner.jar" sign --ks "$KEYSTORE" --ks-pass env:KEY_PASS \
  --min-sdk-version 26 --v1-signing-enabled false --v3-signing-enabled false --v4-signing-enabled false --out build/unison.apk build/aligned.apk

# No "grep -q" here: it can quit before unzip is done, which pipefail reports as a failure.
unzip -v build/unison.apk | grep 'Stored.* resources.arsc$' > /dev/null && "$tools/zipalign" -c 4 build/unison.apk ||
  { echo "Android would refuse to install this app" >&2; exit 1; }
"$tools/apksigner" verify --min-sdk-version 26 build/unison.apk

if [ "${1:-}" = test ]; then wait $java_test; wait $web_test; fi
echo "build/unison.apk: $(wc -c < build/unison.apk | tr -d ' ') bytes"
