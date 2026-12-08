// SPDX-License-Identifier: GPL-3.0-only
// RC003-MS ATVV constants, capability layouts, hold state machine and
// high-nibble-first IMA ADPCM decoder. Reimplemented from
// https://github.com/ru-gong/OpenRemoteAssistant (GPL-3.0-only), which
// adapted the decoder from nijez/open-voice-bridge.

package dev.rugong.tabletremotevoice.protocol

object ShellLink {
    /**
     * Loopback TCP. The app listens and the uid-2000 helper connects.
     * An abstract unix socket is denied: shell cannot connectto untrusted_app.
     * Bind this address only. Never 0.0.0.0.
     */
    const val HOST = "127.0.0.1"
    const val PORT = 14764
}

object Atvv {
    const val SERVICE_UUID = "ab5e0001-5a21-4f05-bc7d-af01f617b664"
    const val TRANSMIT_UUID = "ab5e0002-5a21-4f05-bc7d-af01f617b664"
    const val AUDIO_UUID = "ab5e0003-5a21-4f05-bc7d-af01f617b664"
    const val CONTROL_UUID = "ab5e0004-5a21-4f05-bc7d-af01f617b664"

    val GET_CAPS = byteArrayOf(0x0A, 1, 0, 0, 3, 3)
    val MIC_OPEN = byteArrayOf(0x0C, 0)

    const val SAMPLE_RATE = 16_000
    const val FRAME_BYTES = 120
    const val SAMPLES_PER_FRAME = 240

    private val supportedCapabilities = listOf(
        byteArrayOf(0x0B, 1, 0, 0, 3, 0, 120, 0, 0),
        byteArrayOf(0x0B, 1, 0, 2, 3, 0, 120, 0, 0),
    )

    fun micClose(session: Int): ByteArray = byteArrayOf(0x0D, session.toByte())

    fun validCapabilities(data: ByteArray): Boolean {
        if (data.size != 9) return false
        return supportedCapabilities.any { it.contentEquals(data) }
    }
}

/**
 * Android's GattService marks every handle under this service as restricted.
 * registerForNotification and descriptor writes then throw BLUETOOTH_PRIVILEGED.
 * A normal app cannot be granted that permission. Identity reads use DIS and still work.
 */
object AtvvSubscribe {
    const val RESTRICTED_NOTE = Atvv.SERVICE_UUID
    const val subscribing = "身份已通过，正在订阅遥控器麦克风。"
    const val cccdWithoutLocalRegister =
        "已向遥控器写入通知开关，但系统没有允许本应用注册通知。若按住语音键仍无反应，就是系统把通知拦住了。"

    data class FailurePlan(val refreshAndRetry: Boolean, val message: String)

    fun isPrivilegedDenial(message: String?): Boolean =
        message?.contains("BLUETOOTH_PRIVILEGED") == true

    fun afterFailure(attempt: Int, privileged: Boolean): FailurePlan {
        if (!privileged) {
            return FailurePlan(false, "订阅遥控器语音通知失败。身份已经读到，但通知没有订上。")
        }
        return FailurePlan(
            false,
            "这台系统不允许普通应用订阅遥控器语音服务 AB5E0001（BLUETOOTH_PRIVILEGED）。清缓存、重连、断开系统 HID 都不能持久生效，系统会把 HOGP 立刻接回去。点「改用平板麦克风」后，同一个语音键改用平板麦克风把声音送进 Typeless。UU 在前台时要先打开无障碍服务，否则收不到这个键。",
        )
    }
}

enum class VoiceSource { REMOTE_ATVV, TABLET_MIC, NONE }

enum class TalkEdge { START, STOP }

object VoiceInput {
    fun source(atvvReady: Boolean, fallbackEnabled: Boolean): VoiceSource = when {
        atvvReady -> VoiceSource.REMOTE_ATVV
        fallbackEnabled -> VoiceSource.TABLET_MIC
        else -> VoiceSource.NONE
    }

    /** F5 from the remote starts or stops the tablet mic only after ATVV subscription is impossible. */
    fun talkEdge(
        keyCode: Int,
        keyUp: Boolean,
        repeatCount: Int,
        fromRemote: Boolean,
        source: VoiceSource,
    ): TalkEdge? {
        if (source != VoiceSource.TABLET_MIC || !fromRemote || keyCode != HidPolicy.KEYCODE_F5 || repeatCount > 0) {
            return null
        }
        return if (keyUp) TalkEdge.STOP else TalkEdge.START
    }
}

class VoiceProtocolException(message: String) : Exception(message)

class VoiceHandshake(private val audioEnabled: Boolean) {
    enum class Channel { CONTROL, AUDIO }

    private val confirmed = mutableSetOf<Channel>()
    var capabilitiesRequested: Boolean = false
        private set

    val notificationsReady: Boolean
        get() = Channel.CONTROL in confirmed && (!audioEnabled || Channel.AUDIO in confirmed)

    /** Returns true only on the transition that should send GET_CAPS. */
    fun confirm(channel: Channel): Boolean {
        if (channel == Channel.AUDIO && !audioEnabled) return false
        confirmed += channel
        if (notificationsReady && !capabilitiesRequested) {
            capabilitiesRequested = true
            return true
        }
        return false
    }
}

class AudioReceipt {
    var frames: Int = 0
        private set
    var samples: Int = 0
        private set
    private var token: Long = 0
    private var active = false

    val deadlineToken: Long? get() = if (active) token else null

    fun resetHold() {
        frames = 0
        samples = 0
        active = false
        token++
    }

    fun startStreaming() {
        active = true
        token++
    }

    /** Returns true for the first enqueued frame of a hold. */
    fun enqueued(sampleCount: Int): Boolean {
        if (!active || sampleCount <= 0) return false
        val first = frames == 0
        frames++
        samples += sampleCount
        token++
        return first
    }

    fun end() {
        active = false
        token++
    }

    fun shouldTimeout(expected: Long): Boolean = active && token == expected
}

enum class HoldKind {
    BUTTON, BEGIN_HOLD, OPEN_MICROPHONE, STREAM_STARTED, STREAM_ENDED, CLOSE_MICROPHONE, FAILURE
}

data class VoiceHoldAction(
    val kind: HoldKind,
    val buttonDown: Boolean = false,
    val session: Int = 0,
    val failureMessage: String? = null,
) {
    companion object {
        fun button(down: Boolean) = VoiceHoldAction(HoldKind.BUTTON, buttonDown = down)
        val beginHold = VoiceHoldAction(HoldKind.BEGIN_HOLD)
        val openMicrophone = VoiceHoldAction(HoldKind.OPEN_MICROPHONE)
        val streamStarted = VoiceHoldAction(HoldKind.STREAM_STARTED)
        val streamEnded = VoiceHoldAction(HoldKind.STREAM_ENDED)
        fun closeMicrophone(session: Int) = VoiceHoldAction(HoldKind.CLOSE_MICROPHONE, session = session)
        fun failure(message: String) = VoiceHoldAction(HoldKind.FAILURE, failureMessage = message)
    }
}

/**
 * Physical press is hold-to-talk. Release always returns to idle.
 * A duplicate START for the same session does not reset the decoder.
 */
class VoiceHold(private val audioEnabled: Boolean) {
    var held: Boolean = false
        private set
    var streaming: Boolean = false
        private set
    var sessionId: Int = 0
        private set
    var microphoneMayBeOpen: Boolean = false
        private set

    fun control(data: ByteArray): List<VoiceHoldAction> {
        if (data.isEmpty() || data.size > 64) {
            return listOf(VoiceHoldAction.failure("语音控制报告异常。"))
        }
        return when (data[0].toInt() and 0xFF) {
            0x08 -> onPress()
            0x04 -> onStart(data)
            0x00 -> onRelease()
            else -> emptyList()
        }
    }

    private fun onPress(): List<VoiceHoldAction> {
        if (held) return emptyList()
        held = true
        val result = mutableListOf(VoiceHoldAction.button(true), VoiceHoldAction.beginHold)
        if (audioEnabled) {
            microphoneMayBeOpen = true
            result += VoiceHoldAction.openMicrophone
        }
        return result
    }

    private fun onStart(data: ByteArray): List<VoiceHoldAction> {
        if (data.size < 4 || (data[2].toInt() and 0xFF) != 2) {
            microphoneMayBeOpen = true
            if (data.size >= 4) sessionId = data[3].toInt() and 0xFF
            return listOf(VoiceHoldAction.failure("遥控器语音编码或会话标识异常。"))
        }
        val session = data[3].toInt() and 0xFF
        if (streaming) {
            // A.7.0.6 on Android has sent a second AUDIO_START (04 00 02 00)
            // after the first (04 03 02 07). Keep the mic open and remember the
            // latest session id for MIC_CLOSE. Do not reset the decoder.
            sessionId = session
            return emptyList()
        }
        val actions = mutableListOf<VoiceHoldAction>()
        if (!held) {
            held = true
            actions += VoiceHoldAction.button(true)
            actions += VoiceHoldAction.beginHold
        }
        val needOpen = audioEnabled && !microphoneMayBeOpen
        sessionId = session
        microphoneMayBeOpen = true
        streaming = true
        if (needOpen) actions += VoiceHoldAction.openMicrophone
        if (audioEnabled) actions += VoiceHoldAction.streamStarted
        return actions
    }

    private fun onRelease(): List<VoiceHoldAction> {
        if (!held && !microphoneMayBeOpen) return emptyList()
        val close = microphoneMayBeOpen
        val oldSession = sessionId
        held = false
        streaming = false
        microphoneMayBeOpen = false
        sessionId = 0
        val release = mutableListOf(VoiceHoldAction.button(false), VoiceHoldAction.streamEnded)
        if (close) release += VoiceHoldAction.closeMicrophone(oldSession)
        return release
    }
}

/** Bytes that arrive before START, capped so a stuck remote cannot grow without bound. */
class EarlyAudioBuffer(private val maxBytes: Int = 1_920) {
    private var data = ByteArray(0)
    val size: Int get() = data.size

    fun append(chunk: ByteArray): Boolean {
        if (chunk.size > 4_096 || data.size + chunk.size > maxBytes) return false
        data += chunk
        return true
    }

    fun take(): ByteArray {
        val copy = data
        data = ByteArray(0)
        return copy
    }
}

class VoicePcm {
    private val decoder = ImaAdpcmDecoder()
    private var pending = ByteArray(0)
    private var pendingSync: Pair<Int, Int>? = null
    var sampleCount: Int = 0
        private set
    val pendingCount: Int get() = pending.size

    fun synchronize(data: ByteArray) {
        if (data.size < 7 || data.size > 64 || data[0] != 0x0A.toByte() || (data[6].toInt() and 0xFF) > 88) {
            throw VoiceProtocolException("invalid sync")
        }
        pending = ByteArray(0)
        val raw = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val predictor = if (raw and 0x8000 != 0) raw - 65536 else raw
        pendingSync = predictor to (data[6].toInt() and 0xFF)
    }

    fun decode(data: ByteArray): List<ShortArray> {
        if (data.size > 4_096) throw VoiceProtocolException("invalid packet")
        val frames = mutableListOf<ShortArray>()
        if (pending.isEmpty() && data.size >= Atvv.FRAME_BYTES) {
            var offset = 0
            while (data.size - offset >= Atvv.FRAME_BYTES) {
                frames += takeFrame(data.copyOfRange(offset, offset + Atvv.FRAME_BYTES))
                offset += Atvv.FRAME_BYTES
            }
            pending = data.copyOfRange(offset, data.size)
            return frames
        }
        pending += data
        var consumed = 0
        while (pending.size - consumed >= Atvv.FRAME_BYTES) {
            frames += takeFrame(pending.copyOfRange(consumed, consumed + Atvv.FRAME_BYTES))
            consumed += Atvv.FRAME_BYTES
        }
        if (consumed > 0) pending = pending.copyOfRange(consumed, pending.size)
        return frames
    }

    private fun takeFrame(frame: ByteArray): ShortArray {
        applySync()
        val next = sampleCount.toLong() + Atvv.SAMPLES_PER_FRAME
        if (next > Int.MAX_VALUE) throw VoiceProtocolException("sample count overflow")
        sampleCount = next.toInt()
        return decoder.decode(frame)
    }

    private fun applySync() {
        val sync = pendingSync ?: return
        decoder.reset(sync.first, sync.second)
        pendingSync = null
    }
}

class ImaAdpcmDecoder {
    private var predictor = 0
    private var stepIndex = 0

    fun reset(value: Int = 0, index: Int = 0) {
        predictor = value.coerceIn(-32_768, 32_767)
        stepIndex = index.coerceIn(0, 88)
    }

    fun decode(bytes: ByteArray): ShortArray {
        val result = ShortArray(bytes.size * 2)
        var i = 0
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            result[i++] = nibble(b shr 4)
            result[i++] = nibble(b and 15)
        }
        return result
    }

    private fun nibble(value: Int): Short {
        val step = STEPS[stepIndex]
        var delta = step shr 3
        if (value and 1 != 0) delta += step shr 2
        if (value and 2 != 0) delta += step shr 1
        if (value and 4 != 0) delta += step
        val signed = if (value and 8 != 0) -delta else delta
        predictor = (predictor + signed).coerceIn(-32_768, 32_767)
        stepIndex = (stepIndex + INDICES[value and 7]).coerceIn(0, 88)
        return predictor.toShort()
    }

    companion object {
        val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88,
            97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
            1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
            27086, 29794, 32767,
        )
        val INDICES = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
    }
}
