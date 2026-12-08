# SurveillanceAudioRecorder

### 連續不間斷的監控式錄音：只錄聲音、完整保存、即時串流收聽，Android 4.4 起幾乎所有裝置都能執行

![android](https://img.shields.io/badge/Android-4.4%2B-3ddc84) ![target](https://img.shields.io/badge/target%20SDK-34-555) ![kotlin](https://img.shields.io/badge/Kotlin-app-7f52ff) ![version](https://img.shields.io/badge/version-1.0.21-2ea44f)

**[功能](#功能)** · **[系統需求](#系統需求)** · **[取得與安裝](#取得與安裝)** · **[已知限制](#已知限制)** · **[文件](#文件)**

> [!NOTE]
> **亮點：Android 4.4（API 19）起的所有版本都支援，幾乎所有 Android 裝置都能執行。** 沒有原生程式碼、不綁處理器架構，舊手機也能拿來錄；編譯目標是 Android 14（API 34）。4.4 沒有資料夾選擇器，Wi-Fi 備份改寫到固定路徑，細節見[系統需求](#系統需求)。

---

## 介紹

一支只用麥克風的 Android 監控式錄音 App，**支援 Android 4.4（API 19）起的所有版本，幾乎所有 Android 裝置都能執行**。把手機放著，連續不間斷地錄，全程不錄影。下面依使用時會遇到的痛點，列出做法與實作位置（路徑相對於 `app/src/main/java/com/surveillance/audio/`）。

- **舊手機裝不了** — `minSdk 19`、multidex（API 19 沒有原生 multidex，相依函式庫加總會超過 64K 方法上限）；純 Kotlin／Java，沒有原生程式碼，不綁處理器架構；相依函式庫刻意選用仍支援 API 19 的版本（`app/build.gradle`）。API 19／20 的音訊編碼走專用的 MediaCodec 緩衝區路徑（`encoder/AacAudioEncoder.kt`）；4.4 沒有資料夾選擇器，備份改複製到固定的公開資料夾。
- **背景錄音被系統停掉** — 前台服務（`foregroundServiceType="microphone"`）加 `PARTIAL_WAKE_LOCK`（`AudioRecorderService.kt`）。廠商 ROM 仍可能悄悄結束程序，所以錄音期間每 15 分鐘由 WorkManager 喚醒看門狗，比對持久化旗標（應該在錄）和服務實際狀態，不一致就重啟；系統不讓背景重啟（Android 12 起的背景啟動限制、14 起的麥克風前台服務限制）時，改發通知，點一下繼續（`RecordingWatchdogWorker.kt`）。這是補救機制，不是保證：被深度休眠的 App，連看門狗也可能被延後。
- **想讓它常駐** — 第一次使用時請你把本 App 加入電池最佳化白名單（只問一次，`MainActivity.kt`），並內建 9 家廠牌的「自啟動」「後台運行」設定指引（`OemPowerGuide.kt`）。開機自啟動（選用，預設關閉）接 `BOOT_COMPLETED` 與部分廠牌的 QUICKBOOT；Android 14 起系統不讓背景啟動麥克風時，改發通知，點一下繼續（`BootReceiver.kt`）。
- **被打斷，漏掉最後一段** — 依時長切段存檔（`recorder/ChunkedAudioRecorder.kt`）；來電、電量過低、App 被滑掉、服務被系統回收時，當下那一段先存好。
- **想在區網即時聽** — 手機內建 NanoHTTPD 小型伺服器，提供 `http://手機IP:埠/live.aac?token=…`；權杖每次啟動重新產生，只接受本機、區網與私有位址的連線（`streaming/AudioStreamingServer.kt`）。
- **備份不能弄丟唯一一份** — 只在不計量的 Wi-Fi 備份：WorkManager 的 `UNMETERED` 條件不等於 Wi-Fi（乙太網路或被判定為不計量的行動網路也會通過），所以 Worker 內再確認一次連線型態；正在錄的檔案不傳（ADTS 還沒寫完）。重試記帳把「失敗」和「延後」分開，沒有嘗試傳輸的延後（非 Wi-Fi、檔案還在錄）不算失敗，另設寬鬆上限，所以一直連不上 Wi-Fi 不會被當成失敗而放棄備份（`upload/AudioUploadWorker.kt`、`upload/BackupRetryPolicy.kt`）。
- **錄音被自動清掉** — 預設存在音樂資料夾，不自動刪、不循環覆蓋；自動清理只作用於 App 私有暫存區（預設 30 天、2 GB，可選永不刪除），而且尚未備份完的檔案不會被清理（`StorageManager.kt`）。

## 功能

- **幾乎所有 Android 裝置都能執行** — 最低 Android 4.4（API 19），往後各版本都支援。純 Kotlin／Java，沒有原生程式碼，不綁處理器架構；相依函式庫刻意選用仍支援 API 19 的版本。
- **切段存檔** — 每 1、5、10、15、30、60 分鐘切一個檔；位元率 16k～256k，採樣率與單聲道可調。
- **中斷保護** — 來電、電量過低、App 被滑掉、服務被系統回收時，當下那一段都會先存好。
- **看門狗** — 錄音期間每 15 分鐘檢查一次：手機廠商的系統有沒有悄悄把錄音強制結束；結束了就嘗試重新啟動，系統不讓重啟時改發通知，點一下就能繼續。
- **開機自啟動（選用，預設關閉）** — 重開機後自動接著錄。Android 14 起系統不讓背景啟動麥克風時，改發通知，點一下就繼續。
- **區網即時串流** — 手機內建小型伺服器，在同一個區網用 `http://手機IP:埠/live.aac?token=…` 收聽。權杖每次啟動重新產生，而且只接受本機、區網與私有位址的連線，公開網路連進來的會被擋下。
- **Wi-Fi 備份** — 連上 Wi-Fi 才把新錄音複製到你選的資料夾（Google Drive、OneDrive、Dropbox 或本機任一資料夾，只要那個 App 支援 Android 的儲存空間存取框架）；行動網路不傳，不需要 API 金鑰。
- **重點擷取** — 按一下，把剛才那一段聲音另存成獨立檔案。
- **藍牙耳機麥克風** — 可選藍牙當收音來源，連線斷掉會自動降級。
- **通話錄音（選用）** — 需要 Shizuku；另有無障礙服務備援，只用來讓系統在通話中保留本 App 的麥克風錄音，不讀取畫面內容。
- **檔名與改名** — 檔名由類型、日期、時間、場次碼、段號、自訂名稱組成，順序自己調；錄音列表裡可以改單一檔案的名字，輸入時就會告訴你哪裡不能用。
- **可選擇常駐：省電設定引導** — 第一次使用時，會請你把本 App 加入電池最佳化的白名單（只問一次）；另外內建小米、華為、OPPO、vivo、Samsung、OnePlus、realme、Honor、ASUS 的設定指引，帶你找到「自啟動」「後台運行」這類開關，讓錄音不被系統停掉。
- **儲存位置自己選** — 音樂資料夾（預設）、自訂資料夾或 App 私有三選一。音樂與自訂資料夾裡的錄音，程式不會自動刪、不會循環覆蓋；只有 App 私有暫存區有自動清理（預設 30 天、2 GB，可選「永不刪除」「無限制」）。

## 系統需求

| 項目 | 需求 | 備註 |
|---|---|---|
| Android | **4.4（API 19）起，往後各版本都支援** | 編譯目標 Android 14（API 34）；Android 14 起的麥克風前台服務型別已處理 |
| Android 4.4 的差異 | 沒有資料夾選擇器，Wi-Fi 備份寫到固定的公開資料夾（要儲存權限）；無法指定錄音輸入裝置 | 藍牙麥克風在 4.4 改走系統的 SCO；其餘功能照常 |
| 權限 | 麥克風 | Android 13 以上要允許通知；建議把本 App 設成不受電池最佳化限制 |
| 其他權限 | 網路、Wi-Fi 狀態、開機啟動、讀取電話狀態、藍牙連線 | 分別給區網串流與備份、開機自動恢復、來電中斷保護、藍牙耳機用 |
| 通話錄音 | Android 11（API 30）以上，且要有 Shizuku | Shizuku 的函式庫只在 API 30 以上才會載入 |
| 從原始碼建置 | JDK 17、Android SDK 34（platform 34 與 build-tools 34.0.0） | 附 Gradle Wrapper；JDK 21 搭 Gradle 8.2 不能用 |

## 取得與安裝

這個 repo 沒有放 APK，要自己建置：

```sh
# 專案根目錄放 local.properties：sdk.dir=<Android SDK 路徑>
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

也可以用 Android Studio 開專案後 `Build → Build APK(s)`。Release 版要自備簽章。完整步驟與每項設定在哪裡：[BUILD_README.md](BUILD_README.md)。

## 已知限制

- **區網串流是明文 HTTP**：權杖與聲音在區網裡可以被監聽，不要在公共 Wi-Fi 上開。
- 各家廠牌對背景錄音的限制差很多，沒有辦法保證每支手機都能一整天不被系統停掉；請照 App 裡的省電設定引導操作。
- 備份只在連上不計量的 Wi-Fi 時進行。
- 錄到別人的聲音（尤其是通話）時，各地法律規定不同，使用前請先確認。

## 文件

| 想知道 | 看這份 |
|---|---|
| 怎麼建置、設定在哪、逐輪修正紀錄 | [BUILD_README.md](BUILD_README.md) |
| 建置指令、交付前檢查、已知的坑 | [CLAUDE.md](CLAUDE.md) |
| 驗證用的測試與模擬 | [`verify/`](verify) |
| 舊版壓縮檔（v2–v13、src-r5） | [`archive/`](archive) |
| 外部審查筆記（內容是否還成立，要對照目前版本） | [`docs/review-deepseek.txt`](docs/review-deepseek.txt) |
| 第三方授權（Shizuku API、scrcpy） | [`app/src/main/assets/THIRD_PARTY_NOTICES.txt`](app/src/main/assets/THIRD_PARTY_NOTICES.txt) |
