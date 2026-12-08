// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.MappingBus
import dev.rugong.tabletremotevoice.Prefs
import dev.rugong.tabletremotevoice.VoiceKeyBus
import dev.rugong.tabletremotevoice.R
import dev.rugong.tabletremotevoice.ble.AtvvSession
import dev.rugong.tabletremotevoice.net.LanClient
import dev.rugong.tabletremotevoice.net.RelayClient
import dev.rugong.tabletremotevoice.protocol.AudioPath
import dev.rugong.tabletremotevoice.protocol.Atvv
import dev.rugong.tabletremotevoice.protocol.LinkTransport
import dev.rugong.tabletremotevoice.protocol.PathChoice
import dev.rugong.tabletremotevoice.protocol.HoldKind
import dev.rugong.tabletremotevoice.protocol.IdentityDecision
import dev.rugong.tabletremotevoice.protocol.IdentityVerdict
import dev.rugong.tabletremotevoice.protocol.RemoteIdentity
import dev.rugong.tabletremotevoice.protocol.RemotePicker
import dev.rugong.tabletremotevoice.protocol.StreamMessage
import dev.rugong.tabletremotevoice.protocol.TalkEdge
import dev.rugong.tabletremotevoice.protocol.VoiceInput
import dev.rugong.tabletremotevoice.protocol.VoiceSource
import java.util.concurrent.atomic.AtomicBoolean
import dev.rugong.tabletremotevoice.protocol.VoiceHoldAction
import dev.rugong.tabletremotevoice.ui.MainActivity

class VoiceCaptureService : Service(), AtvvSession.Listener {
    private var lan: LanClient? = null
    private var relay: RelayClient? = null
    private var session: AtvvSession? = null
    private var sequence = 0L
    private var atvvSession = 0
    private var startSent = false
    private var holdPath = AudioPath.NONE
    private var audioRecord: AudioRecord? = null
    private var micThread: Thread? = null
    private val micRunning = AtomicBoolean(false)
    private var shellBridge: ShellAudioBridge? = null
    private var shellPcmFrames = 0
    private var shellPcmBytes = 0
    private val returnAudio by lazy { ReturnAudioSilence(getSystemService(AudioManager::class.java)) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        begin(address)
        return START_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.channel_description)
        manager.createNotificationChannel(channel)
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_stop), stop).build())
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    @SuppressLint("MissingPermission")
    private fun begin(requested: String?) {
        if (lan == null) {
            lan = LanClient(
                this,
                Prefs.installationId(this),
                onStatus = { Hub.update { copy(lan = it) } },
                onClosed = { Hub.log(it) },
            ).also { it.start() }
        }
        if (relay == null) {
            relay = RelayClient(
                Prefs.relaySettings(this),
                Prefs.installationId(this),
            ) { Hub.update { copy(relay = it) } }.also { it.start() }
        }
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null) {
            Hub.log("这台设备没有蓝牙。")
            return
        }
        val bonded = adapter.bondedDevices.orEmpty().map {
            dev.rugong.tabletremotevoice.protocol.BondedHint(
                address = it.address,
                name = it.name ?: "",
                le = it.type != BluetoothDevice.DEVICE_TYPE_CLASSIC,
            )
        }
        val device = when {
            requested != null -> adapter.getRemoteDevice(requested)
            else -> when (val pick = RemotePicker.select(bonded)) {
                is dev.rugong.tabletremotevoice.protocol.RemotePick.One -> adapter.getRemoteDevice(pick.address)
                is dev.rugong.tabletremotevoice.protocol.RemotePick.Choose -> {
                    Hub.update {
                        copy(
                            choices = pick.options.map { Hub.Choice(it.name.ifBlank { "未命名设备" }, it.address) },
                            status = "有多只已配对设备。助手会按名称找 RC003、遥控或 MIOM。点一只只是记下地址，GATT 由助手连接。",
                        )
                    }
                    null
                }
                dev.rugong.tabletremotevoice.protocol.RemotePick.None -> {
                    Hub.log("系统蓝牙里没有已配对的低功耗设备。请先在系统设置里配对小米蓝牙遥控器 2 Pro。")
                    null
                }
            }
        }
        Hub.atvvReady = false
        startShellBridge()
        VoiceKeyBus.handler = { down -> onTabletMicKey(down) }
        MappingBus.handler = { events ->
            if (events.isNotEmpty()) sendLive(StreamMessage.Keys(events))
        }
        if (device != null) Hub.boundAddress = device.address
        Hub.update {
            copy(
                running = true,
                choices = if (device == null) choices else emptyList(),
                status = "正在等 uid 2000 的 ATVV 助手。本应用不再自己连接语音服务，避免和助手抢同一条 GATT。",
            )
        }
        session?.close()
        session = null
    }

    override fun onStatus(text: String) {
        Hub.log(text)
    }

    override fun onIdentity(identity: RemoteIdentity, decision: IdentityDecision) {
        lan?.software = identity.software
        lan?.verdict = decision.verdict
        relay?.software = identity.software
        relay?.verdict = decision.verdict
        Hub.update { copy(identity = decision.message) }
        if (!decision.mayOpenMicrophone) {
            session?.close()
            Hub.voiceHold.set(false)
        }
    }

    override fun onReady() {
        Hub.atvvReady = true
        Hub.update { copy(atvvBlocked = false) }
        Hub.log("可以按住遥控器右上角语音键。平板自带麦克风不会打开。")
    }

    override fun onAtvvUnavailable() {
        Hub.atvvReady = false
        Hub.update { copy(atvvBlocked = true, tabletMicFallback = Prefs.tabletMicFallback(this@VoiceCaptureService)) }
        if (Prefs.tabletMicFallback(this)) {
            Hub.log("遥控器麦克风已被系统禁止。按住语音键会改用平板麦克风。UU 在前台时需要无障碍服务。")
        }
    }

    override fun onAction(action: VoiceHoldAction) {
        when (action.kind) {
            HoldKind.BEGIN_HOLD -> {
                Hub.voiceHold.set(true)
                sequence = 0
                holdPath = route()
                if (holdPath != AudioPath.NONE) {
                    atvvSession = 0
                    sendVoice(StreamMessage.Start(0, Atvv.SAMPLE_RATE, 1))
                    startSent = true
                    returnAudio.begin()
                } else {
                    startSent = false
                    returnAudio.end()
                    Hub.log("局域网和中继都没连上，这一段不会开麦，也不会把按键送给 Typeless。")
                }
            }
            HoldKind.OPEN_MICROPHONE -> {
                if (holdPath != AudioPath.NONE) session?.submit(Atvv.MIC_OPEN)
            }
            HoldKind.STREAM_STARTED -> Hub.log("遥控器已开麦。")
            HoldKind.STREAM_ENDED -> {
                Hub.voiceHold.set(false)
                returnAudio.end()
                if (startSent) {
                    sendVoice(StreamMessage.Stop(atvvSession, sequence))
                    startSent = false
                }
            }
            HoldKind.CLOSE_MICROPHONE -> {
                atvvSession = action.session
                session?.submit(Atvv.micClose(action.session))
            }
            HoldKind.FAILURE -> {
                Hub.voiceHold.set(false)
                returnAudio.end()
                if (startSent) {
                    sendVoice(StreamMessage.Stop(atvvSession, sequence))
                    startSent = false
                }
                Hub.log(action.failureMessage ?: "语音控制失败。")
            }
            HoldKind.BUTTON -> Unit
        }
    }

    override fun onPcm(samples: ShortArray) {
        if (!startSent || holdPath == AudioPath.NONE) return
        sequence += 1
        sendVoice(StreamMessage.Audio(sequence, Atvv.SAMPLE_RATE, 1, samples))
    }

    private fun route(): AudioPath {
        val transport = lan?.probe()?.transport ?: LinkTransport.NONE
        return PathChoice.choose(
            lanConnected = lan?.isConnected == true,
            relayConnected = relay?.isConnected == true,
            transport = transport,
        )
    }

    private fun sendLive(message: StreamMessage) {
        when (route()) {
            AudioPath.LAN -> lan?.send(message)
            AudioPath.RELAY -> relay?.sendVoice(message)
            AudioPath.NONE -> Hub.log("映射按键送不出去：局域网和中继都没连上。")
        }
    }

    private fun sendVoice(message: StreamMessage) {
        when (holdPath) {
            AudioPath.LAN -> lan?.send(message)
            AudioPath.RELAY -> relay?.sendVoice(message)
            AudioPath.NONE -> Unit
        }
    }

    private fun openShellSegment() {
        if (startSent) return
        stopTabletMic()
        sequence = 0
        shellPcmFrames = 0
        shellPcmBytes = 0
        holdPath = route()
        if (holdPath == AudioPath.NONE) {
            returnAudio.end()
            Hub.log("Shell 助手已开麦，但局域网和中继都没连上，这段声音送不出去。")
            return
        }
        sendVoice(StreamMessage.Start(0, Atvv.SAMPLE_RATE, 1))
        startSent = true
        returnAudio.begin()
        Hub.voiceHold.set(true)
        Hub.log("遥控器麦克风已开麦。")
    }

    private fun startShellBridge() {
        if (shellBridge?.isRunning == true) return
        shellBridge?.stop()
        shellBridge = ShellAudioBridge(
            onHello = { software ->
                Hub.shellReady = true
                Hub.update {
                    copy(
                        shellReady = true,
                        identity = "Shell 助手已读到软件版本 $software。身份校验在助手里完成。",
                    )
                }
                Hub.log("Shell 助手已就绪（$software）。按住遥控器右上角语音键。")
            },
            onStart = { openShellSegment() },
            onPcm = { samples ->
                if (!startSent) openShellSegment()
                if (!startSent || holdPath == AudioPath.NONE) return@ShellAudioBridge
                sequence += 1
                shellPcmFrames += 1
                shellPcmBytes += samples.size * 2
                sendVoice(StreamMessage.Audio(sequence, Atvv.SAMPLE_RATE, 1, samples))
            },
            onStop = {
                returnAudio.end()
                if (startSent) {
                    sendVoice(StreamMessage.Stop(atvvSession, sequence))
                    startSent = false
                }
                Hub.voiceHold.set(false)
                val none = if (shellPcmFrames == 0 || shellPcmBytes == 0) "本段没有音频。" else ""
                val line = "应用转发本段：PCM $shellPcmFrames 帧 / $shellPcmBytes 字节。$none"
                Log.i("AtvvShell", line)
                Hub.log(line)
            },
            onGone = {
                if (Hub.shellReady) Hub.log("Shell 助手断开。遥控器麦克风暂停，助手重连后会恢复。")
                Hub.shellReady = false
                Hub.update { copy(shellReady = false) }
            },
        ).also { it.start() }
    }

    private fun onTabletMicKey(down: Boolean) {
        val edge = VoiceInput.talkEdge(
            keyCode = dev.rugong.tabletremotevoice.protocol.HidPolicy.KEYCODE_F5,
            keyUp = !down,
            repeatCount = 0,
            fromRemote = true,
            source = VoiceInput.source(Hub.atvvReady || Hub.shellReady, Prefs.tabletMicFallback(this)),
        )
        when (edge) {
            TalkEdge.START -> startTabletMic()
            TalkEdge.STOP -> stopTabletMic()
            null -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun startTabletMic() {
        if (Hub.atvvReady || Hub.shellReady || !Prefs.tabletMicFallback(this)) return
        if (!micRunning.compareAndSet(false, true)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micRunning.set(false)
            Hub.log("还没有麦克风权限。请点「改用平板麦克风」。")
            return
        }
        holdPath = route()
        if (holdPath == AudioPath.NONE) {
            micRunning.set(false)
            returnAudio.end()
            Hub.log("局域网和中继都没连上，平板麦克风也不会送出。")
            return
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                currentNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        }
        sequence = 0
        val min = AudioRecord.getMinBufferSize(
            Atvv.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            Atvv.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, 4096),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            micRunning.set(false)
            Hub.log("平板麦克风打开失败。")
            return
        }
        record.startRecording()
        audioRecord = record
        sendVoice(StreamMessage.Start(0, Atvv.SAMPLE_RATE, 1))
        startSent = true
        returnAudio.begin()
        Hub.voiceHold.set(true)
        Hub.log("正在使用平板麦克风。松开语音键结束。")
        micThread = Thread({
            val frame = ShortArray(Atvv.SAMPLES_PER_FRAME)
            while (micRunning.get()) {
                val count = record.read(frame, 0, frame.size)
                if (count > 0) {
                    sequence += 1
                    sendVoice(StreamMessage.Audio(sequence, Atvv.SAMPLE_RATE, 1, frame.copyOf(count)))
                }
            }
        }, "tablet-mic").also { it.start() }
    }

    private fun stopTabletMic() {
        if (!micRunning.getAndSet(false) && audioRecord == null) return
        micThread?.join(400)
        micThread = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release()
        audioRecord = null
        if (startSent) {
            returnAudio.end()
            sendVoice(StreamMessage.Stop(atvvSession, sequence))
            startSent = false
        }
        Hub.voiceHold.set(false)
        Hub.log("平板麦克风已停止。")
    }

    private fun currentNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun shutdown() {
        Hub.voiceHold.set(false)
        returnAudio.end(immediate = true)
        stopTabletMic()
        VoiceKeyBus.handler = null
        MappingBus.handler = null
        Hub.atvvReady = false
        Hub.shellReady = false
        shellBridge?.stop()
        shellBridge = null
        if (startSent) {
            sendVoice(StreamMessage.Stop(atvvSession, sequence))
            startSent = false
        }
        session?.close()
        session = null
        lan?.stop()
        lan = null
        relay?.stop()
        relay = null
        Hub.boundAddress = null
        Hub.update { copy(running = false, status = "已停止监听。") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_STOP = "dev.rugong.tabletremotevoice.STOP"
        const val EXTRA_ADDRESS = "address"
        private const val CHANNEL = "capture"
        private const val NOTIFICATION_ID = 7

        fun start(context: Context, address: String? = null) {
            val intent = Intent(context, VoiceCaptureService::class.java)
            if (address != null) intent.putExtra(EXTRA_ADDRESS, address)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, VoiceCaptureService::class.java).setAction(ACTION_STOP))
        }
    }
}
