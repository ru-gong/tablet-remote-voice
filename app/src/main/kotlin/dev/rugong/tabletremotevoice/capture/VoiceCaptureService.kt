// SPDX-License-Identifier: GPL-3.0-only

package dev.rugong.tabletremotevoice.capture

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.rugong.tabletremotevoice.Hub
import dev.rugong.tabletremotevoice.Prefs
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
                            status = "有多只已配对设备。请点下面的一只，确认是手里的 RC003-MS。不会自动猜。",
                        )
                    }
                    null
                }
                dev.rugong.tabletremotevoice.protocol.RemotePick.None -> {
                    Hub.log("系统蓝牙里没有已配对的低功耗设备。请先在系统设置里配对小米蓝牙遥控器 2 Pro。")
                    null
                }
            }
        } ?: return
        Hub.boundAddress = device.address
        Hub.update { copy(running = true, choices = emptyList()) }
        session?.close()
        session = AtvvSession(this, device, Prefs.diagnostic(this), this).also { it.start() }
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
        Hub.log("可以按住遥控器右上角语音键。平板自带麦克风不会打开。")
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
                } else {
                    startSent = false
                    Hub.log("局域网和中继都没连上，这一段不会开麦，也不会把按键送给 Typeless。")
                }
            }
            HoldKind.OPEN_MICROPHONE -> {
                if (holdPath != AudioPath.NONE) session?.submit(Atvv.MIC_OPEN)
            }
            HoldKind.STREAM_STARTED -> Hub.log("遥控器已开麦。")
            HoldKind.STREAM_ENDED -> {
                Hub.voiceHold.set(false)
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

    private fun sendVoice(message: StreamMessage) {
        when (holdPath) {
            AudioPath.LAN -> lan?.send(message)
            AudioPath.RELAY -> relay?.sendVoice(message)
            AudioPath.NONE -> Unit
        }
    }

    private fun shutdown() {
        Hub.voiceHold.set(false)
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
