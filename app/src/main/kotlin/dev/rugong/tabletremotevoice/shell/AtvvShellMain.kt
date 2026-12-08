// SPDX-License-Identifier: GPL-3.0-only
// Started from adb shell (uid 2000), which on this HyperOS build may register
// ATVV notifications. The normal app cannot. This process never reads relay settings.

package dev.rugong.tabletremotevoice.shell

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.Process
import android.util.Log
import dev.rugong.tabletremotevoice.protocol.Atvv
import dev.rugong.tabletremotevoice.protocol.EarlyAudioBuffer
import dev.rugong.tabletremotevoice.protocol.HoldKind
import dev.rugong.tabletremotevoice.protocol.IdentityVerdict
import dev.rugong.tabletremotevoice.protocol.PnpIdentity
import dev.rugong.tabletremotevoice.protocol.Rc003Profile
import dev.rugong.tabletremotevoice.protocol.RemoteIdentity
import dev.rugong.tabletremotevoice.protocol.ShellLink
import dev.rugong.tabletremotevoice.protocol.StreamCodec
import dev.rugong.tabletremotevoice.protocol.StreamMessage
import dev.rugong.tabletremotevoice.protocol.VoiceHandshake
import dev.rugong.tabletremotevoice.protocol.VoiceHold
import dev.rugong.tabletremotevoice.protocol.VoicePcm
import dev.rugong.tabletremotevoice.protocol.VoiceProtocolException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlin.system.exitProcess

class AtvvShellMain {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            Looper.prepareMainLooper()
            try {
                detachFromShellSession()
                // app_process does not run ActivityThread.main(), so the mainline
                // BluetoothServiceManager is never installed. Without it the adapter
                // is null and isEnabled looks false while the radio is actually on.
                installBluetoothServiceManager()
                AtvvShell(allowUnverifiedA707 = args.contains("--diagnostic-a707")).start()
                Looper.loop()
            } catch (thrown: Throwable) {
                Log.e(TAG, "shell helper stopped", thrown)
                thrown.printStackTrace()
                exitProcess(1)
            }
        }
    }
}

private const val TAG = "AtvvShell"

@SuppressLint("MissingPermission")
private class AtvvShell(private val allowUnverifiedA707: Boolean) {
    private val context = systemContext()
    private var socketOut: OutputStream? = null
    private val writeLock = Any()
    private var gatt: BluetoothGatt? = null
    private var transmit: BluetoothGattCharacteristic? = null
    private var control: BluetoothGattCharacteristic? = null
    private var audio: BluetoothGattCharacteristic? = null
    private val reads = ArrayDeque<UUID>()
    private val text = mutableMapOf<UUID, String>()
    private var pnp: PnpIdentity? = null
    private var handshake = VoiceHandshake(audioEnabled = true)
    private var hold = VoiceHold(audioEnabled = true)
    private var pcm: VoicePcm? = null
    private var early = EarlyAudioBuffer()
    private var ready = false
    private var sequence = 0L
    private var running = true
    private var reconnectDelayMs = 2_000L
    private var counting = false
    private var summarized = false
    private var adpcmNotifies = 0
    private var adpcmBytes = 0
    private var pcmFrames = 0
    private var pcmBytes = 0
    private var socketBytes = 0
    private var writeFailures = 0
    private var decodeFailures = 0
    private var progressBucket = 0

    /** Session currently streaming, or -1. Read by the socket thread after a reconnect. */
    @Volatile
    private var liveSession = -1

    /** Stop that was emitted while the app socket was down. */
    @Volatile
    private var unsentStopSession = -1

    fun start() {
        Thread({ socketLoop() }, "atvv-shell-socket").start()
        connectNext()
    }

    private fun socketLoop() {
        while (running) {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(loopback(), ShellLink.PORT), 1_000)
                var resentStart = -1
                var resentStop = -1
                synchronized(writeLock) {
                    socketOut = socket.outputStream
                    if (ready) emitHello()
                    val sessionNow = liveSession
                    if (sessionNow >= 0) {
                        emit(StreamMessage.Start(sessionNow, Atvv.SAMPLE_RATE, 1))
                        resentStart = sessionNow
                    } else if (unsentStopSession >= 0 && emit(StreamMessage.Stop(unsentStopSession, sequence)) > 0) {
                        resentStop = unsentStopSession
                        unsentStopSession = -1
                    }
                }
                log("已连上平板应用 ${ShellLink.HOST}:${ShellLink.PORT}。")
                if (resentStart >= 0) log("重连后补发 AUDIO_START session=$resentStart。")
                else if (resentStop >= 0) log("重连后补发 Stop session=$resentStop。")
                try {
                    while (running && socket.inputStream.read() >= 0) Unit
                } finally {
                    synchronized(writeLock) { socketOut = null }
                    socket.close()
                }
            } catch (_: Exception) {
                log("等待平板应用监听 ${ShellLink.HOST}:${ShellLink.PORT} …")
                Thread.sleep(1_000)
            }
        }
    }

    private fun connectNext() {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null) {
            log("拿不到蓝牙适配器。BluetoothServiceManager 没有挂上，2 秒后重试。")
            reconnectLater()
            return
        }
        if (!adapter.isEnabled) {
            log("系统蓝牙未打开，2 秒后重试。")
            reconnectLater()
            return
        }
        val target = adapter.bondedDevices.orEmpty().firstOrNull {
            it.type != BluetoothDevice.DEVICE_TYPE_CLASSIC &&
                (it.name?.contains("RC003", true) == true ||
                    it.name?.contains("遥控", true) == true ||
                    it.name?.contains("MIOM", true) == true ||
                    it.name.isNullOrBlank())
        } ?: adapter.bondedDevices.orEmpty().firstOrNull { it.type != BluetoothDevice.DEVICE_TYPE_CLASSIC }
        if (target == null) {
            log("没有已配对的低功耗设备。")
            reconnectLater()
            return
        }
        log("连接 ${target.name ?: target.address}")
        resetSession()
        gatt = target.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun reconnectLater() {
        val delay = reconnectDelayMs
        android.os.Handler(Looper.getMainLooper()).postDelayed({ if (running) connectNext() }, delay)
    }

    private fun resetSession() {
        reads.clear()
        text.clear()
        pnp = null
        handshake = VoiceHandshake(audioEnabled = true)
        hold = VoiceHold(audioEnabled = true)
        pcm = null
        early = EarlyAudioBuffer()
        ready = false
        sequence = 0
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("GATT 已连接，读身份并订阅 ATVV。")
                gatt.requestMtu(185)
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("GATT 断开 status=$status，准备重连。")
                if (hold.streaming) {
                    if (emit(StreamMessage.Stop(hold.sessionId, sequence)) == 0) unsentStopSession = hold.sessionId
                    finishHold(hold.sessionId)
                }
                try {
                    gatt.close()
                } catch (_: Exception) {
                }
                reconnectLater()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败 $status")
                return
            }
            val dis = gatt.getService(DIS) ?: run {
                log("没有设备信息服务。")
                return
            }
            val atvv = gatt.getService(ATVV)
            transmit = atvv?.getCharacteristic(TX)
            control = atvv?.getCharacteristic(CTL)
            audio = atvv?.getCharacteristic(AUDIO)
            reads.clear()
            listOf(MANUFACTURER, MODEL, HARDWARE, FIRMWARE, SOFTWARE, PNP).forEach { uuid ->
                if (dis.getCharacteristic(uuid) == null) {
                    log("缺少身份特征 $uuid")
                    return
                }
                reads.add(uuid)
            }
            readNext(gatt)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            onRead(gatt, characteristic.uuid, value, status)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                onRead(gatt, characteristic.uuid, characteristic.value ?: ByteArray(0), status)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("CCCD 写入失败 $status")
                return
            }
            val channel = when (descriptor.characteristic.uuid) {
                CTL -> VoiceHandshake.Channel.CONTROL
                AUDIO -> VoiceHandshake.Channel.AUDIO
                else -> return
            }
            if (handshake.confirm(channel)) {
                writeCharacteristic(gatt, transmit, Atvv.GET_CAPS)
            } else if (channel == VoiceHandshake.Channel.CONTROL) {
                enableNotify(gatt, audio)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onValue(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                onValue(characteristic.uuid, characteristic.value ?: return)
            }
        }
    }

    private fun readNext(gatt: BluetoothGatt) {
        val uuid = reads.removeFirstOrNull() ?: return finishIdentity(gatt)
        val characteristic = gatt.getService(DIS)?.getCharacteristic(uuid) ?: return
        gatt.readCharacteristic(characteristic)
    }

    private fun onRead(gatt: BluetoothGatt, uuid: UUID, value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("读身份失败 $status")
            return
        }
        if (uuid == PNP) pnp = PnpIdentity.parse(value) else text[uuid] = value.toString(Charsets.UTF_8)
        readNext(gatt)
    }

    private fun finishIdentity(gatt: BluetoothGatt) {
        val identity = RemoteIdentity.fromGatt(
            text[MANUFACTURER], text[MODEL], text[HARDWARE], text[FIRMWARE], text[SOFTWARE], pnp,
        )
        if (identity == null) {
            abandon(gatt, "身份不完整，稍后重连。")
            return
        }
        val decision = Rc003Profile.classify(identity, allowUnverifiedA707)
        log(decision.message)
        if (!decision.mayOpenMicrophone) {
            abandon(gatt, "这只遥控器不允许开麦，15 秒后再看。")
            reconnectDelayMs = 15_000
            return
        }
        if (transmit == null || control == null || audio == null) {
            abandon(gatt, "没有完整的 ATVV 服务，稍后重连。")
            return
        }
        reconnectDelayMs = 2_000
        enableNotify(gatt, control)
    }

    private fun enableNotify(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic?) {
        if (characteristic == null) return
        try {
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                log("registerForNotification 返回 false。这个进程可能不是 uid 2000。")
            }
            val cccd = characteristic.getDescriptor(CCCD) ?: run {
                log("没有 CCCD。")
                return
            }
            writeDescriptor(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } catch (thrown: SecurityException) {
            log("没有 BLUETOOTH_PRIVILEGED：${thrown.message}。请用 adb shell / app_process 启动，不要在应用进程里跑。")
        }
    }

    private fun onValue(uuid: UUID, value: ByteArray) {
        if (value.isEmpty()) return
        if (uuid == CTL) onControl(value) else if (uuid == AUDIO) onAudio(value, fromNotify = true)
    }

    private fun onControl(value: ByteArray) {
        val command = value[0].toInt() and 0xFF
        if (command == 0x0B) {
            if (!Atvv.validCapabilities(value)) {
                log("能力响应不被接受。")
                return
            }
            if (!ready) {
                ready = true
                log("能力通过，等待 0x04 AUDIO_START。")
                emitHello()
            }
            return
        }
        if (!ready) return
        if (command == 0x0A && hold.held) {
            try {
                pcm?.synchronize(value)
            } catch (_: VoiceProtocolException) {
                log("同步头无效。")
            }
            return
        }
        val sessionBefore = hold.sessionId
        val actions = hold.control(value)
        if (actions.isEmpty() && command == 0x04 && hold.streaming) liveSession = hold.sessionId
        actions.forEach { action ->
            when (action.kind) {
                HoldKind.BEGIN_HOLD -> {
                    pcm = VoicePcm()
                    early = EarlyAudioBuffer()
                    sequence = 0
                    beginHoldCounts()
                }
                HoldKind.OPEN_MICROPHONE -> {
                    log("写入 MIC_OPEN。")
                    writeCharacteristic(gatt, transmit, Atvv.MIC_OPEN)
                }
                HoldKind.STREAM_STARTED -> {
                    liveSession = hold.sessionId
                    unsentStopSession = -1
                    log("AUDIO_START session=${hold.sessionId}，开始向应用送 PCM。")
                    emit(StreamMessage.Start(hold.sessionId, Atvv.SAMPLE_RATE, 1))
                    val buffered = early.take()
                    if (buffered.isNotEmpty()) onAudio(buffered, fromNotify = false)
                }
                HoldKind.STREAM_ENDED -> {
                    if (emit(StreamMessage.Stop(sessionBefore, sequence)) == 0) unsentStopSession = sessionBefore
                    finishHold(sessionBefore)
                }
                HoldKind.CLOSE_MICROPHONE -> {
                    finishHold(action.session)
                    log("写入 MIC_CLOSE ${action.session}。")
                    writeCharacteristic(gatt, transmit, Atvv.micClose(action.session))
                }
                HoldKind.FAILURE -> log(action.failureMessage ?: "控制失败")
                else -> Unit
            }
        }
    }

    private fun emitHello() {
        emit(
            StreamMessage.Hello(
                verdict = IdentityVerdict.ACCEPTED,
                installationId = ByteArray(16),
                gatewayMac = ByteArray(6),
                software = text[SOFTWARE]?.trim().orEmpty().ifBlank { "A.7.0.6" },
                name = "shell",
            ),
        )
    }

    private fun abandon(gatt: BluetoothGatt, reason: String) {
        log(reason)
        try {
            gatt.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun beginHoldCounts() {
        counting = true
        summarized = false
        adpcmNotifies = 0
        adpcmBytes = 0
        pcmFrames = 0
        pcmBytes = 0
        socketBytes = 0
        writeFailures = 0
        decodeFailures = 0
        progressBucket = 0
    }

    private fun onAudio(value: ByteArray, fromNotify: Boolean) {
        if (fromNotify && counting) {
            adpcmNotifies += 1
            adpcmBytes += value.size
        }
        if (!hold.streaming) {
            if (hold.held && !early.append(value)) log("早期音频超过上限，丢掉 ${value.size} 字节。")
            maybeProgress()
            return
        }
        val frames = try {
            pcm?.decode(value).orEmpty()
        } catch (_: VoiceProtocolException) {
            decodeFailures += 1
            if (decodeFailures == 1) log("音频帧解码失败。")
            emptyList()
        }
        frames.forEach { samples ->
            sequence += 1
            val written = emit(StreamMessage.Audio(sequence, Atvv.SAMPLE_RATE, 1, samples))
            pcmFrames += 1
            if (written > 0) {
                pcmBytes += samples.size * 2
                socketBytes += written
            }
        }
        maybeProgress()
    }

    private fun maybeProgress() {
        if (!counting) return
        val bucket = if (pcmFrames > 0) pcmFrames / 64 else adpcmNotifies / 64
        if (bucket <= progressBucket) return
        progressBucket = bucket
        log(audioTotals("音频进行中 session=${hold.sessionId}"))
    }

    private fun finishHold(session: Int) {
        if (!counting || summarized) return
        summarized = true
        counting = false
        synchronized(writeLock) { liveSession = -1 }
        val none = if (pcmFrames == 0 || pcmBytes == 0 || socketBytes == 0) "本段没有音频。" else ""
        val failed = if (writeFailures > 0) "PCM 写入失败，socketOut 已清空。" else ""
        val decode = if (decodeFailures > 0) "解码失败 $decodeFailures。" else ""
        log("${audioTotals("本段结束 session=$session")}，写入失败 $writeFailures。$failed$decode$none")
    }

    private fun audioTotals(prefix: String): String {
        return "$prefix：ADPCM 通知 $adpcmNotifies 次 / $adpcmBytes 字节，PCM $pcmFrames 帧 / $pcmBytes 字节，套接字写入 $socketBytes 字节"
    }

    private fun emit(message: StreamMessage): Int {
        val bytes = StreamCodec.encode(message)
        synchronized(writeLock) {
            val out = socketOut
            if (out == null) {
                noteWriteFailed(message)
                return 0
            }
            return try {
                out.write(bytes)
                out.flush()
                bytes.size
            } catch (_: Exception) {
                socketOut = null
                noteWriteFailed(message)
                0
            }
        }
    }

    private fun noteWriteFailed(message: StreamMessage) {
        if (message !is StreamMessage.Audio) return
        writeFailures += 1
        if (writeFailures == 1) log("PCM 写入失败，socketOut 已清空。")
    }

    private fun writeCharacteristic(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, value: ByteArray) {
        if (gatt == null || characteristic == null) return
        val type = if (
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 &&
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        ) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, value, type)
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = value
            characteristic.writeType = type
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun writeDescriptor(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        println("AtvvShell: $message")
    }

    companion object {
        private val DIS = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        private val MANUFACTURER = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
        private val MODEL = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
        private val HARDWARE = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")
        private val FIRMWARE = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        private val SOFTWARE = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")
        private val PNP = UUID.fromString("00002a50-0000-1000-8000-00805f9b34fb")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val ATVV = UUID.fromString(Atvv.SERVICE_UUID)
        private val TX = UUID.fromString(Atvv.TRANSMIT_UUID)
        private val AUDIO = UUID.fromString(Atvv.AUDIO_UUID)
        private val CTL = UUID.fromString(Atvv.CONTROL_UUID)
    }
}

/**
 * Same two calls [android.app.ActivityThread.initializeMainlineModules] makes for Bluetooth.
 * Must run before the first [android.bluetooth.BluetoothManager] is created, or that manager
 * caches a null adapter for the life of this process.
 */
@SuppressLint("PrivateApi")
private fun installBluetoothServiceManager() {
    val initializer = Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
    val managerClass = bluetoothServiceManagerClass()
    val existing = initializer.getMethod("getBluetoothServiceManager").invoke(null)
    if (existing == null) {
        val manager = managerClass.getDeclaredConstructor().newInstance()
        initializer.getMethod("setBluetoothServiceManager", managerClass).invoke(null, manager)
    }
    installBinderCallsStatsInitializer(initializer)
    val installed = initializer.getMethod("getBluetoothServiceManager").invoke(null)
    if (installed == null) {
        throw IllegalStateException("setBluetoothServiceManager 之后仍然是 null")
    }
    Log.i(TAG, "BluetoothServiceManager 已安装，uid=${Process.myUid()}")
    println("AtvvShell: BluetoothServiceManager 已安装，uid=${Process.myUid()}")
}

private fun bluetoothServiceManagerClass(): Class<*> {
    return try {
        Class.forName("android.os.BluetoothServiceManager")
    } catch (_: ClassNotFoundException) {
        Class.forName("android.bluetooth.BluetoothServiceManager")
    }
}

private fun installBinderCallsStatsInitializer(initializer: Class<*>) {
    try {
        val consumer = Class.forName("java.util.function.Consumer")
        val noop = java.lang.reflect.Proxy.newProxyInstance(
            consumer.classLoader,
            arrayOf(consumer),
        ) { _, _, _ -> null }
        initializer.getMethod("setBinderCallsStatsInitializer", consumer).invoke(null, noop)
    } catch (thrown: java.lang.reflect.InvocationTargetException) {
        val cause = thrown.cause
        if (cause is IllegalStateException && cause.message?.contains("twice") == true) return
        throw thrown
    } catch (_: NoSuchMethodException) {
        // Older platform builds only require the service manager.
    }
}

private fun detachFromShellSession() {
    try {
        val os = Class.forName("android.system.Os")
        os.getMethod("setsid").invoke(null)
        Log.i(TAG, "setsid 成功，已离开启动它的进程组。pid=${android.os.Process.myPid()}")
        println("AtvvShell: setsid 成功，已离开启动它的进程组。pid=${android.os.Process.myPid()}")
    } catch (_: Throwable) {
        Log.i(TAG, "本进程 pid=${android.os.Process.myPid()}。脱离会话靠 setsid 启动脚本。")
        println("AtvvShell: 本进程 pid=${android.os.Process.myPid()}。脱离会话靠 setsid 启动脚本。")
    }
}

private fun loopback(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

@SuppressLint("PrivateApi")
private fun systemContext(): Context {
    val activityThread = Class.forName("android.app.ActivityThread")
    val thread = activityThread.getMethod("systemMain").invoke(null)
    return activityThread.getMethod("getSystemContext").invoke(thread) as Context
}
