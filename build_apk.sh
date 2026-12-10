#!/usr/bin/env bash
set -euo pipefail

BASE_DIR="/Users/zhanshiqing/chengmou-eyecare"
SHARED_TOOLS="/Users/zhanshiqing/laundry-rain-guard/.android-toolchain"
TOOLS_DIR="$SHARED_TOOLS"
PROJ_DIR="$BASE_DIR/android-apk-project/app/src/main"
BUILD_DIR="$BASE_DIR/.apk-build"
OUT_APK="$BASE_DIR/澄眸.apk"

mkdir -p "$PROJ_DIR/assets" "$BUILD_DIR"
cp -f "$BASE_DIR/index.html" "$PROJ_DIR/assets/index.html"

export JAVA_HOME="$TOOLS_DIR/jdk/zulu-17.jdk/Contents/Home"
if [ ! -d "$JAVA_HOME" ]; then
  export JAVA_HOME="$TOOLS_DIR/jdk"
fi
export PATH="$JAVA_HOME/bin:$PATH"

AAPT2="$TOOLS_DIR/build-tools/aapt2"
D8="$TOOLS_DIR/build-tools/d8"
ZIPALIGN="$TOOLS_DIR/build-tools/zipalign"
APKSIGNER="$TOOLS_DIR/build-tools/apksigner"
ANDROID_JAR="$TOOLS_DIR/android.jar"

echo "[1/3] Compiling resources & generating R.java..."
rm -rf "$BUILD_DIR"/*
mkdir -p "$BUILD_DIR/compiled_res" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

"$AAPT2" compile --dir "$PROJ_DIR/res" -o "$BUILD_DIR/compiled_res/res.zip"
"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$PROJ_DIR/AndroidManifest.xml" \
  -A "$PROJ_DIR/assets" \
  --java "$BUILD_DIR/gen" \
  -o "$BUILD_DIR/unaligned.apk" \
  "$BUILD_DIR/compiled_res/res.zip"

echo "[2/3] Compiling Java sources & converting to DEX..."
javac -source 11 -target 11 -encoding UTF-8 \
  -cp "$ANDROID_JAR" \
  -d "$BUILD_DIR/classes" \
  "$PROJ_DIR/java/com/chengmou/eyecare/MainActivity.java" \
  "$PROJ_DIR/java/com/chengmou/eyecare/EyeCareService.java" \
  "$PROJ_DIR/java/com/chengmou/eyecare/BootReceiver.java" \
  "$BUILD_DIR/gen/com/chengmou/eyecare/R.java"

CLASS_FILES=$(find "$BUILD_DIR/classes" -name "*.class")
"$D8" --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" $CLASS_FILES

cd "$BUILD_DIR/dex"
zip -q "$BUILD_DIR/unaligned.apk" classes.dex
cd "$BASE_DIR"

echo "[3/3] Aligning & signing 澄眸.apk..."
"$ZIPALIGN" -f -p 4 "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"

KEYSTORE="$TOOLS_DIR/release-key.jks"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:123456 \
  --key-pass pass:123456 \
  --v4-signing-enabled false \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

rm -f "$OUT_APK.idsig"
"$APKSIGNER" verify --verbose "$OUT_APK"
ls -lh "$OUT_APK"
echo "✅ 澄眸 APK 编译签名完成: $OUT_APK"
