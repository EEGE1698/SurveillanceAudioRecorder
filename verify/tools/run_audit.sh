#!/bin/bash
# 靜態稽核（不執行任何 App 程式碼，所以不需要 Android 執行環境）：
#   ① Android 4.4（API 19）相容：以 -no-jdk 編譯（java.* 一律由 android.jar 解析，貼近 Gradle 實際綁定），
#      再逐一檢查編譯後位元碼裡每個「平台參照」（類別、方法、欄位、回傳型別）在 API 19 的 android.jar 裡是否存在。
#      這類錯誤到舊手機上才會變成 NoSuchMethodError／NoClassDefFoundError，編譯器抓不到。
#      沒有版本保護的參照必須列在 api19_baseline.txt（逐項寫明為什麼可以接受），清單以外的一律失敗。
#   ② 資源／Manifest／版面對照（resaudit.py）：XML 格式、資源參照、ListPreference 的 entries／values 成對、
#      Manifest 元件類別是否存在、findViewById 的 R.id 是否真的在版面裡。
#
# 需求：同 run_tests.sh，另加
#   ANDROID19_JAR   API 19 的 android.jar（Android SDK 的 platforms/android-19/android.jar）
# 可選：WORK=工作目錄（預設 mktemp）。
#
# 限制：只能發現「API 層級」與「資源參照」的問題；看不出行為對不對，也不能取代實機測試。
set -e
: "${KOTLINC:?請設定 KOTLINC}"; : "${ANDROID_JAR:?請設定 ANDROID_JAR}"
: "${COROUTINES_JAR:?請設定 COROUTINES_JAR}"; : "${ANDROID19_JAR:?請設定 ANDROID19_JAR（API 19 的 android.jar）}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOLS="$ROOT/verify/tools"
WORK="${WORK:-$(mktemp -d)}"
export JAVA_OPTS="${JAVA_OPTS:--Xmx3g -Xss8m}"
OUT="$WORK/out_nojdk"; rm -rf "$OUT"; mkdir -p "$OUT"
rc=0

python3 "$TOOLS/genR.py" "$ROOT/app/src/main/res" "$WORK/R.kt" >/dev/null
echo "== 編譯（-no-jdk）=="
"$KOTLINC" -nowarn -no-jdk -cp "$ANDROID_JAR:$COROUTINES_JAR" -d "$OUT" \
  $(find "$ROOT/app/src/main/java" -name '*.kt') "$TOOLS"/stubs/*.kt "$WORK/R.kt"
echo "編譯完成：$(find "$OUT" -name '*.class' | wc -l) 個 class"

echo "== ① API 19 相容 =="
python3 -I "$TOOLS/apiscan.py" "$OUT" "$ANDROID19_JAR" --all > "$WORK/api19.txt"
head -1 "$WORK/api19.txt"
python3 -I - "$WORK/api19.txt" "$TOOLS/api19_baseline.txt" <<'PY' || rc=1
import sys
found, grp, truncated = set(), None, False
for line in open(sys.argv[1], encoding='utf-8'):
    line = line.rstrip('\n')
    if line.startswith('      ← '):
        w = line[len('      ← '):]
        if w.startswith('[!] '):
            found.add(grp + ' ⇐ ' + w[4:])
        elif w.startswith('…'):
            truncated = True
    elif line and not line.startswith('掃描'):
        grp = ' '.join(line.split())
expected = set()
for line in open(sys.argv[2], encoding='utf-8'):
    line = line.strip()
    if line and not line.startswith('#'):
        expected.add(' '.join(line.split()))
new = sorted(found - expected)
gone = sorted(expected - found)
print('沒看到版本保護的參照：%d 項（已確認可接受：%d 項）' % (len(found), len(expected)))
for g in gone:
    print('  提醒：清單內的這項已不存在，可以從 api19_baseline.txt 刪掉：', g)
if truncated:
    print('  ✗ 輸出被截斷（不應該發生）')
if new or truncated:
    for n in new:
        print('  ✗ 新增且沒有版本保護：', n)
    print('  → 若是真的問題，加上 SDK_INT／Compat 保護；若已確認可接受，寫進 api19_baseline.txt 並註明理由。')
    sys.exit(1)
print('  ✓ 沒有新增的無保護參照')
PY

echo "== ② 資源／Manifest／版面 =="
python3 -I "$TOOLS/resaudit.py" || rc=1

echo "== 結果：$([ $rc -eq 0 ] && echo 全部通過 || echo 有問題) =="
exit $rc
