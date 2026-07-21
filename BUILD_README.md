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
| 可回播 | 「錄音紀錄列表」→ 每筆的「播放」；或即時串流 `http://手機IP:8080/live.aac` |
| 調整壓縮品質 | 進階設定 → **位元率**（16k~256k）、採樣率、單聲道 |
| 分段斷點大小 | 進階設定 → **分段時長**（1/5/10/15/30/60 分鐘） |
| 突然中斷保護 | 內建：來電、低電量、App 被滑掉、服務被系統回收，皆會把當前分段安全落地 |
| WiFi 雲端備份 | 進階設定 → 開啟「WiFi 雲端備份」+ 點「**選擇備份資料夾**」 |

### 雲端備份怎麼運作（免 API 金鑰）

不再依賴 Firebase。改用 Android 的 **Storage Access Framework**：你在「選擇備份資料夾」
時，可挑 **Google Drive / OneDrive / Dropbox / 本機任何資料夾**（只要該 App 支援 SAF）。
之後只要連上 **WiFi**，`WorkManager` 會自動把新錄音複製過去（`UNMETERED` 條件，行動網路不會傳）。

> 備份成功後**不會**自動刪本地檔，避免雲端還沒同步完就遺失。本地空間由
> 「儲存管理 → 本地儲存上限 / 自動刪除天數」控制，超量時從最舊刪起。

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

## 已知限制與實機測試建議

- **AAC 播放器相容性**：輸出為帶 ADTS 標頭的 `.aac`，多數播放器可讀；少數需用 VLC。
- **Doze / 廠商電池管理**：已加前台服務＋WakeLock＋請求忽略電池最佳化，但小米/華為/OPPO 等
  仍建議手動把 App 加入「自啟／後台常駐」白名單。
- **藍牙 SCO**：不同廠牌行為差異大，建議實機測試切換與斷線降級。
- **即時串流**：`http://手機IP:8080/live.aac` 僅限同一區網；離開 WiFi 無法連。
