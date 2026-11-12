#!/bin/bash
# 沒有 Android SDK 也能做的驗證（本專案的打包環境連不到 Google／Maven，就是靠這個）：
#   1. 以 android.jar（API 34）＋真實 kotlinx-coroutines＋手寫的 androidx／Shizuku 等「樁」編譯整個專案
#      → 驗證型別、符號、呼叫簽章都對（不產生 APK，也不執行任何 Android 程式碼）。
#   2. 編譯並執行純 JVM 單元測試（verify/AllTests.kt、verify/CallRecTests.kt）。
#
# 需求：JDK 17、Python 3、kotlinc 1.9.x，以及下列三個 jar（路徑以環境變數給）：
#   KOTLINC          kotlinc 執行檔，例如 /opt/kotlinc/bin/kotlinc
#   ANDROID_JAR      android.jar（API 34），例如 $ANDROID_HOME/platforms/android-34/android.jar
#   COROUTINES_JAR   kotlinx-coroutines-core-jvm-1.7.x.jar
#   KOTLIN_STDLIB    kotlin-stdlib.jar（kotlinc 的 lib 目錄內就有）
# 可選：WORK=工作目錄（預設 mktemp）。
#
# 注意：這不能取代實機測試。樁只提供「能編譯」所需的簽章，沒有任何 Android 行為。
set -e
: "${KOTLINC:?請設定 KOTLINC}"; : "${ANDROID_JAR:?請設定 ANDROID_JAR}"
: "${COROUTINES_JAR:?請設定 COROUTINES_JAR}"; : "${KOTLIN_STDLIB:?請設定 KOTLIN_STDLIB}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOLS="$ROOT/verify/tools"
WORK="${WORK:-$(mktemp -d)}"
export JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xss8m}"
mkdir -p "$WORK/out"

python3 "$TOOLS/genR.py" "$ROOT/app/src/main/res" "$WORK/R.kt" >/dev/null
echo "== 編譯整個專案（含樁）=="
"$KOTLINC" -nowarn -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/out" \
  $(find "$ROOT/app/src/main/java" -name '*.kt') "$TOOLS"/stubs/*.kt "$WORK/R.kt"
echo "編譯完成：$(find "$WORK/out" -name '*.class' | wc -l) 個 class"

for t in AllTests CallRecTests; do
  echo "== 執行 $t =="
  mkdir -p "$WORK/$t"
  "$KOTLINC" -nowarn -cp "$WORK/out:$COROUTINES_JAR" -d "$WORK/$t" "$ROOT/verify/$t.kt"
  java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
    -cp "$WORK/$t:$WORK/out:$KOTLIN_STDLIB:$COROUTINES_JAR:$ANDROID_JAR" "${t}Kt" | tail -25
done
