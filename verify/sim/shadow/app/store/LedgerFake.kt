package com.surveillance.audio.storage

import android.content.Context
import simctl.Sim

/** 測試替身：只記「誰登記了、誰被忘記」，不碰 JSON／SharedPreferences。 */
object RecordingLedger {
    fun markRecording(context: Context, path: String, sessionTag: String) {
        Sim.ledger[path] = sessionTag
        Sim.ledgerEvents.add("mark:$path")
    }

    fun forget(context: Context, path: String) {
        Sim.ledger.remove(path)
        Sim.ledgerEvents.add("forget:$path")
    }
}
