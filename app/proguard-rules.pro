# ProGuard
-keepattributes *Annotation*

# 通話錄音（第十八輪）：Shizuku 以類別名稱反射建立 UserService，並由 shell 程序載入，不可被混淆或移除
-keep class com.surveillance.audio.callrec.CallCaptureService { *; }
-keep class com.surveillance.audio.callrec.CallAccessibilityService { *; }
-keep class rikka.shizuku.** { *; }
