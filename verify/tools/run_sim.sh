#!/bin/bash
# 行為模擬：把「從沒在真機跑過」的兩段程式放到 JVM 上，以替身實際執行（不是只編譯）。
#   A. CallController（通話總指揮）：真的狀態機、執行緒與計時；替身是 Android 框架與錄音器
#      （verify/sim/shadow、verify/sim/harness）。36 個情境＋隨機操作壓力。
#   B. helper 全路徑：真的 HelperClient、CallCaptureService（安裝 jar、啟動子程序、死亡處理）、LaneRunner、
#      串流解析、PCM 轉換；替身是 Binder／Parcel／LocalSocket，以及假的 app_process（Python 腳本，
#      照 scrcpy-server 的參數與串流格式回應）（verify/sim/shadowB、harnessB、fakebin）。
#
# 需求：同 run_tests.sh；另外需要 Python 3、JDK 17 以上（Unix domain socket）、
#       能寫入 /data/local/tmp，並能建立 /data/app/…（B 用：helper 的 jar 安裝路徑是固定的，而且它只肯處理
#       /data/app 等目錄底下的 APK 路徑，所以假 APK 必須放在那裡；通常需要 root。沒有權限時 B 會印出 SKIP、結束碼 77，不算失敗）。
# 用法：run_sim.sh            （全部）
#       APP_OUT=已編好的class目錄 run_sim.sh     （沿用 run_tests.sh 編出的 $WORK/out，省一次編譯）
#
# 注意：這仍然不是真機。Binder／Parcel 是依真實行為寫的替身，sim/shadowB/android_os/Binder.kt 開頭列出了模擬了哪些行為。
set -e
: "${KOTLINC:?請設定 KOTLINC}"; : "${ANDROID_JAR:?請設定 ANDROID_JAR}"
: "${COROUTINES_JAR:?請設定 COROUTINES_JAR}"; : "${KOTLIN_STDLIB:?請設定 KOTLIN_STDLIB}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOLS="$ROOT/verify/tools"; SIM="$ROOT/verify/sim"
WORK="${WORK:-$(mktemp -d)}"
export JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xss8m}"
mkdir -p "$WORK"

if [ -z "$APP_OUT" ]; then
  APP_OUT="$WORK/out"; mkdir -p "$APP_OUT"
  python3 "$TOOLS/genR.py" "$ROOT/app/src/main/res" "$WORK/R.kt" >/dev/null
  echo "== 編譯整個專案（含樁）=="
  "$KOTLINC" -nowarn -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$APP_OUT" \
    $(find "$ROOT/app/src/main/java" -name '*.kt') "$TOOLS"/stubs/*.kt "$WORK/R.kt"
fi
JVM=(java -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8)
rc=0

echo "== 模擬 A：CallController =="
rm -rf "$WORK/shadow_out" "$WORK/harness_out"; mkdir -p "$WORK/shadow_out" "$WORK/harness_out"
"$KOTLINC" -nowarn -cp "$APP_OUT:$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/shadow_out" $(find "$SIM/shadow" -name '*.kt')
"$KOTLINC" -nowarn -cp "$WORK/shadow_out:$APP_OUT:$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/harness_out" $(find "$SIM/harness" -name '*.kt')
CPA="$WORK/harness_out:$WORK/shadow_out:$APP_OUT:$ANDROID_JAR:$KOTLIN_STDLIB:$COROUTINES_JAR"
"${JVM[@]}" -cp "$CPA" simrun.MainKt || rc=1                                   # 全部情境
"${JVM[@]}" -cp "$CPA" simrun.MainKt chaos1 chaos2 chaos3 chaos4 chaos5 chaos6 || rc=1   # 隨機操作壓力（每個約 45 秒）

echo "== 模擬 B：helper 全路徑 =="
rm -rf "$WORK/shadowB_out" "$WORK/harnessB_out"; mkdir -p "$WORK/shadowB_out" "$WORK/harnessB_out"
"$KOTLINC" -nowarn -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/shadowB_out" "$SIM"/shadowB/android_os/*.kt "$SIM"/shadowB/android_util/*.kt \
  "$SIM"/shadowB/android_content/*.kt "$SIM"/shadowB/android_content_pm/*.kt "$SIM"/shadowB/android_content_res/*.kt
# android.net 的替身要用 JDK 的 Unix socket API，android.jar 內的 java.nio 沒有，所以不放 android.jar（但要看得到 android.os 的替身）
"$KOTLINC" -nowarn -cp "$WORK/shadowB_out" -d "$WORK/shadowB_out" "$SIM"/shadowB/android_net/*.kt
"$KOTLINC" -nowarn -cp "$WORK/shadowB_out:$APP_OUT:$ANDROID_JAR:$COROUTINES_JAR" -d "$WORK/harnessB_out" "$SIM"/harnessB/*.kt
CPB="$WORK/harnessB_out:$WORK/shadowB_out:$APP_OUT:$ANDROID_JAR:$KOTLIN_STDLIB:$COROUTINES_JAR"
JARF="$ROOT/app/src/main/assets/scrcpy-server.jar"
export SIM_SOCKDIR="$(mktemp -d)"
export PATH="$SIM/fakebin:$PATH"
export SIM_EXPECT_SHA="$(sha256sum "$JARF" | cut -d' ' -f1)"
set +e
# umask 022（一般 Linux 預設）：helper 若沒有主動把 jar 收緊成只有擁有者可讀寫，檔案會是 0644，
# 「安裝後權限必須是 0600」的檢查才有鑑別力（用 077 的話，預設就已經是 0600，檢查形同虛設）
( umask 022; "${JVM[@]}" -Dwire.jar="$JARF" -cp "$CPB" wire.WireTestKt );          r1=$?
( umask 022; "${JVM[@]}" -Dwire.jar="$JARF" -cp "$CPB" wire.WireTestKt destroy );  r2=$?      # System.exit(0) 要單獨一個 JVM
( umask 022; "${JVM[@]}" -Dwire.jar="$JARF" -cp "$CPB" wire.WireTestKt destroy-shell ); r3=$?   # Shizuku 伺服端（shell uid）送的 destroy
( umask 022; "${JVM[@]}" -Dwire.jar="$JARF" -cp "$CPB" wire.WireTestKt destroy-root ); r4=$?     # root（與 helper 不同 uid）送的 destroy
set -e
rm -rf "$SIM_SOCKDIR"
[ $r1 -eq 77 ] && echo "（B 因為無法寫入 /data/local/tmp 而略過）" || { [ $r1 -ne 0 ] && rc=1; }
[ $r2 -ne 0 ] && [ $r2 -ne 77 ] && rc=1
[ $r3 -ne 0 ] && [ $r3 -ne 77 ] && rc=1
[ $r4 -ne 0 ] && [ $r4 -ne 77 ] && rc=1
echo "== 結果：$([ $rc -eq 0 ] && echo 全部通過 || echo 有失敗) =="
exit $rc
