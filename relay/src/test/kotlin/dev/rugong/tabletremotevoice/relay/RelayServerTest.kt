// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.relay

import dev.rugong.tabletremotevoice.protocol.RelayCodec
import dev.rugong.tabletremotevoice.protocol.RelayDecode
import dev.rugong.tabletremotevoice.protocol.RelayMessage
import dev.rugong.tabletremotevoice.protocol.RelayPolicy
import dev.rugong.tabletremotevoice.protocol.RelayRole
import dev.rugong.tabletremotevoice.protocol.StreamCodec
import dev.rugong.tabletremotevoice.protocol.StreamMessage
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class RelayServerTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun rejectsUnauthenticatedAndForwardsPairedTalk() {
        val password = "test-pass".toCharArray()
        val storeFile = temp.resolve("relay.p12")
        generateStore(storeFile, password)
        val store = loadStore(storeFile, password)
        val server = RelayServer("desk-token", store, password, "127.0.0.1", 0)
        server.start()
        try {
            val trust = trustContext(store)
            val mac = Client(open(trust, server.port))
            mac.send(RelayMessage.Auth(RelayRole.MAC, "desk-token"))
            assertTrue(mac.read() is RelayMessage.AuthOk)

            val stranger = Client(open(trust, server.port))
            stranger.send(RelayMessage.Data(StreamCodec.encode(StreamMessage.Start(1, 16_000, 1))))
            assertTrue(stranger.read() is RelayMessage.AuthFail)
            assertEquals(null, mac.readQuiet())

            val wrong = Client(open(trust, server.port))
            wrong.send(RelayMessage.Auth(RelayRole.TABLET, "other"))
            assertTrue(wrong.read() is RelayMessage.AuthFail)

            val tablet = Client(open(trust, server.port))
            tablet.send(RelayMessage.Auth(RelayRole.TABLET, "desk-token"))
            assertTrue(tablet.read() is RelayMessage.AuthOk)

            val start = StreamCodec.encode(StreamMessage.Start(7, 16_000, 1))
            val audio = StreamCodec.encode(StreamMessage.Audio(1, 16_000, 1, shortArrayOf(9, 8)))
            val stop = StreamCodec.encode(StreamMessage.Stop(7, 1))
            tablet.send(RelayMessage.Data(start))
            tablet.send(RelayMessage.Data(audio))
            tablet.send(RelayMessage.Data(stop))

            assertArrayEquals(start, (mac.read() as RelayMessage.Data).packet)
            assertArrayEquals(audio, (mac.read() as RelayMessage.Data).packet)
            assertArrayEquals(stop, (mac.read() as RelayMessage.Data).packet)

            val ack = StreamCodec.encode(
                StreamMessage.HelloAck(ByteArray(16) { 1 }, 48_000, dev.rugong.tabletremotevoice.protocol.SinkKind.OPEN_REMOTE_AUDIO),
            )
            mac.send(RelayMessage.Data(ack))
            assertArrayEquals(ack, (tablet.read() as RelayMessage.Data).packet)

            assertFalse(RelayPolicy.persistsToDisk)
            assertNull(RelayPolicy.audioSink())
            val leftovers = Files.walk(temp).use { paths ->
                paths.filter { Files.isRegularFile(it) }
                    .map { it.fileName.toString() }
                    .toList()
            }
            assertTrue(leftovers.none { it.endsWith(".wav") || it.endsWith(".pcm") || it.endsWith(".raw") })
        } finally {
            server.stop()
        }
    }

    private fun generateStore(file: Path, password: CharArray) {
        val process = ProcessBuilder(
            "keytool", "-genkeypair",
            "-alias", "relay",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "3",
            "-storetype", "PKCS12",
            "-keystore", file.toString(),
            "-storepass", String(password),
            "-keypass", String(password),
            "-dname", "CN=localhost",
            "-noprompt",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        check(process.waitFor() == 0) { output }
    }

    private fun trustContext(store: KeyStore): SSLContext {
        val trust = KeyStore.getInstance("PKCS12")
        trust.load(null, null)
        val cert = store.getCertificate("relay") as X509Certificate
        trust.setCertificateEntry("relay", cert)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(trust)
        return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
    }

    private fun open(context: SSLContext, port: Int): SSLSocket {
        val socket = context.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
        val params = socket.sslParameters
        params.endpointIdentificationAlgorithm = null
        socket.sslParameters = params
        socket.soTimeout = 4_000
        socket.startHandshake()
        return socket
    }

    private class Client(val socket: SSLSocket) {
        private var buffer = ByteArray(0)
        private val scratch = ByteArray(8192)

        fun send(message: RelayMessage) {
            socket.getOutputStream().write(RelayCodec.encode(message))
            socket.getOutputStream().flush()
        }

        fun read(): RelayMessage {
            socket.soTimeout = 4_000
            return next()!!
        }

        fun readQuiet(): RelayMessage? {
            socket.soTimeout = 400
            return try {
                next()
            } catch (_: java.net.SocketTimeoutException) {
                null
            }
        }

        private fun next(): RelayMessage? {
            val input = socket.getInputStream()
            while (true) {
                when (val decoded = RelayCodec.decodeOne(buffer)) {
                    RelayDecode.Incomplete -> {
                        val n = input.read(scratch)
                        if (n < 0) return null
                        buffer += scratch.copyOf(n)
                    }
                    is RelayDecode.Invalid -> error(decoded.reason)
                    is RelayDecode.One -> {
                        buffer = buffer.copyOfRange(decoded.consumed, buffer.size)
                        return decoded.message
                    }
                }
            }
        }
    }
}
