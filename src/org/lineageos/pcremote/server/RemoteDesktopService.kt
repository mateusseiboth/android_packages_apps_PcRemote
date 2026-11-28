package org.lineageos.pcremote.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import java.util.concurrent.Executors
import org.lineageos.pcremote.R
import org.lineageos.pcremote.ui.RemoteSettingsActivity

/**
 * Remote access while the switch is on: the RDP server listens on the chosen port, and while
 * someone is connected the display is mirrored, input injected, clipboard and sound shared.
 * Nothing listens while the switch is off.
 */
class RemoteDesktopService : Service(), ServerCallbacks {
    private lateinit var settings: RemoteSettings
    private lateinit var mirror: ScreenMirror
    private lateinit var input: InputInjector
    private lateinit var clipboard: ClipboardSync
    private lateinit var audio: AudioLoopback
    /** Starting and stopping the server can take a moment (certificate, threads): off the main thread. */
    private val lifecycle = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    private var sharing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = RemoteSettings.get(this)
        mirror = ScreenMirror(this)
        input = InputInjector(this)
        clipboard = ClipboardSync(this)
        audio = AudioLoopback(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val config = settings.config.value
        if (intent?.action == ACTION_DISCONNECT) RemoteState.clients.value.forEach { RemoteNative.disconnect(it.id) }
        if (!config.enabled || !config.hasPassword) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        val restart = intent?.action == ACTION_RESTART
        lifecycle.execute {
            if (restart && running) stopServer()
            if (!running) startServer(settings.config.value)
        }
        return START_STICKY
    }

    private fun stopServer() {
        mainExecutor.execute { stopSharing() }
        RemoteNative.stop()
        running = false
    }

    private fun startServer(config: RemoteConfig) {
        settings.writeSamFile()
        val (width, height) = mirror.currentSize()
        running = RemoteNative.start(settings.configDir.absolutePath, config.port, settings.samFile.absolutePath, width, height, this)
        RemoteState.setStatus(if (running) ServerStatus.LISTENING else ServerStatus.FAILED)
        if (!running) {
            Log.e(TAG, "remote desktop server failed on port ${config.port}")
            mainExecutor.execute { stopSelf() }
            return
        }
        PointerShape.send(this)
        clipboard.start()
    }

    override fun onDestroy() {
        stopSharing()
        clipboard.stop()
        lifecycle.execute {
            if (running) RemoteNative.stop()
            running = false
            if (RemoteState.status.value == ServerStatus.LISTENING) RemoteState.setStatus(ServerStatus.STOPPED)
        }
        lifecycle.shutdown()
        mirror.quit()
        super.onDestroy()
    }

    /** The screen and sound are captured only while someone is connected. */
    private fun startSharing() {
        if (sharing) return
        sharing = true
        mirror.start()
        audio.start()
    }

    private fun stopSharing() {
        if (!sharing) return
        sharing = false
        mirror.stop()
        audio.stop()
    }

    // ---- ServerCallbacks (FreeRDP threads) ----

    override fun onKeyboard(flags: Int, code: Int, unused: Int) = input.onKeyboard(flags, code)

    override fun onUnicode(flags: Int, code: Int, unused: Int) = input.onUnicode(flags, code)

    override fun onMouse(flags: Int, x: Int, y: Int) = input.onMouse(flags, x, y)

    override fun onExtendedMouse(flags: Int, x: Int, y: Int) = input.onExtendedMouse(flags, x, y)

    override fun onSynchronize(flags: Int, unused: Int, unused2: Int) = input.onSynchronize(flags)

    override fun onClientsChanged(clients: Array<String>) {
        val list = clients.mapNotNull(RemoteClient::parse)
        RemoteState.setClients(list)
        mainExecutor.execute {
            if (list.isEmpty()) stopSharing() else startSharing()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
    }

    override fun onRemoteClipboardText(text: String) {
        clipboard.onClientText(text)
    }

    // ---- notification ----

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ON, getString(R.string.channel_listening), NotificationManager.IMPORTANCE_MIN))
        manager.createNotificationChannel(NotificationChannel(CHANNEL_CONNECTED, getString(R.string.channel_connected), NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
        })
    }

    /** Quiet while waiting; a visible status bar icon while someone is connected. */
    private fun notification(): Notification {
        val clients = RemoteState.clients.value
        val open = PendingIntent.getActivity(this, 0, Intent(this, RemoteSettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, if (clients.isEmpty()) CHANNEL_ON else CHANNEL_CONNECTED)
            .setSmallIcon(R.drawable.ic_remote_desktop)
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (clients.isEmpty()) {
            val config = settings.config.value
            val address = NetworkAddresses.current(this).firstOrNull()?.let { addressText(it, config.port) }
            return builder.setContentTitle(getString(R.string.notification_on))
                .setContentText(address?.let { getString(R.string.notification_on_text, it) } ?: getString(R.string.notification_no_network))
                .build()
        }
        val disconnect = PendingIntent.getService(this, 1, Intent(this, RemoteDesktopService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
        return builder.setContentTitle(getString(R.string.notification_connected))
            .setContentText(clients.joinToString(", ") { it.address })
            .setColorized(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_disconnect), disconnect).build())
            .build()
    }

    companion object {
        private const val TAG = "PcRemote"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ON = "listening"
        private const val CHANNEL_CONNECTED = "connected"
        private const val ACTION_DISCONNECT = "org.lineageos.pcremote.DISCONNECT"
        private const val ACTION_RESTART = "org.lineageos.pcremote.RESTART"

        /** Starts or stops the service to match the switch. */
        fun sync(context: Context) {
            val intent = Intent(context, RemoteDesktopService::class.java)
            val config = RemoteSettings.get(context).config.value
            if (config.enabled && config.hasPassword) context.startForegroundService(intent) else context.stopService(intent)
        }

        /** After a new port or password: listen again with them. */
        fun restart(context: Context) {
            val config = RemoteSettings.get(context).config.value
            if (!config.enabled || !config.hasPassword) return
            context.startForegroundService(Intent(context, RemoteDesktopService::class.java).setAction(ACTION_RESTART))
        }

        fun addressText(address: String, port: Int): String {
            val host = if (address.contains(':')) "[$address]" else address
            return if (port == RemoteConfig.DEFAULT_PORT) host else "$host:$port"
        }
    }
}
