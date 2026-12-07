# 監聽錄音器（com.surveillance.audio）— 給 Claude Code 的工作說明

這個專案的 APK 一律在 Claude Code 裡建置。這份檔案把「怎麼建、怎麼驗、有哪些陷阱」留在倉庫裡，
讓每一個新對話都從同一個起點開始，不必重新摸索，也不要再各自分出一條線。

## 唯一的家

- 這個倉庫的 `main` 就是目前的原始碼，版本見 `app/build.gradle`。
- 不要另開倉庫、分支或標籤體系，也不要拿舊的 zip 當底：要改就改 `main`。
- 歷史：v15 之後曾分成兩條線——「1.0.x 線」（實機驗證過的穩定性修正，最後到 1.0.18）與「v20 線」
  （通話錄音、改名、黑色介面）。v21 起已合併成一條，合併提交的兩個父提交就是那兩條線。
- `archive/` 是舊版打包檔，只供對照，不要從那裡開工。

## 建置

- 需要 JDK 17 與 Android SDK 34（platform 34 + build-tools 34.0.0）。系統若是 JDK 21，Gradle 8.2 不能用。
- 專案根目錄放一個 `local.properties`：`sdk.dir=<Android SDK 路徑>`（已被 .gitignore 排除）。
- 指令（Git Bash）：

  ```
  export JAVA_HOME=<JDK17 路徑>
  export ANDROID_HOME=<Android SDK 路徑>
  sh ./gradlew --no-daemon --console=plain -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8" clean assembleDebug
  ```

- `-Pkotlin.compiler.execution.strategy=in-process` 不能省：Kotlin daemon 的 RMI 失敗會造成一整牆假的
  「Unresolved reference」。
- 交付用的 APK 一律 `clean assembleDebug`：增量建置會在 APK 裡留下數 MB 的死空間。
- 輸出在 `app/build/outputs/apk/debug/app-debug.apk`，用本機的 debug 金鑰簽章。手機上已裝的版本是同一把
  debug 金鑰簽的，所以只要 `versionCode` 比手機上的大就能直接覆蓋安裝；每次交付都要遞增
  `versionCode` 與 `versionName`。
- 背景執行的指令，結束碼可能只是最後一行的結束碼：以 log 裡的 `BUILD SUCCESSFUL` / `BUILD FAILED` 為準。

## 交付前必跑（綠色建置不夠）

曾經有一版「建置成功、但一開 App 就閃退」（版面的 `<Button>` 被程式轉型成 `MaterialButton`），
使用者因此白白損失時間。所以：

1. `sh ./gradlew ... testDebugUnitTest`：Robolectric 啟動冒煙測試（`app/src/test/.../smoke/`），模擬
   Android 10 與 14。第一次會下載約 255MB 的模擬 Android 映像，之後約 1～2 分鐘。
2. widget 型別對照：在專案根目錄跑 `python -I verify/tools/typecheck.py .`（要用 UTF-8：`PYTHONUTF8=1`）。
   每個 `findViewById<T>(R.id.x)` 的 T 要等於、或是版面元件類別的父類別。
   在 `Theme.MaterialComponents.*.Bridge` 主題下，`<Button>` 會變成 AppCompatButton，**不是** MaterialButton。
   做這種檢查的程式自己也要驗證：拿已知會壞的版本跑一次必須報錯，掃到 0 個檔案要視為失敗。
3. `aapt2 dump badging`（versionCode／versionName）與 `apksigner verify --print-certs`（簽章指紋要和上一版相同）。
4. 誠實說明哪些東西沒有在實機上驗證。不要動使用者的手機：ADB 只讀，安裝、啟動 App、改設定一律先問。

## 已知的坑

- `NotificationCompat.setForegroundServiceBehavior` 需要 androidx.core 1.7.0，專案固定在 1.6.0，加了會編譯失敗。
- 相依套件版本刻意固定在仍支援 minSdk 19 的舊版（見 `app/build.gradle` 註解），不要順手升級。
- 用 PowerShell 的 `Get-Content` / `Set-Content` 改 UTF-8 原始碼會弄壞編碼與換行；用編輯工具或 Python。
- 掃描或解壓外部的 zip 時，每個 zip 放進自己全新的空資料夾，不要在裡面執行腳本。
- 暫存目錄（scratchpad）可能被系統清掉一部分，裡面的 git 複本會缺物件；要用就重新從來源取得。
