// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import dev.rugong.tabletremotevoice.protocol.DiscoveryCodec
import dev.rugong.tabletremotevoice.protocol.FrameDecode
import dev.rugong.tabletremotevoice.protocol.IdentityVerdict
import dev.rugong.tabletremotevoice.protocol.LanDecision
import dev.rugong.tabletremotevoice.protocol.LanPolicy
import dev.rugong.tabletremotevoice.protocol.LinkTransport
import dev.rugong.tabletremotevoice.protocol.LiveBeacon
import dev.rugong.tabletremotevoice.protocol.LocalLink
import dev.rugong.tabletremotevoice.protocol.OutboundQueue
import dev.rugong.tabletremotevoice.protocol.StreamCodec
import dev.rugong.tabletremotevoice.protocol.StreamMessage
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class LanClient(
    context: Context,
    private val installationId: ByteArray,
    private val onStatus: (String) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val queue = OutboundQueue()
    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private var worker: Thread? = null
    private var writer: Thread? = null
    private var socket: Socket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    var software: String = "未读取"

    @Volatile
    var verdict: IdentityVerdict = IdentityVerdict.UNSUPPORTED

    @Volatile
    private var freshBeacon: TimedBeacon? = null

    val isConnected: Boolean get() = connected.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        onStatus("局域网只在当前 Wi-Fi 或网线、且网关 MAC 一致时使用。")
        val wifi = appContext.getSystemService(WifiManager::class.java)
        multicastLock = wifi?.createMulticastLock("tablet-remote-voice")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        worker = Thread({ loop() }, "lan-discovery").also { it.start() }
    }

    fun send(message: StreamMessage) {
        val bytes = StreamCodec.encode(message)
        if (message is StreamMessage.Audio) queue.offerAudio(bytes) else queue.offerControl(bytes)
    }

    fun stop() {
        running.set(false)
        connected.set(false)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        worker?.interrupt()
        writer?.interrupt()
        if (multicastLock?.isHeld == true) multicastLock?.release()
    }

    private fun loop() {
        var groupSocket: MulticastSocket? = null
        try {
            while (running.get()) {
                val link = probe()
                val reason = idleReason(link)
                if (reason != null) {
                    freshBeacon = null
                    onStatus(reason)
                    if (connected.get()) dropLink("网络已离开当前局域网。")
                    sleep(1_000)
                    continue
                }
                if (groupSocket == null || groupSocket?.isClosed != false) {
                    groupSocket = openGroup(link)
                }
                val activeSocket = groupSocket
                val nif = interfaceOf(link)
                if (activeSocket == null || nif == null) {
                    onStatus("找不到当前 Wi-Fi 网卡，暂停发现。")
                    sleep(1_000)
                    continue
                }
                sendProbe(activeSocket, nif, link)
                val beacon = receiveBeacon(activeSocket, link)
                if (beacon != null) {
                    freshBeacon = TimedBeacon(beacon, System.currentTimeMillis())
                    onStatus("当前链路发现 Mac ${beacon.sourceIpv4}:${beacon.tcpPort}，网关一致。")
                }
                if (!connected.get() && verdictAllowsDial()) {
                    val candidate = freshBeacon?.takeIf { System.currentTimeMillis() - it.at < 3_000 }?.beacon
                    val decision = LanPolicy.decide(link, candidate, fromMulticastThisSession = candidate != null)
                    val target = LanPolicy.addressesToDial(decision, candidate).singleOrNull()
                    if (target != null && candidate != null) connect(target, candidate.tcpPort, link)
                }
            }
        } catch (_: InterruptedException) {
        } catch (ex: Exception) {
            if (running.get()) onClosed("局域网发现停止：${ex.message ?: ex.javaClass.simpleName}")
        } finally {
            try {
                groupSocket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun verdictAllowsDial(): Boolean =
        verdict == IdentityVerdict.ACCEPTED || verdict == IdentityVerdict.DIAGNOSTIC_A707

    private fun connect(host: String, port: Int, link: LocalLink) {
        val tcp = Socket()
        try {
            tcp.tcpNoDelay = true
            tcp.keepAlive = true
            tcp.connect(InetSocketAddress(host, port), 2_000)
            val remote = (tcp.inetAddress as? Inet4Address)?.hostAddress
            val localIp = link.ipv4
            val prefix = link.prefixLength
            val onLink = remote != null && localIp != null && prefix != null &&
                LanPolicy.ipv4ToUInt(localIp)?.let { local ->
                    LanPolicy.ipv4ToUInt(remote)?.let { LanPolicy.onLink(local, prefix, it) }
                } == true
            val gateway = LanPolicy.usableMac(link.gatewayMac)
            if (!LanPolicy.acceptIncoming(link.transport, onLink, gateway != null, probeSeenThisSession = true)) {
                tcp.close()
                onStatus("拒绝连接 $host：不在当前二层链路。")
                return
            }
            socket = tcp
            connected.set(true)
            writer = Thread({ writeLoop(tcp) }, "lan-writer").also { it.start() }
            val mac = gatewayBytes(link.gatewayMac)
            send(
                StreamMessage.Hello(
                    verdict = verdict,
                    installationId = installationId,
                    gatewayMac = mac,
                    software = software,
                    name = "平板遥控语音",
                ),
            )
            readLoop(tcp)
        } catch (ex: Exception) {
            connected.set(false)
            try {
                tcp.close()
            } catch (_: Exception) {
            }
            if (running.get()) onStatus("连接 Mac 失败：${ex.message ?: "未知错误"}。不会改用记住的地址。")
        }
    }

    private fun writeLoop(tcp: Socket) {
        try {
            val out = tcp.getOutputStream()
            while (running.get() && connected.get() && !tcp.isClosed) {
                val frame = queue.poll()
                if (frame == null) {
                    sleep(5)
                    continue
                }
                out.write(frame)
                out.flush()
            }
        } catch (_: Exception) {
            dropLink("发送中断。")
        }
    }

    private fun readLoop(tcp: Socket) {
        val input = tcp.getInputStream()
        var buffer = ByteArray(0)
        val scratch = ByteArray(4096)
        while (running.get() && connected.get() && !tcp.isClosed) {
            val n = input.read(scratch)
            if (n < 0) {
                dropLink("Mac 关闭了连接。")
                return
            }
            buffer += scratch.copyOf(n)
            while (true) {
                when (val decoded = StreamCodec.decodeOne(buffer)) {
                    FrameDecode.Incomplete -> break
                    is FrameDecode.Invalid -> {
                        dropLink("Mac 数据帧无效（${decoded.reason}）。")
                        return
                    }
                    is FrameDecode.One -> {
                        buffer = buffer.copyOfRange(decoded.consumed, buffer.size)
                        val message = decoded.message
                        if (message is StreamMessage.HelloAck) {
                            onStatus("Mac 已就绪，播放采样率 ${message.playbackRate} Hz。")
                        }
                    }
                }
            }
        }
    }

    private fun dropLink(reason: String) {
        if (connected.compareAndSet(true, false)) onClosed(reason)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun openGroup(link: LocalLink): MulticastSocket? {
        val nif = interfaceOf(link) ?: return null
        return MulticastSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(DiscoveryCodec.PORT))
            timeToLive = 255
            joinGroup(InetSocketAddress(DiscoveryCodec.GROUP, DiscoveryCodec.PORT), nif)
            soTimeout = 800
        }
    }

    private fun sendProbe(socket: MulticastSocket, nif: NetworkInterface, link: LocalLink) {
        val mac = gatewayBytes(link.gatewayMac)
        val packet = DiscoveryCodec.encode(
            DiscoveryCodec.Packet(DiscoveryCodec.PROBE, mac, 0, installationId, "平板"),
        )
        socket.networkInterface = nif
        socket.send(java.net.DatagramPacket(packet, packet.size, InetAddress.getByName(DiscoveryCodec.GROUP), DiscoveryCodec.PORT))
    }

    private fun receiveBeacon(socket: MulticastSocket, link: LocalLink): LiveBeacon? {
        val buf = ByteArray(256)
        val packet = java.net.DatagramPacket(buf, buf.size)
        return try {
            socket.receive(packet)
            val decoded = DiscoveryCodec.decode(packet.data.copyOf(packet.length)) ?: return null
            if (decoded.type != DiscoveryCodec.BEACON) return null
            if (decoded.id.contentEquals(installationId)) return null
            val source = (packet.address as? Inet4Address)?.hostAddress ?: return null
            val beacon = LiveBeacon(source, macString(decoded.gatewayMac), decoded.tcpPort)
            if (LanPolicy.decide(link, beacon, fromMulticastThisSession = true) != LanDecision.ALLOW) return null
            beacon
        } catch (_: java.net.SocketTimeoutException) {
            null
        }
    }

    fun probe(): LocalLink {
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return LocalLink(LinkTransport.NONE, null, null, null)
        val caps = cm.getNetworkCapabilities(network) ?: return LocalLink(LinkTransport.NONE, null, null, null)
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> LinkTransport.VPN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkTransport.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkTransport.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkTransport.ETHERNET
            else -> LinkTransport.OTHER
        }
        val props = cm.getLinkProperties(network)
        val ipv4 = props?.linkAddresses?.firstOrNull {
            val address = it.address
            address is Inet4Address && !address.isLinkLocalAddress
        }
        val gateway = props?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway as? Inet4Address
        val gatewayMac = gateway?.hostAddress?.let { readArpMac(it) }
        return LocalLink(transport, ipv4?.address?.hostAddress, ipv4?.prefixLength, gatewayMac)
    }

    private fun idleReason(link: LocalLink): String? = when (link.transport) {
        LinkTransport.CELLULAR -> "当前是蜂窝网络。不会拨打 192.168.0.x，只走已配置的中继。"
        LinkTransport.VPN -> "当前网络经过 VPN。不会走局域网，只走已配置的中继。"
        LinkTransport.NONE -> "没有活动网络。"
        LinkTransport.OTHER -> "当前网络不是 Wi-Fi 或以太网。"
        LinkTransport.WIFI, LinkTransport.ETHERNET ->
            if (LanPolicy.usableMac(link.gatewayMac) == null) {
                "读不到网关 MAC。公司网和家里网都是 192.168.0.0/24，无法证明是同一站点，所以不会连接。"
            } else {
                null
            }
    }

    private fun interfaceOf(link: LocalLink): NetworkInterface? {
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val name = cm.getLinkProperties(cm.activeNetwork)?.interfaceName ?: return null
        if (link.transport != LinkTransport.WIFI && link.transport != LinkTransport.ETHERNET) return null
        return NetworkInterface.getByName(name)
    }

    private fun readArpMac(ip: String): String? {
        val file = File("/proc/net/arp")
        if (!file.canRead()) return null
        return file.readLines().drop(1).firstNotNullOfOrNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 4 && parts[0] == ip) LanPolicy.usableMac(parts[3]) else null
        }
    }

    private fun gatewayBytes(mac: String?): ByteArray {
        val normalized = LanPolicy.usableMac(mac) ?: return ByteArray(6)
        return normalized.split(":").map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun macString(bytes: ByteArray): String =
        bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private data class TimedBeacon(val beacon: LiveBeacon, val at: Long)
}
