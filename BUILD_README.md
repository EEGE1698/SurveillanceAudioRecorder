# SurveillanceAudioRecorder — 純錄音監控 App

一個「監視器」概念的**純錄音**（無影像）Android App。功能：背景長時間錄音、
分段斷點、可調壓縮品質、突然中斷保護、即時串流回播、WiFi 雲端備份、Bookmark 重點擷取。

---

## 為什麼這個 ZIP 裡沒有 .apk？

產生 APK 需要 **Android SDK**、**Android Gradle Plugin**、以及 **AndroidX / Material**
等函式庫，這些全部只在 Google 的伺服器（`dl.google.com`、`maven.google.com`）與
Maven Central 上。本專案的打包環境把對外網路限制在 GitHub / npm / PyPI 等少數幾個
網域，**無法連到上述任何一個 Android 建置來源**，因此沒辦法在該環境裡編譯出 APK。

好消息是：**所有程式碼已修正並通過一致性檢查，拿到有 SDK 的機器上可直接編譯。**
下面兩種方式擇一即可產出 APK。

---

## 方式 A：本機用 Android Studio（最簡單）

1. 安裝 [Android Studio](https://developer.android.com/studio)（會自動附帶 SDK）。
2. `File → Open`，選擇解壓後的 `SurveillanceAudioRecorder` 資料夾。
3. 等待 Gradle Sync 完成（第一次會自動下載相依套件）。
4. 選單 `Build → Build Bundle(s) / APK(s) → Build APK(s)`。
5. 完成後點通知的 `locate`，即可拿到
   `app/build/outputs/apk/debug/app-debug.apk`。

## 方式 B：命令列（已附 Gradle Wrapper）

需求：已安裝 JDK 17+ 與 Android SDK，並設定環境變數。

```bash
# 1) 指定 SDK 路徑（擇一）
export ANDROID_HOME=$HOME/Android/Sdk        # Linux/macOS
# 或在專案根目錄建立 local.properties：
echo "sdk.dir=/絕對路徑/到/Android/Sdk" > local.properties

# 2) 建置 Debug APK
./gradlew assembleDebug

# 產物：app/build/outputs/apk/debug/app-debug.apk
```

若要可安裝分享的 Release 版（需自備簽章）：

```bash
./gradlew assembleRelease
# 未簽章產物在 app/build/outputs/apk/release/app-release-unsigned.apk
# 用 apksigner 簽章後才能安裝
```

---

## 安裝到手機

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
或把 APK 傳到手機，開啟「安裝未知來源」後點擊安裝。

---

## 首次使用設定（對應你的需求）

| 你的需求 | 在 App 裡的位置 |
|---|---|
| 只錄音、無影像 | 預設即是，全程只用麥克風 |
| 可回播 | 「錄音紀錄列表」→ 每筆的「播放」；或即時串流 `http://手機IP:<埠>/live.aac?token=<token>` |
| 調整壓縮品質 | 進階設定 → **位元率**（16k~256k）、採樣率、單聲道 |
| 分段斷點大小 | 進階設定 → **分段時長**（1/5/10/15/30/60 分鐘） |
| 突然中斷保護 | 內建：來電、低電量、App 被滑掉、服務被系統回收，皆會把當前分段安全落地 |
| 儲存位置 | 進階設定 → **錄音存放位置**（音樂資料夾／自訂資料夾／App 私有）|
| WiFi 雲端備份 | 進階設定 → 開啟「WiFi 雲端備份」+ 點「**選擇備份資料夾**」 |

### 雲端備份怎麼運作（免 API 金鑰）

不再依賴 Firebase。改用 Android 的 **Storage Access Framework**：你在「選擇備份資料夾」
時，可挑 **Google Drive / OneDrive / Dropbox / 本機任何資料夾**（只要該 App 支援 SAF）。
之後只要連上 **WiFi**，`WorkManager` 會自動把新錄音複製過去（`UNMETERED` 條件，行動網路不會傳）。

> 暫存檔在「發布 + 備份」兩階段都完成後才會刪除（見第十三輪的生命週期帳本）。
> 「暫存區上限 / 暫存區自動刪除天數」只作用於 App 私有暫存區；
> 你選定位置（音樂／自訂資料夾）的錄音由你自行管理，本程式不會自動刪除。

---

## 這次修正了哪些 Bug（相對上一版）

### 建置阻斷（會導致無法產生 APK）
1. **缺少 Launcher 圖示** → 補上完整 adaptive icon（API 26+）＋各密度 PNG（API 24/25）。
2. **無效的 `google-services.json` 佔位檔** → 移除 Firebase 依賴，改用 SAF 備份，連帶移除此檔。
3. **沒有 Gradle Wrapper** → 補上 `gradlew` / `gradlew.bat` / wrapper jar。

### 執行期真實 Bug
4. **Mutex 自我死結**：`start()` 與 `rotateEncoder()` 各自 `withLock`，但 Kotlin `Mutex`
   不可重入 → 第一個 encoder 啟動就會卡死。改為 `rotateEncoderInternal()`，由呼叫端統一持鎖。
5. **PTS 雙重扣除**：錄音端與 encoder 端都在扣基準時間，Bookmark 軌兩個時間軸混用會造成
   回放時間錯亂。改為每個 encoder 各自維護「起始樣本數」，餵入乾淨的相對 PTS。
6. **`stop()` 的 `runBlocking` 卡主執行緒**：從 UI 呼叫會 ANR。改為非阻塞，`join` 在 IO 協程完成。
7. **`cleanup()` 被重複呼叫**：`stop()` 與協程 `finally` 都會呼叫，`scope.cancel()` 跑兩次。
   以 `AtomicBoolean` 保證只清一次。
8. **CircularPcmBuffer 殘留 `copyOfRange()`**：號稱零拷貝卻仍配置臨時陣列。改為 `dumpTo()`
   以 `(buffer, offset, length, pts)` 回呼，真正零配置；並補上執行緒鎖，避免 dump 時被覆寫。
9. **缺 `BLUETOOTH_SCAN` 權限**：Android 12+ 列舉藍牙輸入裝置需要，已補上（`neverForLocation`）。
10. **`InterruptReceiver` 動作字串對不上**：manifest 用 `PHONE_STATE`，程式用 `TelephonyManager`
    常數，且 `onStartCommand` 沒有處理 `ACTION_INTERRUPT` 分支 → 中斷指令被忽略。兩處都修好。
11. **`Uri.fromFile()` 播放會拋 `FileUriExposedException`**：改用已註冊的 `FileProvider`。
12. **`onTaskRemoved` / 安全的 receiver 反註冊**：App 被滑掉時確保錄音落地；反註冊加 try/catch。

---

## 第二輪修正（本次）

### 致命：AAC 編碼器停止時無限迴圈
`drainOutput()` 在 `endOfStream=true` 時遇到 `INFO_TRY_AGAIN_LATER` 會無條件 `continue`。
若 EOS 旗標始終未到達（codec 異常，或 `stop()` 裡 `dequeueInputBuffer` 回傳 -1 導致
EOS 根本沒入列），迴圈會以 100ms 為週期**永遠空轉**，停止錄音時執行緒直接卡死。
→ 加入 EOS 等待上限（10 × 100ms = 1 秒）逾時即返回；`stop()` 送不出 EOS 時
改走「只排空現有輸出」路徑，不進入等待。

### 致命：編碼器單次寫入上限造成資料遺失
`encode()` 只塞一個 input buffer（上限 16KB）就 `queueInputBuffer`，超出部分丟棄。
Bookmark 一次傾倒 3 分鐘 PCM（15–35MB）時，實際只會編到開頭約 0.1 秒。
→ 改為 `while (bytesWritten < length)` 分段寫入迴圈，每批依已寫入 sample 數推算 PTS。
（此項與 `CircularPcmBuffer.dumpTo()` 的快照化**必須成對套用**。）

### 致命：Android 14 前台服務型別
`targetSdk 34` 下以明確型別呼叫 `startForeground(id, notification,
FOREGROUND_SERVICE_TYPE_MICROPHONE)`，避免 `MissingForegroundServiceTypeException`。
→ 抽出 `enterForeground()`，API 29+ 走三參數多載，以下走兩參數。

### 致命：startRecording 提早 return 導致服務啟動逾時
原本 `val dir = getExternalFilesDir(...) ?: return` 排在 `startForeground()` **之前**，
目錄取得失敗時會在未進入前台的狀態下 return，觸發
`ForegroundServiceDidNotStartInTimeException`；且 `isRecording` 已被設為 true、
WakeLock 已 acquire，兩者都沒還原 → 服務永久無法再啟動、且持續耗電。
→ `enterForeground()` 移到最前面，所有失敗路徑都會還原 `isRecording`、
釋放前台狀態並 `stopSelf()`。

### 致命：藍牙 SCO 在初始化階段切換失效
`switchRoute()` 開頭 `if (audioRecord == null) return`，但 Service 啟動時正是
傳 `null` 呼叫（AudioRecord 尚未建立）→ `currentSource` 從未被設定、SCO 從未啟動，
使用者選的藍牙來源被**完全忽略**。
→ 拆成兩層：AudioManager 層級的通訊裝置／SCO 設定不需要 AudioRecord，一律執行；
`preferredDevice` 綁定才做 null 檢查。並加上 SCO 啟用失敗時自動降級。

### Bookmark 觸發造成 ANR
`triggerBookmark()` 原為同步函式，而呼叫鏈是
`MainActivity → startService → Service.onStartCommand`（**主執行緒**）。
修好分段寫入後，pre-roll 傾倒會跑上千次編碼迭代，等於在 UI 執行緒上跑數百毫秒到數秒。
→ 改為 `triggerBookmark(onResult: (File?) -> Unit)`，重活全部進背景協程，
完成後以廣播回報；Service／MainActivity 呼叫端同步調整（新增 `bookmark_failed` 狀態）。

### MediaCodec 跨執行緒競態
錄音迴圈的 `encode()` 與 `pause()`／rotate 的 `stop()` 可能同時操作同一顆 MediaCodec
（`MediaCodec` 非 thread-safe）→ `IllegalStateException` 或原生層 crash。
→ 每個 `AacAudioEncoder` 加入 `codecLock`，`encode()`/`stop()`/`start()` 互斥。
鎖順序固定為 `rotateMutex → codecLock`，錄音迴圈 encode 時不持有 rotateMutex，無死結。

### CircularPcmBuffer 鎖定過久造成錄音丟幀
`dumpTo()` 原本在 `synchronized` 區塊內直接編碼，會卡住錄音執行緒的 `write()`
數百毫秒，造成 AudioRecord native 層 overrun（**不會出現在 App log**，極難排查）。
→ 鎖內只做 `arraycopy` 快照後立即釋放，編碼在鎖外進行。

### 其他
- `ChunkedAudioRecorder` 的 `package` 宣告與所在目錄不符（`...audio` vs `...audio.recorder`），
  會導致 `AudioRecorderService` 的 import 找不到符號、**整個專案編譯失敗**。已修正。
- `CoroutineScope` 改為每次 `start()` 重建，避免上一輪 `cancel()` 後無法重啟。
- 跨協程存取的欄位補上 `@Volatile`，保證記憶體可見性。
- ADTS header 與輸出 chunk 改用重用陣列，降低每幀 GC 配置。
- 清除死碼（`dumpTo` 未使用參數、`bookmarkJob` 殘留參考、未使用的 import）。

---

## 第三輪修正（本次）

### 系統廣播被 RECEIVER_NOT_EXPORTED 擋掉（本輪最嚴重）
`AudioRecorderService` 把耳機拔插 (`ACTION_HEADSET_PLUG`) 與藍牙 SCO 狀態
(`ACTION_SCO_AUDIO_STATE_UPDATED`) 和 App 內部動作註冊在同一個 filter，並整批以
`RECEIVER_NOT_EXPORTED` 註冊。系統廣播來自 system UID，會被此旗標直接擋下——
**`autoFallback()` 永遠不會被觸發**，藍牙斷線後錄音靜音卻無任何降級。
→ 拆成兩個 filter：系統廣播以 `RECEIVER_EXPORTED` 註冊，App 內部廣播維持
`RECEIVER_NOT_EXPORTED`；並加上 `receiverRegistered` 旗標避免重複反註冊。

### 暫停期間時間軸仍推進 → 恢復後 PTS 跳躍
`totalSamples` 在暫停時仍持續累加，恢復後 bookmark 軌的 PTS 會憑空跳過整段暫停時間。
→ 暫停時直接 `continue`：不編碼、不寫環狀緩衝、不推進 `totalSamples`。
（語意上也更正確——按暫停就是不要錄這段。）

### 讀取錯誤裸 continue → CPU 滿載
`ERROR_INVALID_OPERATION` / `ERROR_BAD_VALUE` 分支只記 log 就 `continue`，
硬體持續回錯時會變成無延遲熱迴圈，CPU 100% 並使裝置過熱。
→ 加入 50ms 退避與連續 50 次上限，超過則廣播錯誤並停止。

### 上傳政策 KEEP 導致手動同步失效
`ExistingWorkPolicy.KEEP` 在同名工作「尚未結束」時會靜默跳過新請求。
若上次上傳卡在 ENQUEUED（等不到 WiFi）或重試狀態，使用者按「手動同步」不會有任何作用。
→ 改為 `REPLACE`，取消舊工作並排入新的，確保手動同步一定生效。

### PipedInputStream 預設 1024 bytes
遠小於 AAC 幀突發量，讀端稍慢就會讓寫入端頻繁阻塞。
→ 明確指定 256KB；Channel 容量 100 → 512；並補上 `flush()` 與斷線清理。

### 開機自動啟動可能被系統拒絕
`BOOT_COMPLETED` 本身雖是 Android 12 背景啟動 FGS 的豁免情境，但 Android 14 對
**麥克風型別** FGS 另有 while-in-use 限制，背景啟動會被拒。
→ 包 try/catch，失敗時改發通知請使用者手動開啟，而非開機瞬間閃退。

### FileProvider 後備路徑未涵蓋
`StorageManager` 在外部儲存不可用時會退回 `filesDir/recordings`，
但 `file_paths.xml` 只宣告了 `external-files-path`，此時
`FileProvider.getUriForFile()` 會拋 `IllegalArgumentException` 閃退。
→ 補上 `files-path` 與 external-files 根目錄涵蓋。

### 中斷指令改用廣播
`InterruptReceiver` 原以 `startService()` 通知服務。雖已有 try/catch 不致崩潰，
但未錄音時仍會拋例外。改用 `sendBroadcast(setPackage(自身))`，無背景啟動限制。

### 其他
- `WiFiMonitor`：移除 `isWifiEnabled` 後備分支（minSdk 24 > M，本就是死碼），
  並加上 `NET_CAPABILITY_VALIDATED` 排除「連上 AP 但無法連外」的公共熱點。
- `MainActivity.getLocalIpAddress()`：原本回傳第一個非 loopback IPv4，
  同時開行動網路或 VPN 時極易抓到 rmnet/tun0，顯示的串流網址在區網連不上。
  → 改為優先 wlan/ap/eth 介面 → 其次 site-local 私有位址 → 最後才退回。

---

## 第四輪修正（本次）

### Android 12+ 藍牙斷線降級失效（本輪最重要）
`AudioRouteManager` 在 API 31+ 改用 `setCommunicationDevice()` 綁定藍牙，
但服務仍只監聽舊版 `ACTION_SCO_AUDIO_STATE_UPDATED` 廣播——該廣播只由
legacy `startBluetoothSco()` 路徑發出，新 API 不會觸發，
導致 **Android 12 以上關閉藍牙耳機時 `autoFallback()` 完全不會執行**，
錄音卡在無效路由或整段靜音。
→ `AudioRouteManager` 自行註冊兩層監聽：
  1. `AudioDeviceCallback`（API 23+）：輸入裝置移除時觸發，同時涵蓋藍牙與有線，是最通用的一層。
  2. `OnCommunicationDeviceChangedListener`（API 31+）：補上 `setCommunicationDevice` 專屬的狀態變化。
  由 Service 以 `audioRecordProvider` 提供當前 AudioRecord，並在 start/stop 時對應
  `startMonitoring()` / `stopMonitoring()`。

### WakeLock 逾時後未續期 → 長時間錄音停擺
`acquire(10 小時)` 為硬性逾時，到期系統會自動釋放；heartbeat 只記錄 `isHeld` 卻不處理。
超過 10 小時的連續監控會在 WakeLock 釋放後隨 CPU 休眠而中斷。
→ heartbeat（每分鐘）檢查 `isHeld`，已釋放且仍在錄音時重新 `acquire()`。

### ACTION_SWITCH_ROUTE 陣列越界崩潰
`onStartCommand` 內 `values()[ordinal]` 沒有邊界檢查（上一輪只修了 `startRecording`），
未帶 extra 或帶入非法值會拋 `ArrayIndexOutOfBoundsException` 使服務閃退。
→ 改為 `if (ordinal in sources.indices)`。

### 保留政策在主執行緒做磁碟 I/O
`runRetentionPolicy()` 會遍歷目錄、讀取每個檔案的 `length()`/`lastModified()` 並刪除。
檔案數多時在 `onStartCommand`（主執行緒）同步執行會延遲前台服務啟動。
→ 移入 `Dispatchers.IO` 協程。

### 手動同步會上傳「正在寫入中」的錄音檔
`syncAll()` / `syncAllPending()` 列出所有 `.aac`，其中包含編碼器當下正在寫入、
ADTS 尚未閉合的分段，上傳後會在雲端留下損毀備份。
→ `ChunkedAudioRecorder` 透過 `SettingsManager.activeRecordingPaths` 即時登記
  「正在寫入」的檔案（常規分段 + Bookmark），UI 同步與播放時一律排除。
  採精確登記而非「丟掉最新一個」的推測法，暫停／Bookmark 等情境也不會誤判。

### Receiver 註冊結構重整
（註：原先「同一實例註冊兩次需反註冊兩次」的說法與框架行為不符——
`LoadedApk` 對同一 receiver 實例會重用同一個 dispatcher，
`unregisterReceiver()` 一次即會移除該 dispatcher 下的所有 filter，
再呼叫第二次只會拋 `IllegalArgumentException`。）
不過為了讓註冊與反註冊在程式碼層面嚴格一對一、不依賴框架內部行為，
已改為 **兩個獨立的 receiver 實例**：`systemReceiver`（RECEIVER_EXPORTED）
與 `appReceiver`（RECEIVER_NOT_EXPORTED），各自註冊一次、反註冊一次。

---

## 第五輪：實際編譯驗證 + 完整除錯

這一輪不是依清單修正，而是**真的把整個專案編譯了一次**。

作法：Kotlin 編譯器（1.9.20）與 Android API 34 的 `android.jar` 都能從 GitHub 取得
（在此環境的網路允許清單內），再為 AndroidX / Material / WorkManager / coroutines /
NanoHTTPD 撰寫型別精確的 stub，並從實際 `res/` 產生 `R` 類別，即可對真實原始碼
做完整型別檢查。**結果：抓到 3 個前四輪全部漏掉的編譯錯誤。**

### 編譯錯誤（專案根本無法建置）

1. **`MainActivity.kt` 與 `RecordHistoryActivity.kt` 缺少
   `import com.surveillance.audio.upload.AudioUploadWorker`**
   兩支檔案都直接使用 `AudioUploadWorker.enqueue(...)`，但它位於子套件 `.upload`，
   沒有 import 就是 unresolved reference。
   **這個錯誤從最初上傳的版本就存在，貫穿前四輪都沒被發現**——
   因為括號平衡、package 對應、資源引用等靜態檢查都驗不到跨套件符號解析。

2. **`AacAudioEncoder.stop()` 的 `synchronized` 泛型推導失敗**
   `synchronized(codecLock) { ... }` 是泛型函式，其型別由 lambda 最後一個運算式推導。
   該位置是 `if (codec != null) { ... }` 且沒有 `else`，Kotlin 要求作為運算式的 `if`
   必須有 else，因此編譯失敗。
   → 抽出回傳 `Unit` 的 `stopLocked()`，由 `synchronized(codecLock) { stopLocked() }` 委派。

### 執行期邏輯問題（編譯器抓不到，靠人工追蹤狀態機發現）

3. **致命錯誤後 Service 狀態永久失步（最嚴重）**
   錄音器重試 5 次仍失敗時會 `broadcastError` 並自行終止，但 Service 收到
   `FATAL_ERROR` 只有轉發給 UI，本身完全不收攤：`isRecording` 停在 `true`、
   WakeLock 持續持有、前台通知不消失、心跳無限迴圈、串流伺服器不關。
   使用者再按「開始錄音」會被 `if (isRecording.getAndSet(true)) return` 擋掉，
   **等同整個 App 卡死，只能強制停止**。
   → `FATAL_ERROR` 分支改為呼叫 `stopRecording()` 完整收攤。

4. **`START_STICKY` 以 null intent 重啟時服務空掛背景**
   系統重啟服務時 `intent` 為 null，`when` 沒有任何分支命中，服務既未進前台
   也沒在錄音，就這樣掛著。→ 明確處理 null intent，未在錄音則 `stopSelf()`。

5. **UI 主執行緒磁碟 I/O**
   `MainActivity.updateStorageInfo()`（onCreate/onResume 都會呼叫）與
   `RecordHistoryActivity.loadRecordings()` 都在主執行緒做 `listFiles()` 與
   逐檔 `length()`；檔案累積到數百個時會造成畫面卡頓。→ 移到背景執行緒，
   完成後 `runOnUiThread` 更新，並加上 `isFinishing/isDestroyed` 防護。

6. **`pause()` 與 rotate 競逐鎖會產生殘留空檔**
   兩者都要 `rotateMutex`。若 pause 先取得鎖關閉 encoder，接著 rotate 才進入，
   會再開一個檔案；該檔在整個暫停期間沒有任何資料，卻仍被排入上傳。
   → `rotateEncoderInternal()` 取得鎖後重新確認 `isRunning` 與 `isPaused`。

7. **狀態廣播為隱式廣播** → `broadcastStatus()` 加上 `setPackage(packageName)`。

### 驗證方法（可自行複現）
```bash
# 取得工具（皆來自 GitHub）
curl -L -o kotlin.zip https://github.com/JetBrains/kotlin/releases/download/v1.9.20/kotlin-compiler-1.9.20.zip
curl -L -o android.jar https://raw.githubusercontent.com/Sable/android-platforms/master/android-34/android.jar
```
最終結果：**17 個原始檔、零錯誤、零警告，產出 71 個 class 檔。**
另已交叉驗證：資源引用、Manifest 類別、權限宣告、preferences key
與 SettingsManager 預設值 —— 全部一致。

---

## 第六輪修正（本次）

### 資料遺失類

**`StorageManager` 清理時未排除正在寫入的檔案**
`cleanupOldRecordings()` / `cleanupByStorageLimit()` 直接列舉所有 `.aac` 並刪除。
保留政策是在錄音啟動時以背景協程執行，與錄音器啟動並行，存在競爭窗口。
→ 新增 `deletableFiles()`，所有刪除路徑一律排除 `activeRecordingPaths`。

**`activeRecordingPaths` 在強制關閉後殘留（影響最大）**
此集合語意是「此刻有活的 encoder 正在寫入」。App 被強殺時不會執行 cleanup，
路徑會殘留在 SharedPreferences，導致那些檔案之後**永遠**被手動同步與播放跳過，
使用者不會收到任何提示——是靜默漏傳。
→ `SurveillanceApp.onCreate()` 呼叫 `reconcileStaleActiveFiles()`：
新程序啟動時必定沒有活的 encoder，直接清空即為正確語意。
被中斷的 ADTS 檔仍可播放至截斷處。

### 崩潰類

**`AudioRecord.getMinBufferSize()` 未檢查負回傳值**
裝置不支援該取樣率／聲道組合時會回傳 `ERROR(-1)` 或 `ERROR_BAD_VALUE(-2)`，
接著 `ByteArray(minBufferSize * 2)` 直接拋 `NegativeArraySizeException`。
→ 抽出 `requireMinBufferSize()` 統一檢查，失敗時丟出可讀訊息
（提示使用者調整採樣率），由既有的 fatal 廣播路徑呈現。

**MediaCodec 輸出緩衝區未定位**
`getOutputBuffer()` 回傳的 ByteBuffer，其 position 不保證為 0。
直接 `get()` 在部分廠商實作上會讀到錯誤位置或拋 `BufferUnderflowException`。
→ 讀取前明確設定 `position(bufferInfo.offset)` 與 `limit(offset + size)`。

### 安全性

**串流端點無任何存取控制**
服務綁定所有介面，且原本帶 `Access-Control-Allow-Origin: *`，
同一 WiFi 下任何裝置／網頁都能收聽 `/live.aac`。錄音屬高度敏感資料。
→ 三層處理：
  1. 預設**關閉**串流，需在設定明確啟用
  2. 每次啟動產生隨機 128-bit token，網址需帶 `?token=<token>`，
     以常數時間比較避免時間差推測
  3. 連線數上限 4，並移除 CORS 萬用字元
UI 會顯示含 token 的完整網址。
仍須注意：HTTP 明文傳輸，token 與音訊在區網內可被監聽，請勿在公共 WiFi 使用。

### 資料完整性

**上傳中途被取消會留下不完整的備份**
第三輪把 `ExistingWorkPolicy` 改為 `REPLACE` 是為了修「手動同步被靜默忽略」，
代價是會取消進行中的同名上傳。
→ 改為「暫存檔 → 驗證長度 → 原子替換」：先寫 `<name>.part`，
複製完成後比對長度，確認無誤才刪舊檔並更名。
如此中途取消或斷線只會留下 `.part` 殘檔（下次執行時清除），
**永遠不會出現檔名正確但內容不完整的假成功備份**。
同時加上「正在錄製中的檔案一律 retry 不上傳」的防線。

### 驗證
NanoHTTPD 的 API（`IHTTPSession.getParameters()`、`Status.UNAUTHORIZED`、
`Status.SERVICE_UNAVAILABLE`）皆已直接比對 GitHub 上 2.3.1 tag 的原始碼確認存在，
非憑記憶。最終編譯：**17 個原始檔、零錯誤、零警告、72 個 class。**

---

## 第七輪修正（本次）

### Bookmark pre-roll 與即時軌之間會遺失數秒音訊（本輪最嚴重）
原本流程是：快照 → 編碼 pre-roll → 設定 `bookmarkStartSamples` 與啟用即時軌。
但編碼 3 分鐘 pre-roll（15–33MB）在硬體編碼器上約需 1–4 秒，
**這段期間的音訊既不在快照裡、也還沒被即時軌接手，直接消失**。
對「標記重點時刻」這個功能而言，剛好丟掉的就是使用者按下按鈕當下那幾秒。
→ 三段式修正：
1. `CircularPcmBuffer` 新增單調寫入計數，快照時一併回傳標記
2. 多輪追趕：每輪把「標記之後新寫入的資料」編掉，落差每輪大幅收斂
   （3 分鐘 → 數秒 → 數十毫秒 → 可忽略）
3. 原子交接：落差小於 16KB 後，在緩衝區鎖內同時完成「取出最後一段」與
   「啟用即時軌」，確保兩者之間錄音迴圈無法插入新資料
同時把 `totalSamples += samplesInRead` 移進緩衝區鎖內，
讓標記與樣本計數原子對齊，不會錯位。

### rotate 時過早把舊檔標記為可用
`publishActiveFiles()` 排在 `oldEncoder.stop()` **之前**，
於是 MediaCodec 還在寫尾端資料時，UI 就認定該檔可播放／可上傳。
→ 調換順序：先停 encoder（檔案 flush 並關閉）才更新活動清單。

### START_STICKY 重啟後無法自癒
系統殺掉服務再重建時 `intent` 為 null，原邏輯直接 `stopSelf()`，永遠不會恢復。
→ 以 SharedPreferences 持久化錄音狀態，重啟時嘗試自動恢復；
Android 14 對麥克風型前台服務有 while-in-use 限制、背景恢復可能被拒，
故失敗時改發通知提醒使用者，而非靜默失效。

### 來電偵測改為動態註冊
靜態 Manifest receiver 接收 `PHONE_STATE` 在新版 Android 上的可靠性
隨版本與廠商而異。→ 改由服務執行中動態註冊
`TelephonyCallback`（API 31+）／`PhoneStateListener`（以下），行為明確。
Manifest 移除靜態 `<action PHONE_STATE>`，`InterruptReceiver` 只保留低電量，
並收緊為 `exported="false"`。

### 其他
- **EOS 送不出導致檔尾截斷**：改為以較長逾時嘗試 5 次，中間穿插排空輸出。
- **上傳永久性錯誤無限重試**：`SecurityException`（SAF 授權被撤銷）與
  `IllegalArgumentException` 改回傳 `failure()`，不再反覆喚醒裝置耗電。
- **AudioRecord 釋放**：抽出 `safeReleaseAudioRecord()`，先確認
  `recordingState` 才 stop，並保證參考被清空。
- **串流 port 8080 被佔用**：改為依序嘗試 8080/8081/8090，全被佔用則由系統指派，
  實際埠透過設定回傳給 UI 顯示。
- **ClientStreamer 雙重關閉競態**：`closed` 改為 `AtomicBoolean`。
- **通知加上 `FOREGROUND_SERVICE_IMMEDIATE`**（API 31+ 立即顯示）。
- **WakeLock 逾時 10 小時 → 15 分鐘**（心跳每分鐘續約，縮小異常時的耗電窗口）。
- **權限依系統版本分組**、移除已無作用的 `requestLegacyExternalStorage`。

### 經查證後「未修正」的項目
- **AudioRecord 路由綁定競態**：`initAudioRecord()` 本來就會呼叫
  `applyPreferredDevice()`，且來源取自 `routeManager.getCurrentSource()`
  （`switchRoute(null, …)` 已先設好），`ERROR_DEAD_OBJECT` 重建亦走同一路徑。
  診斷不成立。
- **原始碼編碼損毀**：實測 31 個檔案皆為合法 UTF-8、14 個 XML 格式合法、
  中文字串完全可讀。該報告看到的應是傳遞過程中損毀的副本。
- **`stopLocked()` codec 競態**：所有 codec 操作（`start`/`encode`/`stop`）
  皆在同一把 `codecLock` 內，不存在並發存取。
- **`dumpTo` 在鎖內配置大陣列**：僅在觸發 Bookmark 時發生一次，
  鎖內只做 arraycopy（毫秒級）。改為預先配置會使記憶體占用翻倍，得不償失。
- **靜音偵測／客戶端逾時／flush 批次**：屬功能需求而非缺陷；
  其中建議的逾時邏輯每次 broadcast 都會更新活動時間，實際上永遠不會逾時。

最終編譯：**17 個原始檔、零錯誤、零警告、79 個 class。**

---

## 第八輪修正（本次）

### 客戶端卡住偵測：量測對象的修正
被建議的作法是在 `broadcast()` 內更新每個客戶端的 `lastActive`，
但 `broadcast()` 是伺服器主動推送，不論對方有沒有在收都會執行，
`lastActive` 永遠是「剛剛」——**該邏輯寫出來永遠不會逾時**。

真正要偵測的失效情境是**半開連線**（WiFi 斷線但無 FIN/RST）：
pipe 填滿 256KB 後 `outputStream.write()` 會無限期阻塞且不拋例外，
該客戶端持續佔用 MAX_CLIENTS 名額，四個死連線就能讓正常使用者連不進來。

→ 改為量測「是否有一筆寫入卡著沒返回」：
寫入前記錄 `writeStartedAt`，返回後歸零；看門狗每 5 秒檢查，
只在 `writeStartedAt != 0` 且超過 15 秒時判定失效。
如此**閒置期間（例如暫停錄音沒有幀）不會誤判**。

另一個關鍵：`withTimeout` 無法中斷阻塞中的 IO，協程取消不會打斷 `write()`。
因此看門狗必須直接 `close()` 該串流，讓阻塞中的 `write()` 拋出例外，
寫入協程才會真正退出。

### 客戶端共用 CoroutineScope
改為所有 ClientStreamer 共用 `clientScope`，個別取消靠各自的 Job，
`shutdown()` 可一次收掉全部。

### Bookmark 啟用與並行 stop 的競態
`handoffSince` 的 callback 設定狀態時未防護並行的 `stop()`／`cleanup()`，
可能造成 encoder 被啟用後永遠不會停止、檔案卡在「錄製中」清單。
→ 在鎖內重新確認 `isRunning`，未在錄音就不啟用並自行收尾。

**未採用建議的修法**：該建議是把快照與編碼整段包進 `rotateMutex`，
這會重新引入第三輪修掉的問題——編碼 pre-roll 可能耗時數秒，
持鎖那麼久會卡住 `pause()` 與分段輪替。需要保護的只有「啟用」那一瞬間。

### 上傳：重試上限與空間不足處理
以 `runAttemptCount` 設 8 次上限，避免持續性失敗無限喚醒裝置。
複製區塊補上 `IOException` 捕捉與診斷訊息。

**未採用 StatFs 預檢**：備份目標是 SAF 樹狀 URI，可能是 Google Drive／
OneDrive 等雲端供應者，其 `uri.path`（形如 `/tree/primary%3ADownload`）
並非真實檔案系統路徑，`StatFs` 會直接拋例外——建議的程式碼在 catch 中
回傳 `true`，等於預檢完全沒作用卻給人已檢查的錯覺。
實際保護來自既有的「長度驗證 + 原子替換」：空間不足造成的截斷寫入
會在長度比對時被攔下，暫存檔刪除後重試，正式檔名永遠不會被污染。

### 經實測後未採用的項目
- **`return@repeat` 會丟失後續資料**：實測 `repeat(5) { if(i==1) return@repeat }`
  走訪結果為 `[0,2,3,4]`——`return@repeat` 等同 `continue` 而非 `break`，
  後續迭代照常執行；且最終 `handoffSince` 本來就會收走所有剩餘資料。
- **`chunkScratch` 頻繁重新分配**：實測 10 萬幀（含 256kbps 立體聲情境）
  重新配置次數為 **0**。AAC 輸出幀約 300–1500 bytes，
  而 `INITIAL_SCRATCH_SIZE` 為 8192，有 5–27 倍餘裕。
  另註：建議的計算式以「20ms PCM 位元組數」推算，但 `chunkScratch` 存放的是
  **編碼後的 AAC 輸出**而非 PCM 輸入，單位對不上。

最終編譯：**17 個原始檔、零錯誤、零警告、77 個 class。**

---

## Android 4.4（KitKat / API 19）支援

`minSdk` 已從 24 降到 **19**。這是跨五個大版本的降級，以下是完整的取捨說明。

### 驗證方法
從 GitHub 取得 **API 19 的 `android.jar`**，用它編譯整個專案，
讓編譯器把所有「高於 API 19 的引用」全部列出來（初測 143 處），
再逐一分類為「編譯期常數（安全）」「已有版本守衛（安全）」「未受保護（必修）」。
最後以腳本稽核每個高版本呼叫往上 40 行內是否存在 `SDK_INT` 判斷。

其中「編譯期常數安全」這點有實測佐證：反組譯確認
`MediaFormat.MIMETYPE_AUDIO_AAC` 等常數已被 **inline 進 class 檔**
（class 檔內直接出現字面值 `audio/mp4a-latm`，且無欄位參考），
執行期不會查詢，因此在 4.4 上不會拋 NoSuchFieldError。

### ✅ 完整保留的功能
錄音、分段斷點、壓縮品質調整、突然中斷保護、回播、Bookmark（前 3 分 + 後 7 分）、
區網即時串流、儲存空間管理、開機自啟。

**關鍵相容處理：MediaCodec 緩衝區 API**
`getInputBuffer(int)` / `getOutputBuffer(int)` 是 **API 21** 才有的。
4.4 必須改用 `getInputBuffers()` / `getOutputBuffers()` 取得整個陣列，
並在收到 `INFO_OUTPUT_BUFFERS_CHANGED` 時重新取得輸出陣列
（否則後續會拿到失效參考）。已實作雙路徑，**AAC 硬體編碼在 4.4 上完整可用**。

### ⚠️ 降級但仍可用的功能

| 功能 | Android 5.0+ | Android 4.4 |
|---|---|---|
| 雲端備份 | SAF 選資料夾（Drive/OneDrive/任意位置） | 固定寫入 `/sdcard/SurveillanceAudioBackup`，可用雲端同步 App 指向該資料夾 |
| 藍牙錄音 | 指定輸入裝置 + 裝置列舉 | 僅 `startBluetoothSco()` 讓系統整體切到 SCO，無法指定裝置 |
| 藍牙斷線降級 | AudioDeviceCallback 精準偵測 | 靠 `ACTION_SCO_AUDIO_STATE_UPDATED` / `ACTION_HEADSET_PLUG` 廣播 |
| WiFi 判定 | NetworkCapabilities（含連線驗證） | `getActiveNetworkInfo()`，無法判斷「連上 AP 但無法連外」 |

備份改採公開資料夾的原因：`ACTION_OPEN_DOCUMENT_TREE` 與 `DocumentFile.fromTreeUri`
都是 **API 21**，4.4 完全沒有 SAF 樹狀存取。替代路徑同樣採用
「暫存檔 → 驗證長度 → 原子更名」，資料完整性保證與 SAF 路徑一致。

### ❌ 在 4.4 上自動停用的功能
- **通知頻道**（API 26）— 系統自動忽略，通知照常顯示
- **前台服務型別**（API 29）— manifest 屬性被忽略，服務照常運作
- **電池最佳化白名單**（API 23）— 4.4 沒有 Doze，本來就不需要
- **精準輸入裝置綁定**（API 23）

### 建置設定變更
- `minSdk 24 → 19`（19 也是 AGP 8.x 支援的最低值）
- **啟用 multidex** — minSdk < 21 沒有原生 multidex，相依套件加總會超過 64K 方法上限
- **Java 17 → Java 8 位元碼**（`jvmTarget 1.8`），由 D8 desugar
- **主題 `Theme.Material3.Dark` → `Theme.AppCompat`** — Material3 需要 API 21+；
  狀態列／導覽列顏色移到 `values-v21/themes.xml`
- **相依套件降版**至仍支援舊 minSdk 的版本（appcompat 1.3.1、material 1.4.0、
  core-ktx 1.6.0、work 2.7.1、coroutines 1.6.4 等）
- 加入 `WRITE_EXTERNAL_STORAGE`（`maxSdkVersion="28"`）供舊版備份使用

> ⚠️ **需要你在 Gradle Sync 時確認的一點**：本環境無法連上 Google Maven，
> 因此各套件的實際 `minSdk` 下限無法在此驗證。若 Sync 出現
> `uses-sdk:minSdkVersion 19 cannot be smaller than version X declared in library`，
> 就把該套件再往下降一版即可（錯誤訊息會直接指出是哪一個）。

### 關於在 4.4 上長期運行
Android 4.4 發布於 2013 年，已無安全更新，且系統預設不啟用 TLS 1.2
（會影響需要 HTTPS 的雲端同步 App，本專案自身的備份是本機檔案複製，不受影響）。
若你的用途是把舊機當成專用的錄音監控裝置（插電、單一用途、只在信任的區網內），
這個組合是合理的；但不建議在該機上處理其他敏感資料。

---

## 第十輪：狀態失步與「檔案找不到」

回報症狀：**通知列顯示錄音中，但 App 主頁顯示「待命」；列表看得到檔案，
檔案總管卻找不到。**

查證後這是**兩個獨立問題**，都不是「資料遺失」——檔案一直都在。

### 問題一：通知說錄音中、主頁說待命

**成因**：狀態只在「變化的那一刻」廣播一次（`broadcastStatus("recording")`
只出現在 `startRecording()` 內），而 Activity 進背景時會反註冊接收器。
若 Activity 在背景被系統回收（長時間錄音時很常見），重建後
`onResume()` **只註冊接收器、從不查詢目前狀態**，於是畫面停在版面預設的
「待命」，而服務其實還在錄音。心跳當時也只寫 log，不廣播，所以永遠不會自癒。

**更糟的後果**：按鈕也停在錯誤狀態。畫面顯示「開始」，按下去卻走到
`if (isRecording.getAndSet(true)) return` 被擋掉，**完全沒有反應**，
使用者會以為 App 壞了。

**修正**（兩道保險）：
1. `AudioRecorderService` 新增 `isActivelyRecording` / `isPausedState` 靜態旗標。
   服務與 Activity 同屬一個程序，Activity 在 `onResume()` 直接讀取真實狀態並重繪。
   程序被殺時旗標隨之消失，語意正確。
2. 心跳（每分鐘）順帶重播一次狀態，即使錯過變更廣播，最多一分鐘內也會自行校正。

### 問題二：列表看得到、檔案總管找不到

**成因**：錄音存在 `getExternalFilesDir("recordings")`，實際路徑是
`/sdcard/Android/data/<套件名>/files/recordings`。
從 **Android 11 (API 30) 起，檔案總管無法進入 `/Android/data/`**
（Google 以 scoped storage 封鎖，連系統內建的 Files 也不行）；
而且這些檔案不會登記進 MediaStore，所以音樂播放器也掃不到。

App 自己看得到，是因為它對自己的目錄有存取權。**檔案確實存在，
只是使用者拿不到**——這不是 bug，是 scoped storage 的現實，
但對錄音 App 來說是實質的功能缺口。

**修正**：
1. 新增 `ExportManager`，匯出到 **`Music/SurveillanceAudio/`**
   - API 29+：透過 MediaStore 寫入（scoped storage 下唯一合法途徑），
     以 `IS_PENDING=1` 建立、寫完才清除，避免其他 App 讀到半成品
   - API 19~28：直接寫公開目錄後通知 `MediaScanner` 建立索引，
     否則重開機前檔案總管仍看不到；同樣採「暫存檔 → 驗證長度 → 原子更名」
2. UI 入口：錄音紀錄列表每筆的「匯出」鈕（原本的「轉文字」是空殼，
   按了只跳 Toast 沒有任何實作，已改為真正有用的匯出）；
   長按同步鈕可批次匯出全部
3. 主頁的儲存資訊改為顯示**真實路徑**並加註說明，不再讓使用者猜檔案在哪

### 順帶修掉：上一輪降 minSdk 時漏掉的樣式
版面中仍有三處 `style="@style/Widget.Material3.Button"`。
Material3 樣式需要 Material3 主題（API 21+），但主題已因 minSdk 19
改為 `Theme.AppCompat`——**執行期 inflate 會直接失敗導致閃退**。
已改為自訂的 `AppButton`（`Widget.AppCompat.Button.Colored`）。

最終編譯：**19 個原始檔、零錯誤、零警告、85 個 class**；
資源引用、版面樣式、XML 格式、API 19 版本守衛全部稽核通過。

---

## 第十一輪：儲存位置可選（含音樂資料夾與任意資料夾）

前一輪只加了「事後匯出」，這個設計不對——**存放位置應該是設定，不是補救**。
本輪把它改成真正的設定項。

### 設定 → 儲存位置（三選一）

| 選項 | 說明 | 其他 App 可讀 |
|---|---|---|
| **音樂資料夾**（新預設） | `Music/SurveillanceAudio` | ✅ |
| **自訂資料夾** | 系統選擇器挑任意位置，含 SD 卡與雲端供應者 | ✅ |
| App 私有目錄 | 原本的行為 | ❌ |

預設已改為**音樂資料夾**。錄音 App 把檔案存在其他程式讀不到的地方，
本來就不是合理的預設值。

### 為什麼是「暫存 → 自動發布」而不是直接寫入目的地

錄音是持續輪替的串流。若直接寫進 Music/ 或 SAF 資料夾會有三個問題：

1. **寫到一半的檔案會被音樂 App 掃到**，呈現為損壞檔
2. **MediaStore 若在寫入中被系統終止**，會留下 `IS_PENDING` 的孤兒項目，
   使用者看不到也刪不掉
3. **目的地隨時可能失效**（SD 卡拔除、雲端供應者登出），直接寫會整段錄音遺失

因此錄音一律先寫 App 私有暫存區（永遠可寫、免權限），
**每個分段一結束就立刻自動搬到選定位置**——分段結束後數秒內檔案就會出現，
使用者不需要按任何匯出鍵。發布成功即刪除暫存檔，不會長期保留兩份。
發布失敗則保留暫存檔並在列表標示「待發布」，資料不會因目的地問題而遺失。

### 實作重點
- `RecordingStore` 介面 + 三個實作（App 私有 / 音樂資料夾 / SAF 自訂）
- `RecordingEntry` 統一模型，讓檔案式（File）與內容式（MediaStore／SAF）共用同一份 UI
- `StoreFactory` 逐級退回：自訂資料夾失效 → 音樂資料夾 → App 私有目錄。
  **App 私有目錄永遠可用，是最後保底，錄音不會因存放位置問題而失敗**
- 音樂資料夾：API 29+ 走 MediaStore（`IS_PENDING` 保護），
  API 19~28 直寫公開目錄 + MediaScanner 建立索引
- 自訂資料夾與音樂資料夾都採「暫存 → 驗證長度 → 原子更名」

### 保留政策的範圍調整（重要）
自動刪除與容量上限**只作用於 App 私有暫存區**。
使用者選定的位置屬他自行管理，擅自刪除他看得到、可能已另作他用的檔案
是不能接受的。代價是那些檔案不會自動清理，需要使用者自己管理。

### UI 調整
- 錄音紀錄頁頂端顯示**實際存放位置**與待發布數量
- 主頁儲存資訊同樣顯示實際位置
- 原「轉文字」按鈕（空殼，按了只跳 Toast）改為**分享**，
  可直接送到 Email／雲端／通訊軟體
- 選擇自訂資料夾後會自動把儲存位置切到「自訂」，不需要再回去改選單

### Android 4.4 相容
SAF 需要 API 21，4.4 上「自訂資料夾」會顯示不支援並自動退回音樂資料夾
（4.4 走直寫公開目錄路徑，完全可用）。
`CustomFolderStore` 內另加自我防護，避免日後繞過工廠直接建立而在舊機崩潰。

最終編譯：**24 個原始檔、零錯誤、零警告、99 個 class**；
資源引用、版面樣式、preferences key 與 array、XML 格式、
API 19 版本守衛全部稽核通過。

---

## 第十二輪：修正 v11 的啟動級缺陷與備份管線

這一輪的審查指出兩件我必須先承認的事：**v11 其實跑不起來**，
而且我先前「編譯零錯誤零警告」的驗證方式對這類問題完全無效——
它只檢查型別與符號解析，抓不到主題／資源在執行期的相容性。

### 啟動級（v11 根本無法使用）

1. **主畫面 inflate 閃退（所有版本）**
   `activity_main.xml` 使用 `MaterialButton`、`MaterialButtonToggleGroup`
   與 `?attr/materialButtonOutlinedStyle`，但第九輪為了 minSdk 19
   把主題改成 `Theme.AppCompat`。Material 元件在非 Material 主題下會拋
   `IllegalArgumentException`，**主畫面一開就崩**。
   第十輪只換掉 `Widget.Material3.Button` 樣式，沒處理元件本身。
   → 主題改為 **`Theme.MaterialComponents.NoActionBar`**：
   支援 API 14+（滿足 minSdk 19），同時相容 Material 元件。
   Material**3** 才是需要 API 21+ 的那一個。

2. **`startForegroundService()` 無守衛（API 19–25）**
   `MainActivity` 直接呼叫，API 26 才有此方法，舊機按下「開始錄音」
   立刻 `NoSuchMethodError`。→ 抽出 `Compat.startServiceCompat()`，
   `BootReceiver` 也統一走它。

### 資料流程（最嚴重的邏輯漏洞）

3. **發布成功後，雲端備份反而拿不到檔案**
   舊流程是 `publish() → enqueue(暫存檔) → 立刻 delete()`。
   WorkManager 非同步，Worker 起來時暫存檔早已刪除，
   `file.exists()` 為 false 直接回 `Result.success()`——
   **畫面顯示已同步、Worker 回報成功，雲端什麼都沒有**。
   而預設儲存位置正是音樂資料夾，也就是最常見的路徑。
   → 暫存檔的刪除權責移交給 `AudioUploadWorker`：
   備份驗證成功後才刪；未啟用備份時才在發布後立即刪。

4. **「待發布會重試」是空話**
   發布只在分段收尾時嘗試一次，沒有任何重試機制，
   失敗檔會一直掛著，最後被保留政策當暫存清掉——
   在「目的地暫時失效」這個最需要保護的情境反而遺失資料。
   → 新增 `PendingPublisher`：失敗檔登記在冊，**保留政策不得刪除**，
   服務啟動時與每分鐘心跳各掃描重試一次，目的地恢復後自動補發布。

5. **磁碟寫入失敗被靜默吞掉**
   SD 卡拔除／磁碟滿／儲存變唯讀時，`write()` 失敗只寫 Log，
   編碼器繼續跑、`AudioRecord` 繼續收音、UI 仍顯示「錄音中」，
   但音訊完全沒有落盤。對一個以「突然中斷保護」為核心的 App，
   這是最危險的失效模式。
   → `AacAudioEncoder` 新增 `onFatalIo` 回呼，錄音器收到即終止整個
   session 並廣播明確錯誤訊息。

### 競態與正確性

6. **start/stop 競態**：Service 以協程排程 `start()`，若使用者在排程與
   執行之間按停止，`stop()` 因 `isRunning` 仍為 false 直接 return，
   隨後排隊的 `start()` 才執行→**服務已停、通知已消失，錄音卻在背景開始**。
   → 新增 `stopRequested` 旗標，start 進入迴圈前重新確認。
7. **pause 的 active 清單順序**：與第七輪修過的 rotate 同一類問題。
   → 改為先停 encoder、確定檔案關閉，才更新清單。
8. **檔名非全域唯一**：`chunkIndex` 每個 session 重置、時間戳只到秒，
   同一秒內停止再啟動會產生相同檔名，而 `FileOutputStream` 直接截斷舊檔。
   → 加入每 session 的隨機識別碼。
9. **分段計時改用 `SystemClock.elapsedRealtime()`**：
   `currentTimeMillis()` 會因 NTP 校時／使用者改時間／時區變更而跳動。

### 語意與一致性

10. **MediaStore 發布缺長度驗證**（SAF 與 legacy 路徑都有，唯獨預設路徑沒有）
    → 補上，並把 `RELATIVE_PATH` 從 `LIKE '%SurveillanceAudio%'`
    改為精確比對（舊寫法會誤抓 `Music/MySurveillanceAudio` 等其他資料夾）。
11. **退回位置靜默偏離** → 新增 `effectiveDescription()`，
    設定為自訂資料夾但實際存到 Music 時，UI 明確標示
    「設定的位置目前不可用，已暫時改存此處」。
12. **`UNMETERED` 不等於 WiFi** → Worker 內以 `TRANSPORT_WIFI` 二次確認。
13. **保留政策語意** → 設定頁標題改為「暫存區上限」「暫存區自動刪除天數」，
    並加上不可點的說明項講清楚作用範圍。
14. **`BATTERY_LOW` 收不到** → 第七輪把 `InterruptReceiver` 收緊為
    `exported="false"`，但該廣播來自 system UID，會被擋掉
    （與第三輪修過的問題同一類）。此 action 是系統受保護廣播，
    其他 App 無法偽造，已恢復為 `exported="true"`。
15. **`FATAL_ERROR` 廣播補 `setPackage`**；
    **`was_recording` 改用 `commit()`**（程序被殺時 `apply()` 可能未落盤）。
16. **滑掉 App 的語意** → 舊版直接 `stopRecording()`，等於「滑掉 = 結束監控」，
    與背景長錄的產品目標衝突。改為只切斷當前分段確保落地，**繼續錄音**。
17. 移除死碼 `ExportManager`（v11 的儲存位置設定已取代它）。

### 驗證方法的修正
這輪暴露出「編譯零錯誤」不足以證明可用。往後的資源／主題相容性
必須靠實機或 lint 驗證；我在文件中對 Android 4.4 的可用性聲明也曾過滿——
用 stub 編譯通過不等於舊機能跑。

最終編譯：**24 個原始檔、零錯誤、零警告、101 個 class**；
資源、樣式、XML、API 19 守衛全部稽核通過。

---

## 第十三輪：生命週期帳本 + 合併 r5 分支

### 一、檔案狀態改用單一事實來源

審查的共同結論是對的：先前每個檔案的狀態散落在
`activeRecordingPaths`、`pendingPublishPaths`、WorkManager 佇列三處各自推測，
三者無法原子地一起更新，於是不斷冒出交叉競態。用再多 Boolean 去補都只是換一個洞。

新增 **`RecordingLedger`**：每個暫存檔只有一筆記錄，三個階段旗標一起原子更新。

```
RECORDING ──► CLOSED ──► PUBLISHED ──► BACKED_UP ──► 可刪除
```

- **刪除的唯一判準**：三個 pending 全部清空（由 `StagingJanitor` 統一執行，
  不再散落在錄音器／PendingPublisher／Worker 三處各自判斷）
- **保護條件**：任一 pending 為真，保留政策就不得刪

這一次修正同時解決了下列各自獨立冒出來的問題：

| 問題 | 為何被一併解決 |
|---|---|
| 等備份的暫存檔被保留政策刪掉（v11 假成功換皮） | `backupPending` 為真即受保護 |
| 補發布成功後沒有重新排入備份 | 補發布後比照正常流程 enqueue |
| 舊 session 的 cleanup 清掉新 session 的保護標記 | 只清自己 sessionTag 的記錄 |
| `pendingPublishPaths` 的 read-modify-write 覆蓋 | 整份帳本在同一把行程鎖內讀改寫 |
| 「待發布」把等備份的檔也標上去 | UI 只讀 `publishPendingPaths` |
| Worker 放棄重試後檔案永遠卡在保護名單 | 放棄時一併解除 `backupPending` |

### 二、start/stop 競態改用世代編號
舊版用 `stopRequested` Boolean，但「檢查旗標」與「清除旗標」之間仍有窗口，
STOP 在那之間進來會被隨後的 `set(false)` 吃掉。
改用單調遞增的 `generation`：start() 取號後每一步都比對自己的號是否仍是最新，
過期就自我取消——不存在可被吃掉的旗標。

### 三、Android 4.4 的自動備份原本是斷的
`backupEnabled` 一律檢查 `backupFolderUri`，但 4.4 沒有 SAF、永遠不會寫入該值，
於是自動備份從不排程。改為：API 21+ 看 URI，以下只要開關打開即成立。

### 四、合併 r5 分支

上傳的 `SurveillanceAudioRecorder-src-r5.zip` 分支自**第九輪**（KitKat），
之後獨立發展。對帳結果：

**r5 缺少第十～十三輪的全部修正**，包含兩個啟動級崩潰
（`startForegroundService` 無守衛、主畫面主題不相容）
以及狀態失步、備份管線、生命週期帳本等。

**r5 的儲存方案**（`RecordingStorage.kt`）只有「內部私有／外部私有」兩種，
兩者在 Android 11+ 都是其他 App 讀不到的——**沒有解決「至少要能存 Music」的需求**。
故以本線為基底，未採用該檔。

**已移植 r5 的 UI 優點：**
- **`AudioPlayerDialog`（應用內播放器）** — 比丟外部 `ACTION_VIEW` 好，
  `.aac` 在許多裝置上沒有 App 接手，外部 intent 常常直接失敗。
  已改為接受 `Uri` 而非 `File`，才能同時播 App 私有（File）、
  音樂資料夾（MediaStore）與自訂資料夾（SAF）三種來源
- **設定頁的 `MaterialToolbar`** — 主題是 NoActionBar，`supportActionBar` 永遠是 null，
  舊版根本沒有返回鍵可按
- **`Theme.MaterialComponents.NoActionBar.Bridge`** — 比我第十二輪選的非 Bridge 版本保險：
  它繼承自 AppCompat 並補上 Material 元件所需屬性，不會整批改寫既有樣式
- 重新整理選單、長按刪除（刪除時一併清掉帳本記錄，避免孤兒狀態）

`menu_record_item.xml` 的「轉文字」已改為「分享」，對齊第十一輪之後的功能。

最終編譯：**26 個原始檔、零錯誤、零警告、112 個 class**；
資源、選單、drawable、樣式、XML 全部稽核通過。

---

## 第十四輪（來源不明，已審查）

**說明**：在 v13 交付（9/17）之後，專案目錄中出現一批 10/05 04:38–04:42 的修改
（12 個檔案、新增 `storage/PublishQueue.kt`，註解自稱「第十四輪修正」），
不是在本對話中產生的。以下內容是逐檔審查後的紀錄，**原樣保留前並未編譯過**
（缺一個 import，見第十五輪）。

它修掉了 v13 的幾個嚴重問題：

1. **發布複製卡在錄音執行緒**（v11 起即存在）：輪替時 `store.publish()` 同步複製
   整個分段（10 分鐘約 9.6MB），而 AudioRecord 緩衝只撐約 80ms，
   **每個分段交界都會掉音**，「零空窗輪替」從 v11 起就不成立。
   → 新增單執行緒 `PublishQueue`，錄音執行緒只負責投遞。
2. **App 私有目錄＋未開備份 → 每段一關檔就被刪除**：v13 的可刪條件只看三個 pending，
   目的地即暫存區時三者皆為 false，Janitor 立刻刪掉唯一一份錄音。
   → 帳本新增 `published` 旗標，**只有目的地確認有完整副本才可刪**；
   沒有帳本記錄的檔案預設不可刪（v13 預設為可刪）。
3. **`AppPrivateStore.publish()` 是空操作卻回傳 true**：v13 的補發布在使用者改設
   私有目錄時據此標記已發布，再交給 Janitor 刪除——又一條刪掉唯一副本的路徑。
   → 改用 `markPublishNotNeeded()`，且絕不呼叫該 publish。
4. **`reconcileOnStartup()` 寫了卻從未呼叫** → 在 `SurveillanceApp` 啟動時呼叫。
5. 編碼器失效一律收斂到 `failLocked()` → `onFatal`（null buffer 會先歸還 index、
   飢餓、codec 例外、I/O 錯誤），`start()` 失敗會清理半初始化狀態。
6. 暫停／繼續改走單一指令佇列，消除兩個協程亂序；cleanup 持 `rotateMutex`。
7. Bookmark 回報拆成開始／完成兩段；串流名額檢查與加入改為同一個原子操作。

## 第十五輪：審查第十四輪後的修正

1. **編譯錯誤**：`ChunkedAudioRecorder` 使用 `PublishQueue` 但未 import（跨套件），
   專案無法建置。已補上。
2. **舊編碼器的 `stop()` 仍在錄音執行緒上**：第十四輪移走了發布複製，但輪替時
   送 EOS＋排空（最壞約 1.5 秒）仍同步執行，與它修的是同一類問題。
   → 新增 `PublishQueue.submitStopThenClose()`，在發布執行緒上先停編碼器再收尾；
   帳本的錄製中旗標仍要等 `markClosed` 才清，「先關檔才宣告可用」不變。
3. **Bookmark 完成回呼可能被呼叫兩次**：三個取用點中，`handleBookmarkFatal`
   在編碼器回呼裡、不持鎖，「讀出再設 null」非原子。→ 改為 `AtomicReference.getAndSet(null)`。
4. **舊欄位過期造成假備份**：UI 與 `AudioUploadWorker` 仍讀 `settings.activeRecordingPaths`，
   第十四輪把關檔移到佇列後，這個欄位只在下一次輪替才刷新，會殘留已關檔的檔案。
   Worker 據此一路 retry 到上限放棄，再被標成已備份——雲端其實沒有。→ 全部改讀帳本。
5. **被中斷的分段被擱置**：第十四輪的調解只把 `recording` 清成 false，
   但這些檔從未 `markClosed`，既不發布、不備份、也不受保護，最後被保留政策刪除——
   正是「錄到一半被系統殺掉」的那一段。→ 調解改為回傳孤兒檔，啟動時送回 `PublishQueue`。

### 審查文件（#2–#19）對帳
- 先前已修：#7 檔名碰撞（v12）、#9 備份後清理（v13）、#16 UI 狀態（v10）、#19 滑掉 App（v12）
- 第十四輪修正：#2、#3、#4、#5、#6、#10、#11、#14，以及 #17、#18
- 未採用：#8 只比長度（已改唯一檔名，SAF 供應者多半不提供雜湊中繼資料）、
  #12 記憶體（先前已說明）、#13 HTTP（設計取捨，token 從不寫入 log）、#15 丟幀計數（加分項）

最終編譯：**28 個原始檔、零錯誤、120 個 class**；唯一警告為編譯器對迴圈內 try 的
流程分析誤判（已用最小重現驗證計數器歸零有效）。資源、XML、API 19 守衛、鎖順序全部通過。

---

## 已知限制與實機測試建議

- **AAC 播放器相容性**：輸出為帶 ADTS 標頭的 `.aac`，多數播放器可讀；少數需用 VLC。
- **Doze / 廠商電池管理**：已加前台服務＋WakeLock＋請求忽略電池最佳化，但小米/華為/OPPO 等
  仍建議手動把 App 加入「自啟／後台常駐」白名單。
- **藍牙 SCO**：不同廠牌行為差異大，建議實機測試切換與斷線降級。
- **即時串流**：`http://手機IP:<埠>/live.aac?token=<token>` 僅限同一區網；離開 WiFi 無法連。

---

## 第十六輪：UI／體感／改名／通話，與規格複查

本輪針對四項使用回饋，並複查 BUG 與規格落差。

### 1. 錄音紀錄列表補回返回鍵
主題為 `NoActionBar`，列表頁只有一個純文字標題，既無返回鍵、menu 也不顯示。
→ `activity_history.xml` 改用 `MaterialToolbar`（與設定頁同模式），
`RecordHistoryActivity` 以**獨立式工具列**掛返回（`setNavigationOnClickListener { finish() }`）
與重新整理（`inflateMenu`＋`setOnMenuItemClickListener`），不經 ActionBar。

### 2. 錄音體感：即時時間／分段／音量
新增 `RecordingStats`（行程內共享的 `@Volatile` 統計，非廣播，避免每秒數十次 IPC）。
- 錄音迴圈每批更新：已錄樣本數（＝真實時間，暫停不前進）、分段序號、峰值音量。
- 主畫面狀態卡新增一行「錄音中　00:12:34　第 3 段」＋音量進度條，
  由 400ms 的 UI ticker 讀 `RecordingStats` 重繪（僅前景、`onPause` 停）。
- 前台通知改用系統內建計時器（`setUsesChronometer`＋`setWhen`），即時走秒不需每秒喚醒；
  內容文字如實顯示「第 N 段」與串流是否開啟（修掉下列第 5 項）。

### 3. 列表內重新命名
`RecordingStore` 新增 `rename()`，三種位置各自實作：
- App 私有目錄：`File.renameTo`，並同步搬移帳本鍵（`RecordingLedger.rename`），
  保留政策／備份狀態跟著新路徑走。
- 音樂資料夾：API 29+ 改 `MediaStore.DISPLAY_NAME`；舊版更名實體檔並通知 MediaScanner。
- 自訂資料夾（SAF）：`DocumentFile.renameTo`；部分雲端供應者會拒絕，如實回報失敗不假成功。
名稱統一清洗（保留 `.aac`、擋路徑分隔與非法字元、擋同名碰撞）。
守門：錄製中、或流程未走完（待發布／備份中）的檔案不給改，避免佇列指向舊檔名變孤兒。
列表長按叫出選單（重新命名／刪除），沿用原本未使用的 `menu_record_item`。

### 4. 通話：環境錄音獨立成檔且不中斷（平台可行範圍）
**查證 Android 官方文件後的事實**（`developer.android.com/media/platform/sharing-audio-input`
與 `source.android.com/docs/core/audio/concurrent`）：
- 一般使用者安裝的 App 在 **Android 10+ 無法擷取通話線路音訊**
  （`VOICE_CALL`/`VOICE_DOWNLINK`/`VOICE_UPLINK` 需系統級 `CAPTURE_AUDIO_OUTPUT` 權限；
  Google Play 自 2022-05 亦封鎖無障礙服務的變通做法）。
- 通話期間「兩個一般 App 不能同時擷取」，且 App 的 MIC 擷取**常被系統靜音**，
  只有系統預載 App 與無障礙服務能在通話中擷取。
- 因此「單獨錄下通話對方的聲音」「切到另一支麥克風讓環境錄音完全不受影響」
  對側載 App **在新版 Android 上辦不到**——這是平台限制，不是程式沒寫。

在可行範圍內實作：
- 通話一開始，環境錄音 session **不中斷**，但切成獨立的 `CALL_` 分段（符合「另一個音檔」）。
- 以命令佇列原子完成「切前綴＋分段輪替」，與暫停／輪替不互相插隊。
- **靜音偵測**：通話中連續低電平超過門檻即如實提醒
  （`CALL_SILENCED` → 主畫面 Toast 與體感列警示），不讓使用者誤以為有錄到。
- 通話結束恢復一般 `REC_` 分段。
- 舊版 Android（含 4.4）通話中 MIC 多半仍可收到擴音的聲音，故在舊機上體驗較好。

### 規格複查同時修掉的問題
1. **錄音中改採樣率／聲道／位元率會毀掉下一段**：舊碼在輪替時即時讀 `settings`，
   AudioRecord 卻還是舊參數。→ `start()` 當下**快照**三個參數，整個 session 固定，
   設定變更改到「下次重新開始」才生效（資料正確性優先）。
2. **通知永遠寫「串流運作中」**：改為依 `streamingServer != null` 如實顯示。
3. **被系統終止後自動恢復會丟失藍牙／有線音源**：持久化上次音源，恢復時沿用。
4. **`getExternalFilesDir` 回 null 直接判致命**：改退回 `filesDir`（與 `AppPrivateStore` 保底一致），
   至少保住最基本錄音。

### 仍存在、已如實告知（本輪未改，風險可控或屬平台限制）
- 雲端備份預設開啟但未選資料夾時會靜默略過（SAF 路徑）；可於設定選資料夾。
- `BLUETOOTH_SCAN` 已宣告但未於執行期請求；`allowBackup=true`；無 `QUICKBOOT_POWERON`。
- Android 14 開機自啟可能在 `startForeground()` 階段被拒，`BootReceiver` 無法攔截。
- 備份 `MAX_ATTEMPTS=8`，供應者長期中斷後會放棄（避免無限喚醒耗電）。
- `paddingHorizontal`／`layout_marginVertical` 在 API 19~25 無效（純外觀）。
- 起始錄音時剛好在通話中（罕見）首段可能未標記為 CALL。

### 本輪驗證
以 kotlinc 1.9.20＋android.jar(API34)＋發行版內附真實 `kotlinx-coroutines-core-jvm.jar`
＋手寫 androidx/material/work/NanoHTTPD 樁＋由 `res/` 產生的 `R.kt` 編譯：
**29 個原始檔、零錯誤、197 個 class**。XML 全部合法、新版面 id 齊備、
API 19 守衛與鎖順序複查通過。（本環境仍無法連 Google/Maven/Gradle，無法打包 APK，交付原始碼。）

---

## 第十七輪：全面查 BUG 並直接修復（v17），與通話錄音的 GitHub 調查

本輪重讀全部原始碼，凡確認的缺陷一律直接修復。**全部仍未在實機上執行過**，
首次安裝請依文末「已知限制與實機測試建議」逐項驗證。

### 修正（皆為讀碼確認的缺陷）

**資料遺失／功能靜默失效**
1. **Android 6–9 從未請求儲存權限**：`WRITE_EXTERNAL_STORAGE` 在 API 23–28 是執行期權限
   （19–22 安裝即授予；29+ 走 MediaStore 不需要）。舊版沒要，寫入 Music 資料夾靜默失敗、
   退回私有目錄，違反「至少能存 Music」。→ `MainActivity` 僅在 API 23–28 請求，授權後自動重試
   待發布並更新儲存資訊，拒絕則提示。
2. **MediaStore 長度驗證誤判（Android 10+）**：`SIZE` 欄位在媒體掃描完成前常是 0 或舊值，
   成功的複製被當成截斷而刪除重來，錄音永遠卡在「待發布」。→ `MusicFolderStore.lengthMatches`
   先對檔案描述元 fstat 取真實大小，再看 `SIZE`，任一吻合即視為完整；SAF 同理。
3. **SAF 暫存檔名變成 `xxx.aac.part.aac`**：以 `audio/aac` 建立 `.part` 時，系統會因副檔名與
   MIME 不符而補 `.aac`。清除殘留時找不到它，且它以 `.aac` 結尾，中斷後會被當成真錄音列進歷史。
   → 暫存檔改以 `application/octet-stream` 建立，檔名原樣保留。
4. **刪除／改名「待發布」檔**：舊版靠檔名含「（待發布）」辨識，使用者改名後就失效；刪除一律對目的地
   操作，失敗卻仍清掉帳本記錄，暫存區留下孤兒檔。→ `RecordingEntry.pending` 欄位；
   待發布一律對暫存區操作，成功才清帳本。
5. **備份關閉、未選資料夾、授權被撤銷時，暫存檔永遠不被清**：`AudioUploadWorker` 各略過路徑補上
   `finishStaging`；檔案已不存在時從帳本移除。
6. **可刪除錄製中的檔案**：刪除前加守門。

**分段、通話、通知**
7. **分段計時在通話／暫停／輪替後不歸零**：舊版起點只在 `start()` 設定，之後的輪替（計時、通話開始或
   結束、暫停恢復、低電量中斷）都不重置，下一段會提早或緊接著又被切一次。→ 起點改為 `segmentStartMs`，
   每次真正換檔都重置並清掉尚未消化的輪替請求；「新編碼器建立失敗而沿用舊檔」的分支也要重置，
   否則會每秒開檔、失敗、刪檔的重試風暴。分段時長另加 `coerceIn(1, 1440)`，異常值不再變成每秒輪替。
8. **通話靜音偵測**：舊門檻過高（安靜的房間也被判靜音），且旗標不會解除，之後一直顯示「疑似靜音」。
   系統對一般 App 的通話靜音是**全零**資料而非小聲，故門檻改貼近 0（峰值 < 4/32768 且連續 3 秒），
   聲音恢復即解除。邏輯抽成 `AudioMath.kt`（`PcmLevel`／`SilenceDetector`，純 Kotlin、可在 JVM 單元測試）。
9. **來電響鈴被當成通話**：`handleCallState` 只認 `OFFHOOK`；響鈴與未接來電不再切出 `CALL_` 分段。
10. **通話中切換輸入裝置無效且有副作用**：系統是對「錄音用戶端」靜音，換麥克風沒有任何幫助。
    移除通話流程對 `switchAudioRoute` 的呼叫；手動切換（`ACTION_SWITCH_ROUTE`）僅在錄音中處理並記住音源。
11. **通知競態**：`notify` 與 `stopForeground` 在不同執行緒交錯時，停止後通知可能被重新貼出而變成殭屍通知。
    → `notifLock` 序列化；`startRecording` 結尾補一次 `updateNotification(paused = false)`，
    讓通知文字（串流是否開啟）在開始時就正確。
12. **3 分鐘回溯緩衝在低記憶體舊機配置失敗 → OOM 崩潰**：`allocatePreRollBuffer` 失敗時容量減半重試
    （下限 10 秒）；`triggerBookmark` 補上 `catch OutOfMemoryError`。
13. **`CircularPcmBuffer.pendingSince` 在 `clear()` 後仍回報舊資料**：上限改為目前實際保有量而非容量，
    否則 `copySince` 會把已清掉的舊資料當成新資料取出。

**列表、檔名、版面、設定**
14. **自訂資料夾（SAF）列表極慢**：`DocumentFile` 的每個 getter 都是一次跨程序查詢，十分鐘一檔、
    一週破千檔就是 4000–5000 次 IPC。→ 對子項目 URI 做**單次**游標查詢（`queryChildren`），
    該查詢失敗才退回逐檔；依檔名找檔與更名也走同一路。
15. **檔名清洗**：長度改以 UTF-8 **位元組**計（含 `.aac` 上限 200）。舊版「120 字元」會放行
    120 個中文字（360 位元組），`renameTo` 必然失敗；另擋開頭「.」（隱藏檔，改完名會從列表消失）
    與控制字元。
16. **版面**：`paddingHorizontal`、`layout_marginVertical` 等 API 26 才有的屬性在 19–25 被忽略，
    改用相容寫法；歷史列表底部留白 96dp。
17. **`allowBackup="false"`（行為變更）**：舊值 `true` 會讓錄音設定與帳本（內含本機檔案路徑）
    進系統備份，還原到別台機器後路徑與 SAF 授權都對不上。代價：換機不會自動還原設定。

### 本輪採用的平台事實
- `WRITE_EXTERNAL_STORAGE`：API 19–22 安裝即授予、23–28 執行期、29+ 不適用。
- Android 10+ 的 MediaStore `SIZE` 在掃描完成前可能落後；fstat 才是寫入當下的真實大小。
- SAF `createFile(mime, name)` 在 MIME 與副檔名不符時由供應者補副檔名；`octet-stream` 則原樣保留。
- `DocumentFile` 的 name／length／lastModified／isFile 每次都是一次 content provider 查詢。
- 一般 App 在通話（`MODE_IN_CALL`）中，錄音串流被**逐用戶端**靜音（讀回全零）；
  更換輸入裝置不影響此判定。`VOICE_CALL`／`VOICE_UPLINK`／`VOICE_DOWNLINK` 需要
  `CAPTURE_AUDIO_OUTPUT`（系統／特權 App 或 ADB shell 身分才有）。

### 通話錄音：GitHub 專案怎麼做（調查結果；**已於第十八輪實作**，見該節）
- **系統特權／root**：[BCR](https://github.com/chenxiaolong/BCR) 以 Magisk 模組或自訂 ROM 裝進特權區，
  取得 `CAPTURE_AUDIO_OUTPUT` 後直接開 `VOICE_CALL`／`UPLINK`／`DOWNLINK`；其說明註明兩側分離錄音
  只有 Pixel 可靠。axet 的 Call Recorder 另有 root 解法
  （[issue #134](https://gitlab.com/axet/android-call-recorder/-/issues/134)）。
- **Shizuku／ADB shell 助手**：[ShizuCallRecorder](https://github.com/kitsumed/ShizuCallRecorder)
  沿用 scrcpy-server 的作法，以 `app_process` 起一個 shell 身分的程序，錄 `voice-call` 系列音源後把資料
  送回 App，不需 root。scrcpy 3.2 起提供 `voice-call`／`voice-call-uplink`／`voice-call-downlink`，
  並修了 Android 16 的擷取（[發行說明](https://newreleases.io/project/github/Genymobile/scrcpy/release/v3.2)）。
- **原廠撥號程式的錄音＋匯入**：[BCR-GUI](https://github.com/nicorac/bcr-gui) 不碰音訊，讓使用者以 SAF 選原廠
  錄音資料夾，依 JSON 附檔或檔名範本建索引，在自己的畫面播放。
- **無障礙服務＋`VOICE_RECOGNITION`**：只錄得到使用者這一側，Google Play 自 2022-05-11 起禁止。不採用。

**結論**：Android 10 以上，要同時滿足「環境錄音不中斷、通話另存、聽得到對話」，只有
Shizuku／ADB shell 助手可行；以下僅為框架，**需使用者確認後才實作**：
OFFHOOK → 服務請助手開 `MIC`＋`VOICE_CALL`（AIDL，經 Shizuku 綁定）→ PCM 經 `ParcelFileDescriptor`
管線回到 App → 既有 `AacAudioEncoder` 與「暫存→發布→備份」流程照舊 → 通話結束收檔；
歷史頁分 全部／環境／通話 三個分頁。助手只負責開音源與搬 PCM，崩潰時退回 v16 行為。

代價與風險：
- 重開機後 Shizuku 須重新啟動（無 root：Android 11+ 無線偵錯、Android 10 以下接電腦；
  見 [Shizuku 設定說明](https://shizuku.rikka.app/guide/setup.html)）；助手冷啟動來不及會漏掉通話開頭。
- 能否同時開 `MIC` 與 `VOICE_CALL`、`VOICE_CALL` 有沒有聲音、上下行能否分開，取決於機型音訊 HAL，
  需首次「來源探測」並退回可用組合。
- `VOICE_*` 音源無聲時可能不送資料 → 時間軸缺口，須以取樣數補零；scrcpy 建議 AAC 而非 Opus 即為此。
  Android 11 另需 scrcpy 的前景 Activity 技巧。
- VoIP 通話（LINE、WhatsApp）不屬於 `VOICE_CALL`，錄不到。
- 通話錄音的合法性依地區而異；App 維持前景通知，不做隱藏。

### 仍存在、未改（風險可控或屬平台限制）
- 備份 `MAX_ATTEMPTS = 8`，供應者長期中斷後會放棄（避免無限喚醒耗電）。
- `BLUETOOTH_SCAN` 已宣告但未於執行期請求。
- Android 14 開機自啟可能在 `startForeground()` 階段被拒，`BootReceiver` 無法攔截。
- 重新安裝後，Android 10+ 上先前以 MediaStore 發布的檔案可能不再出現在歷史列表
  （檔案仍在 `Music/SurveillanceAudio`，可用檔案總管開啟）。
- 起始錄音時剛好在通話中（罕見）首段可能未標記為 `CALL_`。（第十八輪已解除：錄音器就緒後接續進行中的通話。）

### 本輪驗證
- **編譯**：kotlinc 1.9.20＋android.jar(API 34)＋真實 `kotlinx-coroutines-core-jvm.jar`＋手寫 androidx／material／
  work／NanoHTTPD 樁＋由 `res/` 產生的 `R.kt`：**31 個原始檔、零錯誤、200 個 class**。
- **單元測試**（`verify/AllTests.kt`，純 JVM、不依賴 Android；不屬於 Gradle 建置）：
  - `CircularPcmBuffer`：400 組隨機種子 × 1500 步與參考模型逐步比對（含容量 1／2／7、單次寫入超過容量、
    `clear` 後取資料）；4 秒並行壓力（1 個寫入者、3 個讀取者、Bookmark 交接模擬，約 230 萬位元組、961 次交接），
    驗證串流連續、無漏無重複、交接點等於寫入者位置。
  - `sanitizeAacName`：位元組邊界（ASCII／中文／emoji）、非法字元、`.aac` 處理＋2 萬筆隨機輸入的不變式。
  - `PcmLevel`／`SilenceDetector`：全零、底噪不誤判、門檻邊界、恢復後重新累計、間歇有聲、`reset`、並行。
  - ADTS 標頭：13 種取樣率 × 單雙聲道 × 9 種影格長度＝234 組，逐欄位依規格解析。
  - 結果：**約 88 萬項檢查、零失敗**。
- **突變驗證**：故意改壞 8 處（`pendingSince` 上限、`snapshot` 起點、`copySince` 起點、交接 block 移出鎖外、
  靜音門檻邊界、檔名上限、ADTS 末位元組、ADTS profile），測試全部抓到，確認測試不是空轉。
- 測試與編譯皆在無 Android 執行環境下完成：**不能取代實機驗證**。

---

## 第十八輪：通話錄音（v18）

### 結果

通話錄音已實作，並通過**整包編譯、3,109 項純邏輯測試、94 個故意改壞的變異檢查**。
**但沒有在任何真機上跑過**：Android／Shizuku 相關的路徑只做過「樁編譯」，
所以**第一次實測很可能要修**。設定頁因此內建「測試輔助程式」與「複製診斷報告」，把每一步分開驗證、
失敗時直接說卡在哪一步，不必接 logcat。

通話會存成獨立的 `CALL_…aac`（歷史頁新增「全部／環境／通話」篩選、☎ 標記、涵蓋範圍標籤
`[雙方]`／`[僅本機端]`／`[僅對方]`）。**Android 11 以上、輔助程式就緒時，環境錄音（`REC_`）完全不動**；
其餘情況，環境錄音在通話期間切成 `CALL_` 分段，通話結束後恢復 `REC_`。helper 路徑產生的通話檔若整通都沒有出過聲，會被刪掉
（全零的檔案只會讓人誤以為有錄到）。

### 各 Android 版本怎麼錄

| 版本 | 做法 | 能錄到 | 你要做的事 |
|---|---|---|---|
| 4.4～8.1（API 19–27） | App 內來源鏈：`VOICE_CALL` → `MIC` → `VOICE_RECOGNITION` → `VOICE_COMMUNICATION`，逐一探測 | 依機型：有的雙方，有的只有本機端 | 無 |
| 9（API 28） | `MIC` → `VOICE_RECOGNITION` → `VOICE_COMMUNICATION`（系統不開放通話音源給一般 App） | 本機端（開擴音時會收到對方） | 無 |
| 10（API 29） | 啟用本 App 的無障礙服務後，以 `VOICE_RECOGNITION` 錄；未啟用則維持第十七輪行為（只切標，通話中麥克風多半被系統靜音） | 僅本機端 | 設定 → 無障礙服務。Android 13 以上側載的 App 須先到「應用程式資訊 → ⋮ → 允許受限制的設定」 |
| 11 以上（API 30+） | **Shizuku** 讓 shell 身分執行 scrcpy-server，依序探測 `h:call`（通話音源）→ `h:down+mic`（對方下行＋麥克風）→ `h:down+up`（下行＋上行）→ `h:mic`；全部失敗才退回上面的來源鏈／無障礙 | 依機型：雙方，或僅本機端 | 安裝 Shizuku → 啟動 → 設定按「授權」。Android 11 通話時**螢幕須解鎖** |
| 13 以上 | 另有「網路電話偵測（實驗性）」，錄 LINE、WhatsApp 等，預設關閉 | 依對方 App 是否允許被擷取 | 設定開啟，需 Shizuku |

Shizuku 不需要 root、不需要重置手機：Android 11 以上用「開發人員選項 → 無線偵錯」配對即可，不必接電腦。
**未 root 的手機每次重新開機後都要重新啟動一次 Shizuku**；通話開始而輔助程式不可用時，App 會發一則通知提醒
（六小時內只提醒一次），並自動改錄本機端，不會讓你以為一直有在錄。

### 行為細節

- **探測**：一個方案要在窗口內「出聲」（峰值 ≥ 4/32768，累計兩批）才算數，否則換下一個。窗口：
  來電時涵蓋對方端的來源 6 秒、撥出 30 秒（響鈴期間本來就可能全零）、之後的對方端來源 8 秒、
  麥克風類 4 秒、上次實測可用的方案 90 秒；最後一個候選永不拒絕。主通道相同的方案會被略過
  （`h:down+up` 與剛失敗的 `h:down+mic` 都是下行，不重試）。
- **學習**：記住哪個方案真的出過聲，七天內下次直接用；連續兩通都只有麥克風出聲就鎖定為只用麥克風
  （鎖定期間不延長時間戳，七天到期重新探測）。`helper` 與「App 內來源鏈」各記各的。
- **時間軸補缺口**：`VOICE_*` 來源沒聲音時可能整段不送資料。helper 路徑以封包的 PTS（與 App 同一個
  單調時鐘）對齊：缺口 ≥ 120 ms 視為靜音、位置往前跳；PTS 倒退 ≥ 4 秒重設錨點；混音器以牆鐘輸出，
  所以輸出長度永遠等於通話實際長度。上下行兩條通道依同一時間軸相加。
- **Android 11 螢幕鎖定**：擷取被拒時每 3 秒重試同一方案（最多 60 次）；8 秒內仍沒有資料，環境錄音
  先改成通話分段（本機端不漏），螢幕解鎖後 helper 一旦收到資料就接著錄進通話檔。
- **響鈴預熱**：來電響鈴時就把 helper 綁好、裝好，接聽才不會漏掉開頭；閒置三分鐘釋放。
  撥出電話一撥號系統就回報通話中，另一端響鈴的那幾秒本來就沒有對話，所以不需要預熱。
- **插播來電**：通話中有第二通電話響鈴時，原通話仍視為進行中（舊版會把它切成兩段）。
- **通話中才啟動錄音**（例如服務被系統重啟，或通話中按開始錄音）：錄音器就緒後會接續進行中的通話
  （第十七輪的已知限制，已解除）。
- **分段與音質**：通話檔沿用「分段分鐘數」設定；音質 32／48／64／96 kbps（預設 48，單聲道 48 kHz AAC）。

### 設定（設定 → 通話錄音）

目前狀況（依你的 Android 版本說明「這支手機現在怎麼錄、還缺什麼」）、通話錄音模式（自動／關閉）、
用 Shizuku 錄雙方、授權本 App 使用 Shizuku、開啟／取得 Shizuku、無障礙服務、網路電話偵測（實驗性）、
通話檔音質、錄音方式（進階：可固定某個方案）、測試輔助程式、複製／分享診斷報告、重置保護與學習紀錄、使用提醒。

- **測試輔助程式**（不必等來電）：Shizuku 狀態 → 綁定 → 握手（協定版本、uid 必須是 shell 或 root）→
  安裝 scrcpy-server（驗 SHA-256）→ 擷取麥克風數秒並回報峰值。每一步失敗都會說明原因與處理方式。
- **診斷報告**：機型／版本、Shizuku 狀態、學習紀錄、防當機狀態、即時狀態、最近 400 筆事件。
  只含技術狀態，不含通話內容與電話號碼。通話沒錄到時，把它貼給開發者即可定位。

### 防當機

通話錄音是附加功能，不能把原本正常的錄音拖垮。進入通話處理前先寫「處理中」標記，正常離開才清除；
下次程序啟動若標記還在，就知道上次死在通話處理裡，十分鐘內累計 2 次即暫停通話錄音強化 30 分鐘
（期間退回第十七輪的行為：只切標）。helper 十分鐘內連續失敗 3 次同樣暫停。暫停結束自動恢復，
也可在設定手動重置。控制器的每個步驟都包了例外處理：任何失敗只降級，不影響環境錄音。

### 授權與來源

- **scrcpy-server 5.0.1**（Apache-2.0，Genymobile／Romain Vimont）：原封不動放在
  `app/src/main/assets/scrcpy-server.jar`（733,930 位元組，SHA-256
  `764eb6f7…c536`）。helper 以 shell 權限執行它，所以**每次安裝與啟動前都驗證雜湊與大小**，
  不符即拒絕。串流格式依 v5.0.1 的 `Streamer`／`DesktopConnection`／`Server` 原始碼逐行核對。
- **Shizuku-API 13.1.5**（MIT，RikkaApps）：以 Gradle 相依引入，僅在 API 30+ 才會載入。
- 授權全文與聲明在 `assets/LICENSE-*.txt`、`assets/THIRD_PARTY_NOTICES.txt`。
- ShizuCallRecorder（GPL-3.0）只作為「這條路可行」的參考，**未複製其任何程式碼**。

### 已知限制（如實）

1. **從未在真機執行**。所有 Android／Shizuku 路徑只編譯、未執行；`CallController`（總指揮）與服務掛鉤
   因依賴 `Handler`／Binder，無法在 JVM 模擬，只做了逐行複查（發現並修掉 3 個問題，見下）。
2. **能不能錄到對方由機型的音訊 HAL 決定**：`VOICE_CALL` 有沒有聲音、能否與麥克風同時開、
   上下行能否分開，各機型不同。程式會逐一探測並退回可用組合，但無法保證每支手機都有「雙方」。
3. **第一通電話（或學習紀錄七天到期後）可能漏掉開頭**：探測期間只開著被測的那條通道，
   對方端方案若無聲，最多要等 6 秒（來電）或 30 秒（撥出）才換下一個，這段時間本機端也不在通話檔裡。
   之後學到可用方案就直接用。
4. **Android 10 只能錄本機端**（且必須啟用無障礙服務）；App 內來源鏈（Android 10 以下）沒有 PTS 補缺口
   （`VOICE_*` 靜默時檔案可能比實際通話短）。
5. **Android 11 通話時螢幕要解鎖**，否則系統拒絕音訊擷取（上面有重試與備援）。
6. **Shizuku**：未 root 的手機每次重開機都要重新啟動；依賴 Shizuku 程序存活。
7. **網路電話**為實驗性：許多 App 禁止被擷取，各機型行為不一，預設關閉。
8. **未做**：匯入手機原廠撥號程式自己的通話錄音（非明確需求，且各廠牌格式不同）。
9. 無障礙服務＋通話錄音、Shizuku 都不符合 Google Play 政策，本 App 以側載為前提。
10. Android 12 以上，錄音中系統會顯示「麥克風使用中」指示；本 App 維持前景通知，不做任何隱藏。
11. **法律**：錄下他人的通話前，請確認所在地法律與對方同意的要求；許多地區須通知或取得對方同意。

### 實機測試步驟（建議照順序）

1. 先裝好 App、授權錄音與電話權限，開始錄音。
2. **Android 9 以下**：打一通電話 → 結束 → 錄音紀錄 → 「通話」，看標籤是雙方或僅本機端。
3. **Android 10**：設定 → 無障礙服務啟用 → 打電話測試（只會有本機端）。
4. **Android 11 以上**：安裝 Shizuku（Google Play 或 GitHub 發行頁）→ 開發人員選項開「無線偵錯」→ 在 Shizuku 內
   配對並啟動 → 設定 →「授權本 App 使用 Shizuku」→ **「測試輔助程式」應全部打 ✓** → 再打一通真的電話
   （Android 11 請保持螢幕解鎖）。
5. 任何一步失敗：設定 →「複製診斷報告」，貼給開發者。

### 本輪順帶修掉的問題

- 通話中有插播來電會把一通電話切成兩段，插播響鈴期間不算通話。
- 服務被系統重啟、或錄音器尚未就緒時通話已開始，通話開始指令可能被丟掉（導致整通沒標成通話）。
- 通話中停止再重新開始錄音，進行中的通話不會被接續（`lastCallState` 被錯誤重設）。
- 刪除／改名通話檔時，附註（涵蓋範圍）沒有一併清除／搬移，改名後會掉出「通話」分頁。
- 整通無聲而被刪除的通話檔，附註沒有一併清掉。

### 本輪驗證

- **編譯**：`verify/tools/run_tests.sh`——kotlinc 1.9.20＋android.jar(API 34)＋真實 kotlinx-coroutines＋手寫樁
  （`verify/tools/stubs/`）：**零錯誤、328 個 class**。樁只提供簽章，沒有 Android 行為。
- **單元測試**（純 JVM，不屬於 Gradle 建置）：
  - `verify/AllTests.kt`：緩衝、檔名、靜音、ADTS 等既有項目，**856,675 項、零失敗**。
  - `verify/CallRecTests.kt`：串流解析（任意切割、逐位元組、協定錯誤、停用）、PCM 轉換與重取樣（任意分塊輸出相同）、
    PTS 對齊（抖動、缺口、倒退、離譜 PTS、門檻邊界）、混音（晚到、過早、環繞、限幅）、端到端時間軸、
    來源規劃、探測窗口、學習紀錄（鎖定、到期、時鐘倒退）、來源鏈狀態機、混音管線、通道執行器
    （假程序／假 socket：連線重試、子程序提前死亡、逾時、停用、協定錯誤、中途停止、日誌節流）、
    防當機（持久化、壞資料）、診斷、通話附註：**3,109 項、零失敗**。
- **變異檢查**：對上述核心邏輯故意改壞 94 處（每次一處、單檔重編、重跑測試）。第一輪有 21 個存活，
  逐一檢視後補了測試（缺口門檻邊界、取樣四捨五入、離譜 PTS、負峰值、奇數長度、暫停到期邊界、
  離開通話區段、停止後不再交付等），**94 個中 93 個被抓到**；剩下 1 個
  （把來源鏈傳給 `windowMs` 的「學習旗標」從 `learnedFirst && index == 0` 改成 `learnedFirst`）
  經推理為等價變異——`windowMs` 內部本來就再檢查一次 `index == 0`。
- **沒有被測試涵蓋**：`CallController`、`AudioRecorderService` 的通話掛鉤、設定／歷史／主畫面 UI、
  `CallCaptureService`（shell 端）、`ShizukuBridge`。它們只經過編譯與逐行複查，**必須靠實機驗證**。
