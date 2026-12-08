// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.relay

import dev.rugong.tabletremotevoice.protocol.RelayCodec
import dev.rugong.tabletremotevoice.protocol.RelayDecode
import dev.rugong.tabletremotevoice.protocol.RelayMessage
import dev.rugong.tabletremotevoice.protocol.RelayPolicy
import dev.rugong.tabletremotevoice.protocol.RelayRole
import dev.rugong.tabletremotevoice.protocol.RelayRoom
import dev.rugong.tabletremotevoice.protocol.RoomEffect
import java.io.InputStream
import java.net.InetSocketAddress
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class RelayServer(
    token: String,
    private val keyStore: KeyStore,
    private val keyPassword: CharArray,
    private val bindHost: String = "127.0.0.1",
    private val requestedPort: Int = 0,
) {
    private val room = RelayRoom(token)
    private val sockets = mutableMapOf<RelayRole, SSLSocket>()
    private val lock = Any()
    private var listener: SSLServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile var running = false
        private set

    val port: Int get() = listener?.localPort ?: -1

    fun start() {
        check(RelayPolicy.audioSink() == null)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, keyPassword)
        val context = SSLContext.getInstance("TLS")
        context.init(kmf.keyManagers, null, null)
        val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
        server.enabledProtocols = server.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        server.needClientAuth = false
        server.reuseAddress = true
        server.bind(InetSocketAddress(bindHost, requestedPort))
        listener = server
        running = true
        acceptThread = Thread({
            while (running) {
                try {
                    val socket = server.accept() as SSLSocket
                    socket.tcpNoDelay = true
                    Thread({ serve(socket) }, "relay-client").apply { isDaemon = true }.start()
                } catch (_: Exception) {
                    if (!running) return@Thread
                }
            }
        }, "relay-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try {
            listener?.close()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            sockets.values.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }

    private fun serve(socket: SSLSocket) {
        var role: RelayRole? = null
        try {
            socket.soTimeout = 5_000
            val reader = FrameReader(socket.getInputStream())
            val output = socket.getOutputStream()
            val first = reader.next() ?: run {
                write(output, RelayMessage.AuthFail("需要先发送令牌。"))
                return
            }
            val auth = first as? RelayMessage.Auth ?: run {
                write(output, RelayMessage.AuthFail("第一帧必须是令牌。"))
                return
            }
            val effect = synchronized(lock) { room.admit(auth.role, auth.token) }
            when (effect) {
                is RoomEffect.Reject -> {
                    write(output, RelayMessage.AuthFail(effect.reason))
                    return
                }
                is RoomEffect.Accept -> {
                    role = effect.role
                    synchronized(lock) {
                        sockets.remove(effect.role)?.let { runCatching { it.close() } }
                        sockets[effect.role] = socket
                    }
                    write(output, RelayMessage.AuthOk(effect.role))
                }
                else -> return
            }
            socket.soTimeout = 0
            while (running) {
                val message = reader.next() ?: break
                when (message) {
                    is RelayMessage.Data -> {
                        val forward = synchronized(lock) { room.forward(role, message.packet) }
                        when (forward) {
                            is RoomEffect.Forward -> {
                                val peer = synchronized(lock) { sockets[forward.to] }
                                if (peer == null) {
                                    synchronized(lock) { room.leave(forward.to) }
                                } else {
                                    try {
                                        write(peer.getOutputStream(), RelayMessage.Data(forward.packet))
                                    } catch (_: Exception) {
                                        synchronized(lock) {
                                            sockets.remove(forward.to)
                                            room.leave(forward.to)
                                        }
                                    }
                                }
                            }
                            is RoomEffect.Reject -> {
                                write(output, RelayMessage.AuthFail(forward.reason))
                                return
                            }
                            RoomEffect.DropNoPeer -> Unit
                            else -> Unit
                        }
                    }
                    is RelayMessage.Auth -> write(output, RelayMessage.AuthFail("已经完成认证。"))
                    else -> write(output, RelayMessage.AuthFail("不接受的帧。"))
                }
            }
        } catch (_: Exception) {
        } finally {
            if (role != null) {
                synchronized(lock) {
                    if (sockets[role] === socket) {
                        sockets.remove(role)
                        room.leave(role)
                    }
                }
            }
            runCatching { socket.close() }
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
                    is RelayDecode.Invalid -> throw IllegalArgumentException(decoded.reason)
                    is RelayDecode.One -> {
                        buffer = buffer.copyOfRange(decoded.consumed, buffer.size)
                        return decoded.message
                    }
                }
            }
        }
    }

    private fun write(output: java.io.OutputStream, message: RelayMessage) {
        output.write(RelayCodec.encode(message))
        output.flush()
    }
}
