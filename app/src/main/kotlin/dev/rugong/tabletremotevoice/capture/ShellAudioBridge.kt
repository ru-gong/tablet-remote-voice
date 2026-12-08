// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.capture

import dev.rugong.tabletremotevoice.protocol.FrameDecode
import dev.rugong.tabletremotevoice.protocol.ShellLink
import dev.rugong.tabletremotevoice.protocol.StreamCodec
import dev.rugong.tabletremotevoice.protocol.StreamMessage
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Listens on 127.0.0.1 only. SELinux denies shell connectto on this app's
 * abstract unix socket. The uid-2000 helper connects over loopback TCP and
 * sends the same RCV1 frames the app already forwards to the Mac.
 */
class ShellAudioBridge(
    private val onHello: (software: String) -> Unit,
    private val onStart: () -> Unit,
    private val onPcm: (ShortArray) -> Unit,
    private val onStop: () -> Unit,
    private val onGone: () -> Unit,
) {
    @Volatile
    private var running = false
    private var server: ServerSocket? = null
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            while (running) {
                try {
                    val listening = ServerSocket()
                    listening.reuseAddress = true
                    listening.bind(InetSocketAddress(loopback(), ShellLink.PORT), 1)
                    server = listening
                    while (running) {
                        val client = listening.accept()
                        if (!client.inetAddress.isLoopbackAddress) {
                            client.close()
                            continue
                        }
                        client.tcpNoDelay = true
                        readClient(client)
                        onGone()
                    }
                } catch (_: IOException) {
                    if (running) {
                        onGone()
                        Thread.sleep(300)
                    }
                }
            }
        }, "shell-audio").also { it.start() }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        thread?.interrupt()
    }

    private fun readClient(client: Socket) {
        client.use { socket ->
            val input = socket.inputStream
            var buffer = ByteArray(0)
            val scratch = ByteArray(8192)
            while (running) {
                when (val decoded = StreamCodec.decodeOne(buffer)) {
                    FrameDecode.Incomplete -> {
                        val count = input.read(scratch)
                        if (count < 0) return
                        buffer += scratch.copyOf(count)
                    }
                    is FrameDecode.Invalid -> return
                    is FrameDecode.One -> {
                        buffer = buffer.copyOfRange(decoded.consumed, buffer.size)
                        when (val message = decoded.message) {
                            is StreamMessage.Hello -> onHello(message.software)
                            is StreamMessage.Start -> onStart()
                            is StreamMessage.Audio -> onPcm(message.pcm)
                            is StreamMessage.Stop -> onStop()
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

private fun loopback(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
