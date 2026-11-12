package com.surveillance.audio

import android.content.Context

/** 用程式碼建構畫面時的小工具（對話框都是程式碼建構，不依賴還沒在實機 inflate 過的 XML）。 */
object Ui {
    fun dp(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()
}
