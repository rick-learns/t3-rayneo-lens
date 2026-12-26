@file:Suppress("MissingPermission")
package com.ricklearns.neon.link

import android.bluetooth.BluetoothManager
import android.content.Context
import com.ricklearns.neon.*
import com.ricklearns.neon.protocol.*
import com.ricklearns.neon.voice.VoiceAssistant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/** One instance for each RFCOMM connection. Repeated paused broadcasts can follow a close. */
internal class PausedPages {
    private val closed = mutableSetOf<String>()
    fun closeOnce(page: GlassesEvent.Paused): Command? =
        if (closed.add(page.sid)) Commands.pageClose(page.sid, prompt = true) else null
}

class GlassesSession(
    context: Context,
    bridge: AssistantBridge,
    transcriber: SpeechTranscriber,
    callbacks: VoiceCallbacks,
    followupTimeoutMsProvider: () -> Long,
) : AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var selected = emptyList<String>()
    private var receiver: ReconnectTriggers.Receiver? = null
    private val link = RayNeoLink(app) { selected.getOrNull(1) }
    val connectionState: StateFlow<ConnectionState> = link.connectionState
    val lastError: StateFlow<String?> = link.lastError
    private val status = MutableStateFlow(GlassesInfo())
    val info: StateFlow<GlassesInfo> = status.asStateFlow()
    private val sequence = AtomicInteger(0x4000)
    private val writes = Mutex()
    private val voice = VoiceAssistant(app, bridge, transcriber, callbacks, ::send, ::sendNotification,
        { connectionState.value == ConnectionState.CONNECTED }, followupTimeoutMsProvider)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connectionState.collectLatest { state ->
                if (state != ConnectionState.CONNECTED) {
                    status.value = GlassesInfo()
                    voice.disconnected()
                    return@collectLatest
                }
                val pages = PausedPages()
                coroutineScope {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        link.frames.collect { frame ->
                            val event = runCatching { EventParser.parse(frame) }.getOrNull() ?: return@collect
                            when (event) {
                                is GlassesEvent.Status -> status.update { old ->
                                    GlassesInfo(event.battery ?: old.battery, event.firmware ?: old.firmware,
                                        event.brightness ?: old.brightness)
                                }
                                is GlassesEvent.Paused -> pages.closeOnce(event)?.let { runCatching { send(it) } }
                                else -> voice.accept(event)
                            }
                        }
                    }
                    while (isActive) {
                        runCatching {
                            send(Commands.generalStatus())
                            send(Commands.firmwareVersion())
                            send(Commands.firmwareBattery())
                        }
                        delay(60_000)
                    }
                }
            }
        }
    }

    fun findBondedGlasses(): RayNeoDevice? = try {
        app.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
            ?.firstOrNull { it.name?.contains("RayNeo", ignoreCase = true) == true }
            ?.let { RayNeoDevice(it.name ?: "RayNeo", it.address, it.address) }
    } catch (_: SecurityException) { null }

    suspend fun scanGlasses(timeoutMs: Long = 8_000): List<RayNeoDevice> {
        val results = mutableListOf<RayNeoDevice>()
        val failed = CompletableDeferred<String>()
        val scan = BleAuthenticator(app).scan({ synchronized(results) { results.add(it) } },
            { failed.complete(it) }, timeoutMs)
        try {
            withTimeoutOrNull(timeoutMs) { failed.await() }?.let { error(it) }
        } finally { scan.close() }
        return synchronized(results) { results.toList() }
    }

    @Synchronized fun connect(address: String, bleAddress: String? = null) {
        check(scope.isActive)
        selected = listOfNotNull(address, bleAddress)
        if (receiver == null) {
            receiver = ReconnectTriggers.Receiver(app, { selected }) { link.wake(it.reason, it.userAction) }
        }
        link.connect(address)
    }

    @Synchronized fun reconnectNow() {
        selected.firstOrNull()?.let { link.connect(it, "manual reconnect") }
    }

    @Synchronized fun disconnect() {
        selected = emptyList()
        receiver?.close()
        receiver = null
        link.disconnect()
        status.value = GlassesInfo()
    }

    private suspend fun write(command: Command) {
        withTimeout(5_000) { link.send(command.frame(sequence.getAndIncrement())) }
    }

    private suspend fun send(command: Command) = writes.withLock { write(command) }

    suspend fun sendNotification(title: String, body: String) = writes.withLock {
        write(Commands.notificationSwitch(true))
        write(Commands.notification(title, body))
    }

    @Synchronized override fun close() {
        disconnect()
        scope.cancel()
        voice.close()
        link.close()
    }
}
