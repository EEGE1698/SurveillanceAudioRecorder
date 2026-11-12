package com.surveillance.audio.storage

import android.content.Context
import com.surveillance.audio.encoder.AacAudioEncoder
import simctl.Sim
import java.io.File

object PublishQueue {
    fun submitStopThenClose(context: Context, encoder: AacAudioEncoder, file: File) {
        encoder.stop()
        Sim.published.add(file)
    }
}
