package com.ricklearns.neon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.util.Log
import com.ricklearns.neon.link.GlassesSession
import com.ricklearns.neon.link.RayNeoDevice
import com.ricklearns.neon.voice.LocalStt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Owns the glasses link, voice and downloads for as long as Neon is on. The screen never touches the link:
 * it reads [AppState] and sends the actions below.
 */
class NeonService : Service(), VoiceCallbacks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private lateinit var bridge: BridgeClient
    private lateinit var stt: LocalStt
    private lateinit var downloader: ModelDownloader
    private lateinit var session: GlassesSession
    private var ready = false
    private var linkedAddress: String? = null
    private var setupJob: Job? = null
    private var sttWatch: Job? = null

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = SystemHooks.refresh(context)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppState.init(this)
        createChannels()
        // Must come first: Android kills the app if a foreground service doesn't promote itself promptly.
        try {
            startForeground(STATUS_ID, statusNotification(statusLine(AppState.current)), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: RuntimeException) { // Permission revoked, or a background restart Android doesn't allow.
            Log.w(TAG, "Can't run in the foreground", e)
            stopSelf()
            return
        }

        bridge = BridgeClient.get(this)
        stt = LocalStt(this) // Starts loading the model on its own thread.
        AppState.update { it.copy(sttStatus = SttStatus.LOADING, sttError = null) }
        downloader = ModelDownloader(this, stt)
        session = GlassesSession(this, bridge, stt, this) { AppState.current.followupSeconds * 1_000L }
        ready = true

        registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_EXPORTED)
        SystemHooks.refresh(this)
        watchStt()
        scope.launch {
            combine(session.connectionState, session.lastError, session.info, ::Triple).collect { (link, error, info) ->
                val conflict = error != null && SystemHooks.officialAppActive(this@NeonService)
                AppState.update {
                    it.copy(
                        connectionState = link,
                        connectionError = error,
                        // The session forgets everything on disconnect; HUD shots still want the firmware.
                        glassesInfo = info.copy(firmware = info.firmware ?: it.glassesInfo.firmware),
                        officialAppActive = if (error != null) conflict else it.officialAppActive,
                    )
                }
            }
        }
        scope.launch {
            AppState.state.map(::statusLine).distinctUntilChanged().collect { notifications.notify(STATUS_ID, statusNotification(it)) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ready) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_SETUP -> findGlasses()
            ACTION_PICK -> pick(intent.getStringExtra(EXTRA_BLE_ADDRESS))
            ACTION_RECONNECT -> if (linkedAddress == null) link() else session.reconnectNow()
            ACTION_DOWNLOAD -> { link(); downloadModel() }
            else -> link()
        }
        if (!AppState.current.enabled && setupJob?.isActive != true && AppState.current.setupChoices.isEmpty()) stopSelf()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (ready) {
            unregisterReceiver(bluetoothReceiver)
            session.close()
            bridge.stopWaiting()
            // Releasing waits for a load or decode in progress, so keep it off the main thread.
            val closing = stt
            Thread({ closing.release() }, "neon-stt-release").start()
        }
        AppState.clearLive()
        super.onDestroy()
    }

    // ---- Link ----

    /** Connects to the saved glasses. Does nothing if that link is already being maintained. */
    private fun link() {
        val state = AppState.current
        val address = state.savedAddress
        if (!state.enabled || address == null || address == linkedAddress) return
        linkedAddress = address
        session.connect(address, state.savedBleAddress)
    }

    private fun findGlasses() {
        if (setupJob?.isActive == true) return
        AppState.update { it.copy(setupPhase = SetupPhase.SEARCHING, setupChoices = emptyList()) }
        setupJob = scope.launch {
            val bonded = try {
                session.findBondedGlasses()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Looking for bonded glasses failed", e)
                null
            }
            if (bonded != null) {
                adopt(bonded)
                return@launch
            }
            val scanned = try {
                session.scanGlasses()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Scanning for glasses failed", e)
                emptyList()
            }
            if (scanned.isEmpty()) {
                AppState.update { it.copy(setupPhase = SetupPhase.NOT_FOUND) }
                if (!AppState.current.enabled) stopSelf()
            } else {
                // Always confirm unbonded scan hits (showing name and address) before adopting.
                AppState.update { it.copy(setupPhase = SetupPhase.IDLE, setupChoices = scanned) }
            }
        }
    }

    private fun pick(bleAddress: String?) {
        AppState.current.setupChoices.firstOrNull { it.bleAddress == bleAddress }?.let(::adopt)
    }

    private fun adopt(device: RayNeoDevice) {
        AppState.rememberGlasses(device)
        link()
    }

    // ---- Voice model ----

    private fun downloadModel() {
        if (downloader.active) return
        sttWatch?.cancel()
        scope.launch {
            downloader.download()
            if (AppState.current.sttStatus == SttStatus.LOADING) watchStt()
        }
    }

    /** [SpeechTranscriber] has no change callback, so follow a load until it settles. */
    private fun watchStt() {
        sttWatch?.cancel()
        sttWatch = scope.launch {
            repeat(120) {
                delay(300)
                publishStt()
                if (stt.status() == SttStatus.READY || stt.status() == SttStatus.FAILED) return@launch
            }
        }
    }

    private fun publishStt() {
        if (downloader.active) return
        val status = stt.status()
        val now = AppState.current
        // Loading reports MISSING when there are no files; don't let that hide why a download failed.
        if (status == now.sttStatus || (status == SttStatus.MISSING && now.sttStatus == SttStatus.FAILED)) return
        AppState.update {
            it.copy(sttStatus = status, sttError = if (status == SttStatus.FAILED) "Voice model didn't load" else null)
        }
    }

    // ---- VoiceCallbacks (any thread) ----

    override fun onTurnPhaseChanged(phase: TurnPhase, statusText: String?) {
        AppState.update { it.copy(turnPhase = phase, turnStatusText = statusText) }
        if (phase == TurnPhase.IDLE) publishStt()
    }

    override fun onExchangeUpdated(exchange: Exchange) = AppState.recordExchange(exchange)

    /** "Save that": the exchange on the card is always the last one with an answer. */
    override fun onScreenshotRequested(): Boolean {
        val state = AppState.current
        val exchange = state.lastExchange ?: return false
        val uri = HudShot.save(this, exchange, state.lastExchangeModel, state.glassesInfo.firmware) ?: return false
        AppState.setShotUri(exchange.requestId, uri.toString())
        return true
    }

    /** When [notifyGlasses] is true the voice layer sends it to the lens itself; the phone is the fallback. */
    override fun onDeferredAnswer(exchange: Exchange, notifyGlasses: Boolean) {
        AppState.recordExchange(exchange)
        if (!notifyGlasses) notifications.notify(ANSWER_ID, answerNotification(exchange))
    }

    override fun onBridgeError(message: String, kind: ErrorKind) {
        // BridgeClient has already diagnosed anything about reaching the bridge. If it saw no problem, the
        // bridge is fine and the turn itself failed, so show the message rather than "can't reach".
        if (kind != ErrorKind.NONE && AppState.current.bridgeError == ErrorKind.NONE) AppState.setBridgeError(ErrorKind.OTHER, message)
    }

    // ---- Notifications ----

    private fun createChannels() {
        notifications.createNotificationChannels(
            listOf(
                NotificationChannel(STATUS_CHANNEL, "Connection status", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows that T3 RayNeo Lens is on"
                    setShowBadge(false)
                },
                NotificationChannel(ANSWER_CHANNEL, "Answers", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Answers that arrive while your glasses are disconnected"
                },
            ),
        )
    }

    private fun statusNotification(text: String): Notification =
        Notification.Builder(this, STATUS_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_neon)
            .setColor(getColor(R.color.emerald))
            .setContentTitle(text)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_neon), "Reconnect",
                    PendingIntent.getForegroundService(
                        this, 1, Intent(this, NeonService::class.java).setAction(ACTION_RECONNECT), PendingIntent.FLAG_IMMUTABLE,
                    ),
                ).build(),
            )
            .build()

    private fun answerNotification(exchange: Exchange): Notification {
        val reply = exchange.readableReply()
        return Notification.Builder(this, ANSWER_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_neon)
            .setColor(getColor(R.color.emerald))
            .setContentTitle(exchange.prompt.ifBlank { "T3 RayNeo Lens" })
            .setContentText(reply)
            .setStyle(Notification.BigTextStyle().bigText(reply))
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun statusLine(s: NeonState): String {
        val name = s.glassesName
        val battery = s.glassesInfo.battery?.let { " · $it%" }.orEmpty()
        return when {
            s.bluetoothOff -> "Bluetooth is off"
            s.linkStopped -> "$name · Needs attention"
            s.connectionState != ConnectionState.CONNECTED -> "Looking for your glasses"
            s.turnPhase == TurnPhase.LISTENING -> "$name$battery · Listening"
            s.turnPhase == TurnPhase.TRANSCRIBING || s.turnPhase == TurnPhase.THINKING -> "$name$battery · Thinking"
            s.turnPhase == TurnPhase.ANSWERING -> "$name$battery · Answering"
            s.bridgeError != ErrorKind.NONE && s.bridgeError != ErrorKind.OTHER -> "$name$battery · Bridge offline"
            else -> "$name$battery · Listening for Hey RayNeo"
        }
    }

    companion object {
        private const val TAG = "NeonService"
        private const val STATUS_CHANNEL = "status"
        private const val ANSWER_CHANNEL = "answers"
        private const val STATUS_ID = 1
        private const val ANSWER_ID = 2

        const val ACTION_SETUP = "com.ricklearns.neon.SETUP"
        const val ACTION_PICK = "com.ricklearns.neon.PICK"
        const val ACTION_RECONNECT = "com.ricklearns.neon.RECONNECT"
        const val ACTION_DOWNLOAD = "com.ricklearns.neon.DOWNLOAD"
        const val EXTRA_BLE_ADDRESS = "bleAddress"

        /**
         * Starts the service, or sends an action to the running one. Returns false without Nearby devices
         * access, which a `connectedDevice` service requires, or when Android refuses a background start.
         */
        fun start(context: Context, action: String? = null, configure: Intent.() -> Unit = {}): Boolean {
            if (!SystemHooks.canUseBluetooth(context)) return false
            return try {
                context.startForegroundService(Intent(context, NeonService::class.java).setAction(action).apply(configure))
                true
            } catch (e: IllegalStateException) { // ForegroundServiceStartNotAllowedException
                Log.w(TAG, "Android refused to start Neon in the background", e)
                false
            }
        }

        /** Turns Neon off for good (it stays off after a reboot) and frees the glasses for other apps. */
        fun turnOff(context: Context) {
            AppState.update { it.copy(enabled = false, setupChoices = emptyList()) }
            context.stopService(Intent(context, NeonService::class.java))
        }
    }
}
