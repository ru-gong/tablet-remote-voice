// SPDX-License-Identifier: GPL-3.0-only
// Application-level relay. Both clients dial out. Audio is forwarded in memory only.

package dev.rugong.tabletremotevoice.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

enum class RelayRole { TABLET, MAC }

data class RelaySettings(
    val host: String = "",
    val port: Int = RelayCodec.DEFAULT_PORT,
    val token: String = "",
    val certSha256: String = "",
) {
    val configured: Boolean
        get() = host.isNotBlank() && token.isNotBlank() && port in 1..65535

    fun describe(): String = if (!configured) {
        "中继未配置。离开当前局域网后无法把语音送到 Mac。" +
            "示例地址 ${RelayCodec.EXAMPLE_HOST}:${RelayCodec.DEFAULT_PORT}，令牌自己保管，不要写进仓库。"
    } else {
        "中继 $host:$port 已填写。蜂窝和 VPN 走这条出站连接，不走记住的 192.168.0.x。"
    }
}

object RelayLiveness {
    /** A write that is still blocked after this long is a half-open relay socket. */
    const val WRITE_STALL_MS = 12_000L
    const val PROBE_INTERVAL_MS = 10_000L
    const val RETRY_STATUS = "中继没有响应，正在重连。"

    fun writeStalled(writeStartedAtMs: Long, nowMs: Long): Boolean =
        writeStartedAtMs > 0L && nowMs - writeStartedAtMs >= WRITE_STALL_MS
}

object RelayPolicy {
    const val persistsToDisk = false

    /** The relay has nowhere to store audio. Forwarding is socket to socket. */
    fun audioSink(): String? = null
}

enum class AudioPath { LAN, RELAY, NONE }

object PathChoice {
    fun choose(lanConnected: Boolean, relayConnected: Boolean, transport: LinkTransport): AudioPath {
        if (transport == LinkTransport.CELLULAR || transport == LinkTransport.VPN) {
            return if (relayConnected) AudioPath.RELAY else AudioPath.NONE
        }
        if (lanConnected && (transport == LinkTransport.WIFI || transport == LinkTransport.ETHERNET)) {
            return AudioPath.LAN
        }
        if (relayConnected) return AudioPath.RELAY
        return AudioPath.NONE
    }
}

sealed interface RelayMessage {
    data class Auth(val role: RelayRole, val token: String) : RelayMessage
    data class AuthOk(val role: RelayRole) : RelayMessage
    data class AuthFail(val reason: String) : RelayMessage
    data class Data(val packet: ByteArray) : RelayMessage
}

sealed interface RelayDecode {
    data object Incomplete : RelayDecode
    data class Invalid(val reason: String) : RelayDecode
    data class One(val message: RelayMessage, val consumed: Int) : RelayDecode
}

object RelayCodec {
    const val MAGIC = 0x524C5931
    const val VERSION = 1
    const val DEFAULT_PORT = 47631
    /** Example production address. Clients do not dial it unless the user saves it. */
    const val EXAMPLE_HOST = "47.107.156.105"
    const val MAX_PAYLOAD = 20 * 1024
    private const val HEADER = 12

    fun encode(message: RelayMessage): ByteArray = frame(typeOf(message), payload(message))

    fun decodeOne(buffer: ByteArray): RelayDecode {
        if (buffer.size < HEADER) return RelayDecode.Incomplete
        val header = ByteBuffer.wrap(buffer, 0, HEADER).order(ByteOrder.BIG_ENDIAN)
        if (header.int != MAGIC) return RelayDecode.Invalid("magic")
        val version = header.get().toInt() and 0xFF
        val type = header.get().toInt() and 0xFF
        header.short
        val length = header.int
        if (version != VERSION) return RelayDecode.Invalid("version")
        if (length < 0 || length > MAX_PAYLOAD) return RelayDecode.Invalid("length")
        if (buffer.size < HEADER + length) return RelayDecode.Incomplete
        val body = buffer.copyOfRange(HEADER, HEADER + length)
        val message = try {
            decodePayload(type, body)
        } catch (ex: IllegalArgumentException) {
            return RelayDecode.Invalid(ex.message ?: "payload")
        }
        return RelayDecode.One(message, HEADER + length)
    }

    fun tokenMatches(expected: String, presented: String): Boolean {
        if (expected.isEmpty() || presented.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            presented.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun typeOf(message: RelayMessage): Int = when (message) {
        is RelayMessage.Auth -> 1
        is RelayMessage.AuthOk -> 2
        is RelayMessage.AuthFail -> 3
        is RelayMessage.Data -> 4
    }

    private fun payload(message: RelayMessage): ByteArray = when (message) {
        is RelayMessage.Auth -> {
            val token = message.token.toByteArray(StandardCharsets.UTF_8)
            require(token.size in 1..128)
            byteArrayOf(roleCode(message.role)) + token
        }
        is RelayMessage.AuthOk -> byteArrayOf(roleCode(message.role))
        is RelayMessage.AuthFail -> {
            val reason = message.reason.toByteArray(StandardCharsets.UTF_8)
            require(reason.size in 1..80)
            reason
        }
        is RelayMessage.Data -> {
            require(message.packet.size in 12..MAX_PAYLOAD)
            require(message.packet.copyOfRange(0, 4).contentEquals(byteArrayOf(0x52, 0x43, 0x56, 0x31)))
            message.packet
        }
    }

    private fun decodePayload(type: Int, body: ByteArray): RelayMessage = when (type) {
        1 -> {
            require(body.size in 2..129) { "auth" }
            RelayMessage.Auth(roleFrom(body[0].toInt() and 0xFF), body.copyOfRange(1, body.size).toString(StandardCharsets.UTF_8))
        }
        2 -> {
            require(body.size == 1) { "ok" }
            RelayMessage.AuthOk(roleFrom(body[0].toInt() and 0xFF))
        }
        3 -> {
            require(body.size in 1..80) { "fail" }
            RelayMessage.AuthFail(body.toString(StandardCharsets.UTF_8))
        }
        4 -> {
            require(body.size >= 12 && body.copyOfRange(0, 4).contentEquals(byteArrayOf(0x52, 0x43, 0x56, 0x31))) { "data" }
            RelayMessage.Data(body)
        }
        else -> throw IllegalArgumentException("type")
    }

    private fun roleCode(role: RelayRole): Byte = when (role) {
        RelayRole.TABLET -> 1
        RelayRole.MAC -> 2
    }

    private fun roleFrom(code: Int): RelayRole = when (code) {
        1 -> RelayRole.TABLET
        2 -> RelayRole.MAC
        else -> throw IllegalArgumentException("role")
    }

    private fun frame(type: Int, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD)
        val buf = ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(MAGIC)
        buf.put(VERSION.toByte())
        buf.put(type.toByte())
        buf.putShort(0)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }
}

sealed interface RoomEffect {
    data class Reject(val reason: String) : RoomEffect
    data class Accept(val role: RelayRole, val replaced: Boolean) : RoomEffect
    data class Forward(val to: RelayRole, val packet: ByteArray) : RoomEffect
    data object DropNoPeer : RoomEffect
}

/**
 * One shared token, one tablet and one Mac. No accounts and no audio storage.
 */
class RelayRoom(private val expectedToken: String) {
    private val present = mutableSetOf<RelayRole>()
    var dropped: Int = 0
        private set

    fun admit(role: RelayRole, token: String): RoomEffect {
        if (!RelayCodec.tokenMatches(expectedToken, token)) {
            return RoomEffect.Reject("令牌不正确。")
        }
        val replaced = role in present
        present += role
        return RoomEffect.Accept(role, replaced)
    }

    fun forward(from: RelayRole, packet: ByteArray): RoomEffect {
        if (from !in present) return RoomEffect.Reject("尚未通过令牌。")
        val peer = when (from) {
            RelayRole.TABLET -> RelayRole.MAC
            RelayRole.MAC -> RelayRole.TABLET
        }
        if (peer !in present) {
            dropped += 1
            return RoomEffect.DropNoPeer
        }
        return RoomEffect.Forward(peer, packet)
    }

    fun leave(role: RelayRole) {
        present -= role
    }

    fun paired(): Boolean = RelayRole.TABLET in present && RelayRole.MAC in present
}
