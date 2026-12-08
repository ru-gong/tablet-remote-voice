// SPDX-License-Identifier: GPL-3.0-only
// Press-to-start / press-to-stop for Typeless.
// The chord is Control+Option+Shift+F19. Fn is never synthesized.
// Pre-roll until the cue wait ends, then a short silence tail, then the stop tap.
// The bounded pre-roll idea follows the GPL-3.0-only Typeless session in
// OpenRemoteAssistant, which adapted it from remote-mic-app.

package dev.rugong.tabletremotevoice.protocol

enum class MacKey(val virtualKey: Int) {
    CONTROL(0x3B),
    OPTION(0x3A),
    SHIFT(0x38),
    F19(0x50),
}

data class SyntheticKey(
    val code: MacKey,
    val down: Boolean,
    val control: Boolean,
    val option: Boolean,
    val shift: Boolean,
    val function: Boolean = false,
)

object TypelessChord {
    fun press(): List<SyntheticKey> = listOf(
        key(MacKey.CONTROL, true, control = true, option = false, shift = false),
        key(MacKey.OPTION, true, control = true, option = true, shift = false),
        key(MacKey.SHIFT, true, control = true, option = true, shift = true),
        key(MacKey.F19, true, control = true, option = true, shift = true),
    )

    fun release(): List<SyntheticKey> = listOf(
        key(MacKey.F19, false, control = true, option = true, shift = true),
        key(MacKey.SHIFT, false, control = true, option = true, shift = false),
        key(MacKey.OPTION, false, control = true, option = false, shift = false),
        key(MacKey.CONTROL, false, control = false, option = false, shift = false),
    )

    private fun key(code: MacKey, down: Boolean, control: Boolean, option: Boolean, shift: Boolean) =
        SyntheticKey(code, down, control, option, shift, function = false)
}

data class TypelessTiming(
    val tapMillis: Long = 80,
    val cueWaitMillis: Long = 450,
    val silenceTailMillis: Long = 250,
    val outputCushionMillis: Long = 80,
    val maxPreRollSamples: Int = 80_000,
)

interface SampleRateConverter {
    fun process(input: ShortArray): ShortArray
    fun flush(): ShortArray
    fun reset()
}

class StreamingResampler(private val from: Int, private val to: Int) : SampleRateConverter {
    private var inputCount = 0L
    private var produced = 0L
    private var firstIndex = 0L
    private val samples = ArrayDeque<Int>()

    override fun process(input: ShortArray): ShortArray {
        if (input.isEmpty()) return ShortArray(0)
        if (from == to) {
            inputCount += input.size
            produced += input.size
            return input.copyOf()
        }
        for (sample in input) {
            samples.addLast(sample.toInt())
            inputCount++
        }
        return pull(flushing = false)
    }

    override fun flush(): ShortArray {
        if (from == to || inputCount == 0L) return ShortArray(0)
        return pull(flushing = true)
    }

    override fun reset() {
        inputCount = 0
        produced = 0
        firstIndex = 0
        samples.clear()
    }

    private fun pull(flushing: Boolean): ShortArray {
        val target = if (flushing) inputCount * to / from else Long.MAX_VALUE
        val out = ArrayList<Short>()
        while (produced < target) {
            val srcNum = produced * from.toLong()
            val i = srcNum / to
            val frac = srcNum % to
            if (!flushing && i + 1 >= inputCount && frac != 0L) break
            if (!flushing && i >= inputCount) break
            if (flushing && i >= inputCount) break
            val a = sampleAt(minOf(i, inputCount - 1))
            val b = sampleAt(minOf(i + 1, inputCount - 1))
            val value = a + (b - a) * frac / to
            out += value.toInt().coerceIn(-32_768, 32_767).toShort()
            produced++
            while (samples.size > 2 && firstIndex + 1 < i) {
                samples.removeFirst()
                firstIndex++
            }
        }
        return out.toShortArray()
    }

    private fun sampleAt(absolute: Long): Long {
        val index = (absolute - firstIndex).toInt()
        check(index in samples.indices) { "resampler missed sample $absolute" }
        return samples[index].toLong()
    }
}

sealed interface SessionEffect {
    data class Keys(val keys: List<SyntheticKey>) : SessionEffect
    class Pcm(val samples: ShortArray) : SessionEffect {
        override fun equals(other: Any?): Boolean = other is Pcm && samples.contentEquals(other.samples)
        override fun hashCode(): Int = samples.contentHashCode()
    }
}

enum class TypelessPhase { IDLE, TAPPING_START, WAITING_CUE, PLAYING, TAILING, TAPPING_STOP }

/**
 * Virtual-clock session. Call [pushTime] to fire scheduled key and audio edges.
 * Not thread-safe; the Mac side drives it from one queue.
 */
class TypelessPressSession(
    private val timing: TypelessTiming = TypelessTiming(),
    private val outputRate: Int = 48_000,
    private val converter: SampleRateConverter = StreamingResampler(Atvv.SAMPLE_RATE, outputRate),
) {
    var phase: TypelessPhase = TypelessPhase.IDLE
        private set
    private var now = 0L
    private var generation = 0
    private var preRoll = ShortArray(0)
    private var remoteEnded = false
    private var pendingSamples = ShortArray(0)
    private var pendingEnded = false
    private var hasPending = false
    private val alarms = mutableListOf<Alarm>()

    private class Alarm(val due: Long, val generation: Int, val fire: (due: Long) -> List<SessionEffect>)

    fun remoteStart(): List<SessionEffect> = when (phase) {
        TypelessPhase.IDLE -> beginSession(ShortArray(0), alreadyEnded = false)
        TypelessPhase.TAILING, TypelessPhase.TAPPING_STOP -> {
            if (!hasPending) {
                hasPending = true
                pendingSamples = ShortArray(0)
                pendingEnded = false
            }
            emptyList()
        }
        else -> emptyList()
    }

    fun remoteStop(): List<SessionEffect> = when (phase) {
        TypelessPhase.IDLE -> emptyList()
        TypelessPhase.TAPPING_START, TypelessPhase.WAITING_CUE -> {
            remoteEnded = true
            emptyList()
        }
        TypelessPhase.PLAYING -> beginTail(from = now)
        TypelessPhase.TAILING, TypelessPhase.TAPPING_STOP -> {
            remoteEnded = true
            emptyList()
        }
    }

    fun audio(samples: ShortArray): List<SessionEffect> {
        if (samples.isEmpty()) return emptyList()
        if (hasPending && phase != TypelessPhase.IDLE) {
            pendingSamples = appendCap(pendingSamples, samples)
            return emptyList()
        }
        return when (phase) {
            TypelessPhase.TAPPING_START, TypelessPhase.WAITING_CUE -> {
                preRoll = appendCap(preRoll, samples)
                emptyList()
            }
            TypelessPhase.PLAYING -> emitPcm(converter.process(samples))
            else -> emptyList()
        }
    }

    fun pushTime(deltaMs: Long): List<SessionEffect> {
        require(deltaMs >= 0)
        now += deltaMs
        return drain()
    }

    fun abandon(): List<SessionEffect> {
        val was = phase
        generation++
        alarms.clear()
        phase = TypelessPhase.IDLE
        preRoll = ShortArray(0)
        hasPending = false
        pendingSamples = ShortArray(0)
        remoteEnded = false
        converter.reset()
        if (was == TypelessPhase.IDLE) return emptyList()
        val effects = mutableListOf<SessionEffect>()
        if (was == TypelessPhase.TAPPING_START || was == TypelessPhase.TAPPING_STOP) {
            effects += SessionEffect.Keys(TypelessChord.release())
        }
        if (was != TypelessPhase.IDLE) {
            effects += SessionEffect.Keys(TypelessChord.press())
            effects += SessionEffect.Keys(TypelessChord.release())
        }
        return effects
    }

    private fun beginSession(preloaded: ShortArray, alreadyEnded: Boolean): List<SessionEffect> {
        generation++
        val gen = generation
        converter.reset()
        phase = TypelessPhase.TAPPING_START
        preRoll = preloaded
        remoteEnded = alreadyEnded
        schedule(timing.tapMillis, gen, from = now) { due -> releaseStart(gen, due) }
        return listOf(SessionEffect.Keys(TypelessChord.press()))
    }

    private fun releaseStart(gen: Int, due: Long): List<SessionEffect> {
        if (phase != TypelessPhase.TAPPING_START || generation != gen) return emptyList()
        phase = TypelessPhase.WAITING_CUE
        schedule(timing.cueWaitMillis, gen, from = due) { playDue -> enterPlaying(gen, playDue) }
        return listOf(SessionEffect.Keys(TypelessChord.release()))
    }

    private fun enterPlaying(gen: Int, due: Long): List<SessionEffect> {
        if (phase != TypelessPhase.WAITING_CUE || generation != gen) return emptyList()
        phase = TypelessPhase.PLAYING
        val buffered = preRoll
        preRoll = ShortArray(0)
        val effects = mutableListOf<SessionEffect>()
        effects += emitPcm(converter.process(buffered))
        if (remoteEnded) effects += beginTail(from = due)
        return effects
    }

    private fun beginTail(from: Long): List<SessionEffect> {
        phase = TypelessPhase.TAILING
        val gen = generation
        val flushed = converter.flush()
        val silenceCount = (timing.silenceTailMillis * outputRate / 1000L).toInt()
        val silence = ShortArray(silenceCount)
        schedule(timing.silenceTailMillis + timing.outputCushionMillis, gen, from = from) { due ->
            beginStopTap(gen, due)
        }
        return emitPcm(flushed + silence)
    }

    private fun beginStopTap(gen: Int, due: Long): List<SessionEffect> {
        if (phase != TypelessPhase.TAILING || generation != gen) return emptyList()
        phase = TypelessPhase.TAPPING_STOP
        schedule(timing.tapMillis, gen, from = due) { finish(gen) }
        return listOf(SessionEffect.Keys(TypelessChord.press()))
    }

    private fun finish(gen: Int): List<SessionEffect> {
        if (phase != TypelessPhase.TAPPING_STOP || generation != gen) return emptyList()
        phase = TypelessPhase.IDLE
        remoteEnded = false
        converter.reset()
        val effects = mutableListOf<SessionEffect>(SessionEffect.Keys(TypelessChord.release()))
        if (hasPending) {
            val samples = pendingSamples
            val ended = pendingEnded
            hasPending = false
            pendingSamples = ShortArray(0)
            effects += beginSession(samples, ended)
        }
        return effects
    }

    private fun schedule(delay: Long, gen: Int, from: Long, block: (due: Long) -> List<SessionEffect>) {
        alarms += Alarm(from + delay, gen, block)
    }

    private fun drain(): List<SessionEffect> {
        val out = mutableListOf<SessionEffect>()
        while (true) {
            val next = alarms
                .filter { it.generation == generation && it.due <= now }
                .minByOrNull { it.due } ?: break
            alarms.remove(next)
            out += next.fire(next.due)
        }
        alarms.removeAll { it.generation != generation && it.due <= now }
        return out
    }

    private fun emitPcm(samples: ShortArray): List<SessionEffect> =
        if (samples.isEmpty()) emptyList() else listOf(SessionEffect.Pcm(samples))

    private fun appendCap(existing: ShortArray, more: ShortArray): ShortArray {
        val combined = existing + more
        if (combined.size <= timing.maxPreRollSamples) return combined
        return combined.copyOfRange(combined.size - timing.maxPreRollSamples, combined.size)
    }
}

object PlaybackRate {
    fun supported(rate: Int): Boolean = rate == 16_000 || rate == 44_100 || rate == 48_000
}
