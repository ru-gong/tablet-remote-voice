// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.rugong.tabletremotevoice.protocol.Atvv
import dev.rugong.tabletremotevoice.protocol.AtvvSubscribe
import dev.rugong.tabletremotevoice.protocol.EarlyAudioBuffer
import dev.rugong.tabletremotevoice.protocol.IdentityDecision
import dev.rugong.tabletremotevoice.protocol.PnpIdentity
import dev.rugong.tabletremotevoice.protocol.Rc003Profile
import dev.rugong.tabletremotevoice.protocol.RemoteIdentity
import dev.rugong.tabletremotevoice.protocol.VoiceHold
import dev.rugong.tabletremotevoice.protocol.VoiceHoldAction
import dev.rugong.tabletremotevoice.protocol.VoiceHandshake
import dev.rugong.tabletremotevoice.protocol.VoicePcm
import dev.rugong.tabletremotevoice.protocol.VoiceProtocolException
import java.util.UUID

class AtvvSession(
    private val context: Context,
    private val device: BluetoothDevice,
    private val allowUnverifiedA707: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        fun onStatus(text: String)
        fun onIdentity(identity: RemoteIdentity, decision: IdentityDecision)
        fun onReady()
        fun onAtvvUnavailable()
        fun onAction(action: VoiceHoldAction)
        fun onPcm(samples: ShortArray)
    }

    private val lock = Any()
    private val callback = Callback()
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
    private var closed = false
    private var subscribeAttempt = 0
    private var refreshing = false
    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("MissingPermission")
    fun start() {
        listener.onStatus("正在连接 ${device.name ?: device.address} …")
        openGatt()
    }

    @SuppressLint("MissingPermission")
    fun submit(bytes: ByteArray) {
        val current = gatt ?: return
        val tx = transmit ?: return
        if (!writeCharacteristic(current, tx, bytes)) {
            listener.onStatus("写入遥控器命令失败。")
        }
    }

    @SuppressLint("MissingPermission")
    fun close() {
        synchronized(lock) { closed = true }
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private inner class Callback : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            try {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    refreshing = false
                    listener.onStatus("蓝牙已连接，正在读取 RC003 身份。")
                    gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    gatt.requestMtu(185)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED && refreshing && !closed) {
                    try {
                        gatt.close()
                    } catch (_: Exception) {
                    }
                    this@AtvvSession.gatt = null
                    handshake = VoiceHandshake(audioEnabled = true)
                    reads.clear()
                    openGatt()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    listener.onStatus(if (status == 0) "遥控器已断开。" else "蓝牙断开，状态 $status。")
                }
            } catch (ex: Exception) {
                reportCallbackFailure(ex)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            try {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onStatus("服务发现失败（$status）。")
                    return
                }
                val dis = gatt.getService(DIS)
                if (dis == null) {
                    listener.onStatus("没有 Device Information Service，已停止。")
                    return
                }
                val atvv = gatt.getService(ATVV)
                transmit = atvv?.getCharacteristic(TX)
                control = atvv?.getCharacteristic(CTL)
                audio = atvv?.getCharacteristic(AUDIO)
                reads.clear()
                listOf(MANUFACTURER, MODEL, HARDWARE, FIRMWARE, SOFTWARE, PNP).forEach { uuid ->
                    if (dis.getCharacteristic(uuid) == null) {
                        listener.onStatus("缺少身份特征 $uuid，已停止。")
                        return
                    }
                    reads.add(uuid)
                }
                readNext(gatt)
            } catch (ex: Exception) {
                reportCallbackFailure(ex)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT >= 33) onRead(gatt, characteristic.uuid, value, status)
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
            try {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onStatus("订阅语音通知失败（$status）。")
                    return
                }
                val uuid = descriptor.characteristic.uuid
                val channel = when (uuid) {
                    CTL -> VoiceHandshake.Channel.CONTROL
                    AUDIO -> VoiceHandshake.Channel.AUDIO
                    else -> return
                }
                val requestCaps = synchronized(lock) { handshake.confirm(channel) }
                if (requestCaps) {
                    submit(Atvv.GET_CAPS)
                } else if (channel == VoiceHandshake.Channel.CONTROL) {
                    val audioChar = audio
                    if (audioChar == null) listener.onStatus("没有音频特征。")
                    else enableNotify(gatt, audioChar)
                }
            } catch (ex: Exception) {
                reportCallbackFailure(ex)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (Build.VERSION.SDK_INT >= 33) onValue(characteristic.uuid, value)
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

    @SuppressLint("MissingPermission")
    private fun readNext(gatt: BluetoothGatt) {
        val uuid = reads.removeFirstOrNull() ?: return finishIdentity()
        val characteristic = gatt.getService(DIS)?.getCharacteristic(uuid) ?: return
        gatt.readCharacteristic(characteristic)
    }

    private fun onRead(gatt: BluetoothGatt, uuid: UUID, value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            listener.onStatus("读取身份失败（$status）。")
            return
        }
        if (uuid == PNP) {
            pnp = PnpIdentity.parse(value)
        } else {
            val decoded = value.toString(Charsets.UTF_8)
            text[uuid] = decoded
        }
        readNext(gatt)
    }

    private fun finishIdentity() {
        val identity = RemoteIdentity.fromGatt(
            text[MANUFACTURER], text[MODEL], text[HARDWARE], text[FIRMWARE], text[SOFTWARE], pnp,
        )
        if (identity == null) {
            listener.onStatus("遥控器身份字段不完整，已停止。")
            return
        }
        val decision = Rc003Profile.classify(identity, allowUnverifiedA707)
        listener.onIdentity(identity, decision)
        if (!decision.mayOpenMicrophone) return
        val current = gatt
        val controlChar = control
        if (current == null || transmit == null || controlChar == null || audio == null) {
            listener.onStatus("没有完整的 ATVV 语音服务，已停止。")
            return
        }
        listener.onStatus(AtvvSubscribe.subscribing)
        try {
            enableNotify(current, controlChar)
        } catch (ex: Exception) {
            reportCallbackFailure(ex)
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotify(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        var privileged = false
        var localOk = false
        try {
            localOk = gatt.setCharacteristicNotification(characteristic, true)
        } catch (ex: SecurityException) {
            privileged = AtvvSubscribe.isPrivilegedDenial(ex.message)
            listener.onStatus("注册通知被系统拒绝：${ex.message ?: ex.javaClass.simpleName}")
        }
        val cccd = characteristic.getDescriptor(CCCD)
        if (cccd == null) {
            listener.onStatus("语音特征没有 CCCD。")
            return
        }
        var wrote = false
        try {
            wrote = writeDescriptor(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } catch (ex: SecurityException) {
            privileged = privileged || AtvvSubscribe.isPrivilegedDenial(ex.message)
            listener.onStatus("写入通知开关被系统拒绝：${ex.message ?: ex.javaClass.simpleName}")
        }
        if (wrote && localOk) return
        if (wrote) {
            listener.onStatus(AtvvSubscribe.cccdWithoutLocalRegister)
            return
        }
        val plan = AtvvSubscribe.afterFailure(subscribeAttempt, privileged)
        listener.onStatus(plan.message)
        if (privileged && !plan.refreshAndRetry) listener.onAtvvUnavailable()
        if (plan.refreshAndRetry) {
            subscribeAttempt += 1
            refreshAndReconnect(gatt)
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshAndReconnect(gatt: BluetoothGatt) {
        refreshing = true
        try {
            val refresh = gatt.javaClass.getMethod("refresh")
            refresh.isAccessible = true
            refresh.invoke(gatt)
        } catch (_: Exception) {
            listener.onStatus("这台系统没有 GATT 缓存刷新接口，仍会断开并重连一次。")
        }
        try {
            gatt.disconnect()
        } catch (_: Exception) {
            refreshing = false
            listener.onStatus(AtvvSubscribe.afterFailure(subscribeAttempt, true).message)
            return
        }
        main.postDelayed({
            if (refreshing && !closed) {
                refreshing = false
                listener.onStatus(AtvvSubscribe.afterFailure(subscribeAttempt, true).message)
            }
        }, 5_000)
    }

    @SuppressLint("MissingPermission")
    private fun openGatt() {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun reportCallbackFailure(ex: Exception) {
        val privileged = ex is SecurityException && AtvvSubscribe.isPrivilegedDenial(ex.message)
        if (privileged) {
            val plan = AtvvSubscribe.afterFailure(subscribeAttempt, true)
            listener.onStatus(plan.message)
            val current = gatt
            if (plan.refreshAndRetry && current != null) {
                subscribeAttempt += 1
                refreshAndReconnect(current)
            }
            return
        }
        listener.onStatus("蓝牙回调失败：${ex.message ?: ex.javaClass.simpleName}")
    }

    private fun onValue(uuid: UUID, value: ByteArray) {
        if (uuid == CTL) onControl(value) else if (uuid == AUDIO) onAudio(value)
    }

    private fun onControl(value: ByteArray) {
        if (value.isEmpty()) return
        val command = value[0].toInt() and 0xFF
        if (command == 0x0B) {
            if (!Atvv.validCapabilities(value)) {
                listener.onStatus("遥控器未通过 16 kHz / 120 字节帧能力校验，已停止。")
                return
            }
            val becameReady = synchronized(lock) {
                if (ready) false else {
                    ready = true
                    hold = VoiceHold(audioEnabled = true)
                    true
                }
            }
            if (becameReady) {
                listener.onStatus("遥控器已通过能力校验。按住语音键说话，松开停止。")
                listener.onReady()
            }
            return
        }
        if (!ready) {
            if (command == 0x04 && value.size >= 4) {
                listener.onStatus("遥控器在初始化完成前开始语音，已请求关麦。")
                submit(Atvv.micClose(value[3].toInt() and 0xFF))
            }
            return
        }
        if (command == 0x0A) {
            try {
                synchronized(lock) {
                    if (hold.held) {
                        pcm?.synchronize(value)
                        early = EarlyAudioBuffer()
                    }
                }
            } catch (_: VoiceProtocolException) {
                listener.onStatus("语音同步参数异常，已停止这一段。")
            }
            return
        }
        val actions = synchronized(lock) {
            val produced = hold.control(value)
            produced.forEach { action ->
                when (action.kind) {
                    dev.rugong.tabletremotevoice.protocol.HoldKind.BEGIN_HOLD -> {
                        pcm = VoicePcm()
                        early = EarlyAudioBuffer()
                    }
                    dev.rugong.tabletremotevoice.protocol.HoldKind.STREAM_STARTED -> Unit
                    else -> Unit
                }
            }
            produced
        }
        actions.forEach { listener.onAction(it) }
        if (actions.any { it.kind == dev.rugong.tabletremotevoice.protocol.HoldKind.STREAM_STARTED }) {
            val buffered = synchronized(lock) { early.take() }
            if (buffered.isNotEmpty()) onAudio(buffered)
        }
    }

    private fun onAudio(value: ByteArray) {
        val frames = synchronized(lock) {
            if (!ready || !hold.held) return
            if (!hold.streaming) {
                if (!early.append(value)) {
                    listener.onStatus("语音开始前缓冲异常，已停止。")
                }
                return
            }
            try {
                pcm?.decode(value).orEmpty()
            } catch (_: VoiceProtocolException) {
                listener.onStatus("音频包异常，已停止这一段。")
                emptyList()
            }
        }
        frames.forEach { listener.onPcm(it) }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristic(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val writeType = if (
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 &&
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        ) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = value
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptor(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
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
