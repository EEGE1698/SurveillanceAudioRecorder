#!/bin/bash
# 沒有 Android SDK 也能做的驗證（本專案的打包環境連不到 Google／Maven，就是靠這個）：
#   1. 以 android.jar（API 34）＋真實 kotlinx-coroutines＋手寫的 androidx／Shizuku 等「樁」編譯整個專案
#      → 驗證型別、符號、呼叫簽章都對（不產生 APK，也不執行任何 Android 程式碼）。
#   2. 編譯並執行純 JVM 單元測試：
#        AllTests／CallRecTests／FuzzTests／LifecycleTests   不需要替身
#        BackupTests／NamingTests                           需要 org.json 等替身（verify/sim/shadowC）
#        SecurityTests                                      需要記錄用的 NanoHTTPD（verify/sim/shadowD）
#      任何一項失敗，腳本結束碼為 1。
#
# 需求：JDK 17、Python 3、kotlinc 1.9.x，以及下列三個 jar（路徑以環境變數給）：
#   KOTLINC          kotlinc 執行檔，例如 /opt/kotlinc/bin/kotlinc
#   ANDROID_JAR      android.jar（API 34），例如 $ANDROID_HOME/platforms/android-34/android.jar
#   COROUTINES_JAR   kotlinx-coroutines-core-jvm-1.7.x.jar
#   KOTLIN_STDLIB    kotlin-stdlib.jar（kotlinc 的 lib 目錄內就有）
# 可選：WORK=工作目錄（預設 mktemp）。
#
# 另有 verify/tools/run_sim.sh：把 CallController 與 helper 全路徑在 JVM 上以替身實跑（行為模擬）。
#
# 注意：這不能取代實機測試。樁只提供「能編譯」所需的簽章，沒有任何 Android 行為。
set -e
: "${KOTLINC:?請設定 KOTLINC}"; : "${ANDROID_JAR:?請設定 ANDROID_JAR}"
: "${COROUTINES_JAR:?請設定 COROUTINES_JAR}"; : "${KOTLIN_STDLIB:?請設定 KOTLIN_STDLIB}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOLS="$ROOT/verify/tools"; SIM="$ROOT/verify/sim"
WORK="${WORK:-$(mktemp -d)}"
export JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xss8m}"
mkdir -p "$WORK/out"

python3 "$TOOLS/genR.py" "$ROOT/app/src/main/res" "$WORK/R.kt" >/dev/null
echo "== 編譯整個專案（含樁）=="
"$KOTLINC" -nowarn -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/out" \
  $(find "$ROOT/app/src/main/java" -name '*.kt') "$TOOLS"/stubs/*.kt "$WORK/R.kt"
echo "編譯完成：$(find "$WORK/out" -name '*.class' | wc -l) 個 class"

# 測試替身（只給測試用，不會進 APK）：
#   shadowC：org.json（android.jar 裡是空殼，呼叫會丟 "Stub!"）、Log、Context、ApplicationInfo
#   shadowD：不開 socket、只記下回應的 NanoHTTPD（簽章與 stubs/nanohttpd.kt 相同）
mkdir -p "$WORK/shadowC_out" "$WORK/shadowD_out"
"$KOTLINC" -nowarn -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/shadowC_out" \
  "$SIM/shadowC/org_json/Json.kt" "$SIM/shadow/android_util/Log.kt" \
  "$SIM/shadow/android_content_pm/ApplicationInfo.kt" "$SIM/shadow/android_content/Context.kt"
"$KOTLINC" -nowarn -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/shadowD_out" \
  "$SIM/shadowD/NanoHTTPD.kt" "$SIM/shadow/android_util/Log.kt"

rc=0
LIBS_C="$COROUTINES_JAR:$ANDROID_JAR"                        # 編譯測試用
LIBS_R="$KOTLIN_STDLIB:$COROUTINES_JAR:$ANDROID_JAR"         # 執行測試用
# run_test <測試名稱> <替身目錄，沒有就給空字串>
run_test() {
  local t="$1" shadow="${2:+$2:}"
  echo "== 執行 $t =="
  mkdir -p "$WORK/$t"
  if ! "$KOTLINC" -nowarn -cp "${shadow}$WORK/out:$LIBS_C" -d "$WORK/$t" "$ROOT/verify/$t.kt"; then
    echo "（$t 編譯失敗）"; rc=1; return
  fi
  java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dproject.root="$ROOT" \
    -cp "$WORK/$t:${shadow}$WORK/out:$LIBS_R" "${t}Kt" 2>&1 | tail -25
  [ "${PIPESTATUS[0]}" -eq 0 ] || { echo "（$t 有失敗）"; rc=1; }
}
set +e
run_test AllTests ""
run_test CallRecTests ""
run_test FuzzTests ""
run_test LifecycleTests ""
run_test BackupTests "$WORK/shadowC_out"
run_test NamingTests "$WORK/shadowC_out"
run_test SecurityTests "$WORK/shadowD_out"
set -e
echo "== 結果：$([ $rc -eq 0 ] && echo 全部通過 || echo 有失敗) =="
exit $rc
