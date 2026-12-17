#!/bin/bash
# 手工构建最小验证 APK（无 Gradle）。依赖 /tmp/android-sdk。
set -e

SDK=/tmp/android-sdk
BT=$SDK/build-tools/33.0.2
PLATFORM=$SDK/platforms/android-33
PROJ=/Users/zhouhang/Code/mihome_printer/android-verify
OUT=$PROJ/build
JAVA_HOME=$(/usr/libexec/java_home)
JAVAC=$JAVA_HOME/bin/javac
KEYTOOL=$JAVA_HOME/bin/keytool

cd "$PROJ"
rm -rf "$OUT"
mkdir -p "$OUT/obj" "$OUT/dex" "$OUT/bin"

echo "=== 1. javac 编译 (--release 8 -> Java 8 bytecode，全部源文件) ==="
$JAVAC -source 8 -target 8 \
  -classpath "$PLATFORM/android.jar" \
  -d "$OUT/obj" \
  $(find src -name "*.java")
if [ $? -ne 0 ]; then echo "✗ javac 编译失败"; exit 1; fi
echo "  编译产物: $(find "$OUT/obj" -name '*.class' | wc -l | tr -d ' ') 个 class"

echo "=== 2. d8 转 dex ==="
$BT/d8 --lib "$PLATFORM/android.jar" \
  --min-api 21 \
  --output "$OUT/dex" \
  $(find "$OUT/obj" -name "*.class") 2>&1 | tail -5

echo "=== 3. aapt2 打包 manifest + 生成 unsigned apk ==="
mkdir -p "$OUT/bin" "$OUT/gen"
$BT/aapt2 link \
  -o "$OUT/bin/unsigned.apk" \
  -I "$PLATFORM/android.jar" \
  --manifest AndroidManifest.xml \
  --java "$OUT/gen" \
  --min-sdk-version 21 \
  --target-sdk-version 33 2>&1 | tail -5
# 确认 manifest 已进包
unzip -l "$OUT/bin/unsigned.apk" | grep -i AndroidManifest || echo "WARN: no manifest"

echo "=== 4. 塞入 classes.dex ==="
cd "$OUT/dex"
zip -q "$OUT/bin/unsigned.apk" classes.dex
cd "$PROJ"

echo "=== 5. zipalign ==="
$BT/zipalign -f -p 4 "$OUT/bin/unsigned.apk" "$OUT/bin/aligned.apk"

echo "=== 6. 生成调试签名并签名 ==="
if [ ! -f "$PROJ/debug.keystore" ]; then
  $KEYTOOL -genkeypair -keystore "$PROJ/debug.keystore" \
    -storepass android -keypass android -alias androiddebugkey \
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 \
    -validity 10000 >/dev/null 2>&1
fi
$BT/apksigner sign --ks "$PROJ/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/bin/ricottprobe.apk" "$OUT/bin/aligned.apk"

echo "=== 完成 ==="
ls -lh "$OUT/bin/ricottprobe.apk"
$BT/apksigner verify "$OUT/bin/ricottprobe.apk" && echo "APK 签名校验通过"
