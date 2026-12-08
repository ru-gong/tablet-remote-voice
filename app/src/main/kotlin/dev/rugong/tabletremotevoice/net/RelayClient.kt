// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.net

import dev.rugong.tabletremotevoice.protocol.IdentityVerdict
import dev.rugong.tabletremotevoice.protocol.RelayCodec
import dev.rugong.tabletremotevoice.protocol.RelayDecode
import dev.rugong.tabletremotevoice.protocol.RelayMessage
import dev.rugong.tabletremotevoice.protocol.RelayRole
import dev.rugong.tabletremotevoice.protocol.RelaySettings
import dev.rugong.tabletremotevoice.protocol.StreamCodec
import dev.rugong.tabletremotevoice.protocol.StreamMessage
import java.io.InputStream
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class RelayClient(
    private val settings: RelaySettings,
    private val installationId: ByteArray,
    private val onStatus: (String) -> Unit,
) {
    @Volatile
    var software: String = "未读取"

    @Volatile
    var verdict: IdentityVerdict = IdentityVerdict.UNSUPPORTED

    @Volatile
    private var running = false

    @Volatile
    private var connected = false

    private var thread: Thread? = null

    val isConnected: Boolean get() = connected

    fun start() {
        if (!running) running = true else return
        if (!settings.configured) {
            onStatus(settings.describe())
            running = false
            return
        }
        thread = Thread({ loop() }, "relay-client").also { it.start() }
    }

    fun sendVoice(message: StreamMessage) {
        if (!connected) return
        val bytes = RelayCodec.encode(RelayMessage.Data(StreamCodec.encode(message)))
        if (message is StreamMessage.Audio) outbound.offerAudio(bytes) else outbound.offerControl(bytes)
    }

    fun stop() {
        running = false
        connected = false
        thread?.interrupt()
        current?.let { runCatching { it.close() } }
    }

    @Volatile
    private var current: SSLSocket? = null

    @Volatile
    private var outbound = dev.rugong.tabletremotevoice.protocol.OutboundQueue()

    private fun loop() {
        var delay = 1_000L
        while (running) {
            try {
                connectOnce()
                delay = 1_000L
            } catch (ex: Exception) {
                connected = false
                if (running) onStatus("中继连接失败：${ex.message ?: "未知错误"}。不会改用记住的局域网地址。")
            }
            if (running) sleep(delay)
            delay = (delay * 2).coerceAtMost(15_000L)
        }
    }

    private fun connectOnce() {
        val socket = connectSocket()
        current = socket
        socket.soTimeout = 8_000
        val output = socket.getOutputStream()
        output.write(RelayCodec.encode(RelayMessage.Auth(RelayRole.TABLET, settings.token)))
        output.flush()
        val reader = FrameReader(socket.getInputStream())
        when (val reply = reader.next()) {
            is RelayMessage.AuthOk -> onStatus("已连上中继 ${settings.host}:${settings.port}。")
            is RelayMessage.AuthFail -> {
                onStatus("中继拒绝了令牌：${reply.reason}")
                socket.close()
                return
            }
            else -> {
                onStatus("中继没有接受令牌。")
                socket.close()
                return
            }
        }
        socket.soTimeout = 0
        val mine = dev.rugong.tabletremotevoice.protocol.OutboundQueue()
        outbound = mine
        connected = true
        val writer = Thread({ writeLoop(socket, mine) }, "relay-writer")
        writer.start()
        sendVoice(
            StreamMessage.Hello(
                verdict = verdict,
                installationId = installationId,
                gatewayMac = ByteArray(6),
                software = software.ifBlank { "未读取" },
                name = "平板遥控语音",
            ),
        )
        while (running && !socket.isClosed) {
            val message = reader.next() ?: break
            if (message is RelayMessage.Data) {
                when (val voice = StreamCodec.decodeOne(message.packet)) {
                    is dev.rugong.tabletremotevoice.protocol.FrameDecode.One -> {
                        val inner = voice.message
                        if (inner is StreamMessage.HelloAck) {
                            onStatus("Mac 已通过中继就绪，播放采样率 ${inner.playbackRate} Hz。")
                        }
                    }
                    else -> Unit
                }
            }
        }
        connected = false
        runCatching { socket.close() }
        writer.join(500)
    }

    private fun connectSocket(): SSLSocket {
        val factory = if (settings.certSha256.isBlank()) {
            SSLContext.getDefault().socketFactory
        } else {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf<TrustManager>(PinningTrust(settings.certSha256)), java.security.SecureRandom())
            context.socketFactory
        }
        val socket = factory.createSocket(settings.host, settings.port) as SSLSocket
        val params: SSLParameters = socket.sslParameters
        params.endpointIdentificationAlgorithm = if (settings.certSha256.isBlank()) "HTTPS" else null
        socket.sslParameters = params
        socket.tcpNoDelay = true
        socket.startHandshake()
        return socket
    }

    private fun writeLoop(socket: SSLSocket, mine: dev.rugong.tabletremotevoice.protocol.OutboundQueue) {
        try {
            val output = socket.getOutputStream()
            while (running && current === socket && !socket.isClosed) {
                val frame = mine.poll()
                if (frame == null) {
                    sleep(5)
                    continue
                }
                output.write(frame)
                output.flush()
            }
        } catch (_: Exception) {
            if (current === socket) {
                connected = false
                runCatching { socket.close() }
            }
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private class FrameReader(private val input: InputStream) {
        private var buffer = ByteArray(0)
        private val scratch = ByteArray(8192)
        fun next(): RelayMessage? {
            while (true) {
                when (val decoded = RelayCodec.decodeOne(buffer)) {
                    RelayDecode.Incomplete -> {
                        val n = input.read(scratch)
                        if (n < 0) return null
                        buffer += scratch.copyOf(n)
                    }
                    is RelayDecode.Invalid -> return null
                    is RelayDecode.One -> {
                        buffer = buffer.copyOfRange(decoded.consumed, buffer.size)
                        return decoded.message
                    }
                }
            }
        }
    }
}

private class PinningTrust(pinHex: String) : X509TrustManager {
    private val expected = pinHex.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }.lowercase()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val cert = chain?.firstOrNull() ?: throw CertificateException("没有证书")
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val actual = digest.joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
            throw CertificateException("证书指纹不匹配")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
