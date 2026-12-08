// SPDX-License-Identifier: GPL-3.0-only
// Device names and UIDs match OpenRemoteAudio.driver when that driver is
// already installed. This code never selects the system default input or output.

package dev.rugong.tabletremotevoice.protocol

data class AudioEndpoint(
    val uid: String,
    val name: String,
    val inputChannels: Int,
    val outputChannels: Int,
)

sealed interface SinkChoice {
    data class OpenRemoteAudio(
        val outputUid: String,
        val inputUid: String,
        val inputName: String,
    ) : SinkChoice

    data class BlackHole2ch(val outputUid: String, val name: String) : SinkChoice
    data object Missing : SinkChoice
}

object VirtualMic {
    const val OPEN_REMOTE_INPUT_UID = "OpenRemoteAudio_UID"
    const val OPEN_REMOTE_OUTPUT_UID = "OpenRemoteAudio_2_UID"
    const val OPEN_REMOTE_INPUT_NAME = "遥控器麦克风"
    const val OPEN_REMOTE_OUTPUT_NAME = "遥控器麦克风（内部输出）"
    const val BLACKHOLE_UID = "BlackHole2ch_UID"
    const val BLACKHOLE_NAME = "BlackHole 2ch"

    fun select(devices: List<AudioEndpoint>): SinkChoice {
        val input = devices.firstOrNull { it.uid == OPEN_REMOTE_INPUT_UID && it.inputChannels > 0 }
        val output = devices.firstOrNull { it.uid == OPEN_REMOTE_OUTPUT_UID && it.outputChannels > 0 }
        if (input != null && output != null && input.name == OPEN_REMOTE_INPUT_NAME) {
            return SinkChoice.OpenRemoteAudio(output.uid, input.uid, input.name)
        }
        val blackHole = devices.firstOrNull {
            it.outputChannels > 0 && (it.uid == BLACKHOLE_UID || it.name == BLACKHOLE_NAME)
        }
        if (blackHole != null) return SinkChoice.BlackHole2ch(blackHole.uid, blackHole.name)
        return SinkChoice.Missing
    }
}

object SystemAudioPolicy {
    const val mayChangeDefaultInput = false
    const val mayChangeDefaultOutput = false
    val forbiddenSelectors = setOf("dIn ", "dOut", "sOut")
}
