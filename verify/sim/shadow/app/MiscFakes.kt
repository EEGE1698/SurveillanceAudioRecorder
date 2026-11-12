package com.surveillance.audio.callrec

import android.content.Context
import simctl.Sim

object CallNotifier {
    fun helperNotReady(ctx: Context, st: ShizukuBridge.State) { Sim.notifications.add("helperNotReady:" + st.name) }
    fun guardSuspended(ctx: Context) { Sim.notifications.add("guardSuspended") }
}

object CallAccessibility {
    @Volatile var connected = false
    fun isEnabled(ctx: Context): Boolean = Sim.a11yEnabled
    fun openSettings(ctx: Context) {}
}
