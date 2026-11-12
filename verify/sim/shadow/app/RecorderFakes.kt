package com.surveillance.audio.recorder

import com.surveillance.audio.callrec.ChainRequest
import simctl.Sim

class ChunkedAudioRecorder {
    enum class State { IDLE, RECORDING, PAUSED }
    @Volatile var currentState = State.RECORDING

    fun onCallBegin(chain: ChainRequest? = null) {
        Sim.recorderCalls.add("begin:" + (chain?.candidates?.joinToString(">") { it.id } ?: "none") +
            (if (chain != null) " incoming=${chain.incoming} learned=${chain.learnedFirst}" else ""))
    }
    fun onCallEnd() { Sim.recorderCalls.add("end") }
}
