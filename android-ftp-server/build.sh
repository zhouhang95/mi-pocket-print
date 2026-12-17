#!/bin/bash
set -e
SDK=/tmp/android-sdk
BT=$SDK/build-tools/33.0.2
PLATFORM=$SDK/platforms/android-33
PROJ=/Users/zhouhang/Code/mihome_printer/android-ftp-server
OUT=$PROJ/build
JAVA_HOME=$(/usr/libexec/java_home)
JAVAC=$JAVA_HOME/bin/javac
KEYTOOL=$JAVA_HOME/bin/keytool

cd "$PROJ"; rm -rf "$OUT"; mkdir -p "$OUT/obj" "$OUT/dex" "$OUT/gen" "$OUT/bin"

echo "=== javac ==="
$JAVAC --release 8 -classpath "$PLATFORM/android.jar" \
  -d "$OUT/obj" $(find src -name "*.java")
echo "  classes: $(find "$OUT/obj" -name '*.class' | wc -l | tr -d ' ')"

echo "=== d8 ==="
$BT/d8 --lib "$PLATFORM/android.jar" --min-api 21 --output "$OUT/dex" \
  $(find "$OUT/obj" -name "*.class")

echo "=== aapt2 link ==="
$BT/aapt2 link -o "$OUT/bin/unsigned.apk" -I "$PLATFORM/android.jar" \
  --manifest AndroidManifest.xml --java "$OUT/gen" \
  --min-sdk-version 21 --target-sdk-version 33

echo "=== dex into apk ==="
cd "$OUT/dex" && zip -q "$OUT/bin/unsigned.apk" classes.dex && cd "$PROJ"

echo "=== zipalign + sign ==="
$BT/zipalign -f -p 4 "$OUT/bin/unsigned.apk" "$OUT/bin/aligned.apk"
if [ ! -f "$PROJ/debug.keystore" ]; then
  $KEYTOOL -genkeypair -keystore "$PROJ/debug.keystore" -storepass android \
    -keypass android -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" \
    -keyalg RSA -keysize 2048 -validity 10000 >/dev/null 2>&1
fi
$BT/apksigner sign --ks "$PROJ/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/bin/ftpserver.apk" "$OUT/bin/aligned.apk"

echo "=== 完成 ==="
ls -lh "$OUT/bin/ftpserver.apk"
$BT/apksigner verify "$OUT/bin/ftpserver.apk" && echo "签名校验通过"
