// SPDX-License-Identifier: GPL-3.0-only
// LAN framing between the tablet and the Mac. Audio stays in memory.

package dev.rugong.tabletremotevoice.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

object AudioRetention {
    const val persistsToDisk = false
}

enum class StreamType(val code: Int) {
    HELLO(1),
    HELLO_ACK(2),
    START(3),
    AUDIO(4),
    STOP(5),
    PING(6),
    PONG(7),
    KEYS(8),
    ;

    companion object {
        fun fromCode(code: Int): StreamType? = StreamType.entries.firstOrNull { it.code == code }
    }
}

enum class SinkKind(val code: Int) {
    OPEN_REMOTE_AUDIO(1),
    BLACKHOLE_2CH(2),
    ;

    companion object {
        fun fromCode(code: Int): SinkKind? = SinkKind.entries.firstOrNull { it.code == code }
    }
}

sealed interface StreamMessage {
    data class Hello(
        val verdict: IdentityVerdict,
        val installationId: ByteArray,
        val gatewayMac: ByteArray,
        val software: String,
        val name: String,
    ) : StreamMessage

    data class HelloAck(
        val receiverId: ByteArray,
        val playbackRate: Int,
        val sink: SinkKind,
    ) : StreamMessage

    data class Start(val atvvSession: Int, val sampleRate: Int, val channels: Int) : StreamMessage
    data class Audio(val sequence: Long, val sampleRate: Int, val channels: Int, val pcm: ShortArray) : StreamMessage
    data class Stop(val atvvSession: Int, val lastSequence: Long) : StreamMessage
    data class Keys(val events: List<MappedEvent>) : StreamMessage
    data object Ping : StreamMessage
    data object Pong : StreamMessage
}

sealed interface FrameDecode {
    data object Incomplete : FrameDecode
    data class Invalid(val reason: String) : FrameDecode
    data class One(val message: StreamMessage, val consumed: Int) : FrameDecode
}

object StreamCodec {
    const val MAGIC = 0x52435631
    const val VERSION = 1
    const val MAX_PAYLOAD = 16 * 1024
    const val MAX_SAMPLES = 2048
    private const val HEADER = 12

    fun encode(message: StreamMessage): ByteArray = frame(typeOf(message), payload(message))

    fun decodeOne(buffer: ByteArray): FrameDecode {
        if (buffer.size < HEADER) return FrameDecode.Incomplete
        val header = ByteBuffer.wrap(buffer, 0, HEADER).order(ByteOrder.BIG_ENDIAN)
        val magic = header.int
        if (magic != MAGIC) return FrameDecode.Invalid("magic")
        val version = header.get().toInt() and 0xFF
        val typeCode = header.get().toInt() and 0xFF
        header.short // reserved
        val length = header.int
        if (version != VERSION) return FrameDecode.Invalid("version")
        if (length < 0 || length > MAX_PAYLOAD) return FrameDecode.Invalid("length")
        if (buffer.size < HEADER + length) return FrameDecode.Incomplete
        val type = StreamType.fromCode(typeCode) ?: return FrameDecode.Invalid("type")
        val body = buffer.copyOfRange(HEADER, HEADER + length)
        val message = try {
            decodePayload(type, body)
        } catch (ex: IllegalArgumentException) {
            return FrameDecode.Invalid(ex.message ?: "payload")
        }
        return FrameDecode.One(message, HEADER + length)
    }

    private fun typeOf(message: StreamMessage): StreamType = when (message) {
        is StreamMessage.Hello -> StreamType.HELLO
        is StreamMessage.HelloAck -> StreamType.HELLO_ACK
        is StreamMessage.Start -> StreamType.START
        is StreamMessage.Audio -> StreamType.AUDIO
        is StreamMessage.Stop -> StreamType.STOP
        is StreamMessage.Keys -> StreamType.KEYS
        StreamMessage.Ping -> StreamType.PING
        StreamMessage.Pong -> StreamType.PONG
    }

    private fun payload(message: StreamMessage): ByteArray = when (message) {
        is StreamMessage.Hello -> {
            val software = message.software.toByteArray(StandardCharsets.UTF_8)
            val name = message.name.toByteArray(StandardCharsets.UTF_8)
            require(message.installationId.size == 16)
            require(message.gatewayMac.size == 6)
            require(software.size in 1..32)
            require(name.size in 1..64)
            val buf = ByteBuffer.allocate(1 + 1 + 16 + 6 + 1 + software.size + 2 + name.size).order(ByteOrder.BIG_ENDIAN)
            buf.put(1)
            buf.put(verdictCode(message.verdict))
            buf.put(message.installationId)
            buf.put(message.gatewayMac)
            buf.put(software.size.toByte())
            buf.put(software)
            buf.putShort(name.size.toShort())
            buf.put(name)
            buf.array()
        }
        is StreamMessage.HelloAck -> {
            require(message.receiverId.size == 16)
            require(message.playbackRate == 16_000 || message.playbackRate == 44_100 || message.playbackRate == 48_000)
            val buf = ByteBuffer.allocate(1 + 16 + 4 + 1).order(ByteOrder.BIG_ENDIAN)
            buf.put(2)
            buf.put(message.receiverId)
            buf.putInt(message.playbackRate)
            buf.put(message.sink.code.toByte())
            buf.array()
        }
        is StreamMessage.Start -> {
            require(message.sampleRate == Atvv.SAMPLE_RATE && message.channels == 1)
            val buf = ByteBuffer.allocate(1 + 4 + 2).order(ByteOrder.BIG_ENDIAN)
            buf.put(message.atvvSession.toByte())
            buf.putInt(message.sampleRate)
            buf.putShort(message.channels.toShort())
            buf.array()
        }
        is StreamMessage.Audio -> {
            require(message.sampleRate == Atvv.SAMPLE_RATE && message.channels == 1)
            require(message.pcm.size in 1..MAX_SAMPLES)
            val buf = ByteBuffer.allocate(4 + 4 + 2 + 2 + message.pcm.size * 2).order(ByteOrder.BIG_ENDIAN)
            buf.putInt(message.sequence.toInt())
            buf.putInt(message.sampleRate)
            buf.putShort(message.channels.toShort())
            buf.putShort(message.pcm.size.toShort())
            for (sample in message.pcm) buf.putShort(sample)
            buf.array()
        }
        is             StreamMessage.Stop -> {
            val buf = ByteBuffer.allocate(1 + 4).order(ByteOrder.BIG_ENDIAN)
            buf.put(message.atvvSession.toByte())
            buf.putInt(message.lastSequence.toInt())
            buf.array()
        }
        is StreamMessage.Keys -> {
            require(message.events.size in 1..12)
            val buf = ByteBuffer.allocate(1 + message.events.size * 6).order(ByteOrder.BIG_ENDIAN)
            buf.put(message.events.size.toByte())
            message.events.forEach { event ->
                buf.put(if (event.kind == MappedKind.KEYBOARD) 1 else 2)
                buf.put(if (event.down) 1 else 0)
                buf.putShort(event.code.toShort())
                buf.putShort(event.flags.toShort())
            }
            buf.array()
        }
        StreamMessage.Ping, StreamMessage.Pong -> ByteArray(0)
    }

    private fun decodePayload(type: StreamType, body: ByteArray): StreamMessage {
        val buf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        return when (type) {
            StreamType.HELLO -> {
                require(body.size >= 1 + 1 + 16 + 6 + 1 + 1 + 2 + 1)
                val role = buf.get().toInt() and 0xFF
                require(role == 1) { "role" }
                val verdict = verdictFrom(buf.get().toInt() and 0xFF)
                val id = ByteArray(16).also { buf.get(it) }
                val mac = ByteArray(6).also { buf.get(it) }
                val softwareLen = buf.get().toInt() and 0xFF
                require(softwareLen in 1..32 && buf.remaining() >= softwareLen + 2) { "software" }
                val software = ByteArray(softwareLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
                val nameLen = buf.short.toInt() and 0xFFFF
                require(nameLen in 1..64 && buf.remaining() == nameLen) { "name" }
                val name = ByteArray(nameLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
                StreamMessage.Hello(verdict, id, mac, software, name)
            }
            StreamType.HELLO_ACK -> {
                require(body.size == 1 + 16 + 4 + 1)
                val role = buf.get().toInt() and 0xFF
                require(role == 2) { "role" }
                val id = ByteArray(16).also { buf.get(it) }
                val rate = buf.int
                require(rate == 16_000 || rate == 44_100 || rate == 48_000) { "rate" }
                val sink = SinkKind.fromCode(buf.get().toInt() and 0xFF) ?: throw IllegalArgumentException("sink")
                StreamMessage.HelloAck(id, rate, sink)
            }
            StreamType.START -> {
                require(body.size == 7)
                val session = buf.get().toInt() and 0xFF
                val rate = buf.int
                val channels = buf.short.toInt() and 0xFFFF
                require(rate == Atvv.SAMPLE_RATE && channels == 1) { "format" }
                StreamMessage.Start(session, rate, channels)
            }
            StreamType.AUDIO -> {
                require(body.size >= 12)
                val sequence = buf.int.toLong() and 0xFFFFFFFFL
                val rate = buf.int
                val channels = buf.short.toInt() and 0xFFFF
                val count = buf.short.toInt() and 0xFFFF
                require(rate == Atvv.SAMPLE_RATE && channels == 1) { "format" }
                require(count in 1..MAX_SAMPLES && buf.remaining() == count * 2) { "samples" }
                val pcm = ShortArray(count) { buf.short }
                StreamMessage.Audio(sequence, rate, channels, pcm)
            }
            StreamType.STOP -> {
                require(body.size == 5)
                val session = buf.get().toInt() and 0xFF
                val last = buf.int.toLong() and 0xFFFFFFFFL
                StreamMessage.Stop(session, last)
            }
            StreamType.KEYS -> {
                require(body.isNotEmpty())
                val count = buf.get().toInt() and 0xFF
                require(count in 1..12 && body.size == 1 + count * 6)
                val events = List(count) {
                    val kind = when (buf.get().toInt() and 0xFF) {
                        1 -> MappedKind.KEYBOARD
                        2 -> MappedKind.SYSTEM
                        else -> throw IllegalArgumentException("key kind")
                    }
                    val down = when (buf.get().toInt() and 0xFF) {
                        1 -> true
                        0 -> false
                        else -> throw IllegalArgumentException("key edge")
                    }
                    val code = buf.short.toInt() and 0xFFFF
                    val flags = buf.short.toInt() and 0xFFFF
                    MappedEvent(kind, down, code, flags)
                }
                StreamMessage.Keys(events)
            }
            StreamType.PING -> {
                require(body.isEmpty())
                StreamMessage.Ping
            }
            StreamType.PONG -> {
                require(body.isEmpty())
                StreamMessage.Pong
            }
        }
    }

    private fun frame(type: StreamType, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD)
        val buf = ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(MAGIC)
        buf.put(VERSION.toByte())
        buf.put(type.code.toByte())
        buf.putShort(0)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    private fun verdictCode(verdict: IdentityVerdict): Byte = when (verdict) {
        IdentityVerdict.ACCEPTED -> 1
        IdentityVerdict.DIAGNOSTIC_A707 -> 2
        IdentityVerdict.REJECTED_A707 -> 3
        IdentityVerdict.UNSUPPORTED -> 4
    }

    private fun verdictFrom(code: Int): IdentityVerdict = when (code) {
        1 -> IdentityVerdict.ACCEPTED
        2 -> IdentityVerdict.DIAGNOSTIC_A707
        3 -> IdentityVerdict.REJECTED_A707
        4 -> IdentityVerdict.UNSUPPORTED
        else -> throw IllegalArgumentException("verdict")
    }
}

object DiscoveryCodec {
    const val GROUP = "239.255.42.31"
    const val PORT = 47731
    const val PROBE = 16
    const val BEACON = 17
    private const val HEADER = 31

    data class Packet(
        val type: Int,
        val gatewayMac: ByteArray,
        val tcpPort: Int,
        val id: ByteArray,
        val name: String,
    )

    fun encode(packet: Packet): ByteArray {
        require(packet.type == PROBE || packet.type == BEACON)
        require(packet.gatewayMac.size == 6)
        require(packet.id.size == 16)
        require(packet.tcpPort in 0..65535)
        val name = packet.name.toByteArray(StandardCharsets.UTF_8)
        require(name.size in 1..64)
        val buf = ByteBuffer.allocate(HEADER + name.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(StreamCodec.MAGIC)
        buf.put(StreamCodec.VERSION.toByte())
        buf.put(packet.type.toByte())
        buf.put(packet.gatewayMac)
        buf.putShort(packet.tcpPort.toShort())
        buf.put(packet.id)
        buf.put(name.size.toByte())
        buf.put(name)
        return buf.array()
    }

    fun decode(bytes: ByteArray): Packet? {
        if (bytes.size < HEADER) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if (buf.int != StreamCodec.MAGIC) return null
        if ((buf.get().toInt() and 0xFF) != StreamCodec.VERSION) return null
        val type = buf.get().toInt() and 0xFF
        if (type != PROBE && type != BEACON) return null
        val mac = ByteArray(6).also { buf.get(it) }
        val port = buf.short.toInt() and 0xFFFF
        val id = ByteArray(16).also { buf.get(it) }
        val nameLen = buf.get().toInt() and 0xFF
        if (nameLen !in 1..64 || buf.remaining() != nameLen) return null
        val name = ByteArray(nameLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
        return Packet(type, mac, port, id, name)
    }
}

class OutboundQueue(private val capacity: Int = 48) {
    private class Item(val control: Boolean, val bytes: ByteArray)
    private val items = ArrayDeque<Item>()
    var droppedAudio: Int = 0
        private set

    @Synchronized
    fun offerAudio(bytes: ByteArray) {
        if (items.size >= capacity) {
            droppedAudio++
            return
        }
        items.addLast(Item(false, bytes))
    }

    @Synchronized
    fun offerControl(bytes: ByteArray) {
        while (items.size >= capacity) {
            val audioIndex = items.indexOfFirst { !it.control }
            if (audioIndex >= 0) {
                items.removeAt(audioIndex)
                droppedAudio++
            } else {
                items.removeFirst()
            }
        }
        items.addLast(Item(true, bytes))
    }

    @Synchronized
    fun poll(): ByteArray? = items.removeFirstOrNull()?.bytes

    val size: Int @Synchronized get() = items.size
}
