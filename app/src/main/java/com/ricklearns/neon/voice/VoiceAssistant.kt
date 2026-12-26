// Copyright (c) 2026 RayNeo iO HUD contributors (MIT)
// SPDX-License-Identifier: MIT
package com.ricklearns.neon.voice

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.ricklearns.neon.*
import com.ricklearns.neon.protocol.Command
import com.ricklearns.neon.protocol.Commands
import com.ricklearns.neon.protocol.GlassesEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

internal interface WakeLease {
    fun acquire()
    fun release()
}

private class AndroidWakeLease(context: Context) : WakeLease {
    private val lock = checkNotNull(context.getSystemService(PowerManager::class.java))
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RayNeoNeon:voice")
        .apply { setReferenceCounted(false) }

    override fun acquire() = lock.acquire(60_000L)
    override fun release() { if (lock.isHeld) lock.release() }
}

private sealed interface VoiceEvent {
    data class Incoming(val event: GlassesEvent) : VoiceEvent
    data object Disconnected : VoiceEvent
    data class Tick(val id: String) : VoiceEvent
    data class ThinkingKeepalive(val id: String) : VoiceEvent
    data class Transcript(val id: String, val text: String?) : VoiceEvent
    data class Answer(val id: String, val response: AskResponse) : VoiceEvent
    data class Failure(val id: String, val kind: ErrorKind) : VoiceEvent
    data class Exit(val id: String) : VoiceEvent
}

/**
 * All native UI transitions, decoder calls and audio samples pass through one consumer. Only
 * slow operations leave the consumer. Results carry the originating turn ID to reject stale work.
 */
internal class VoiceAssistant(
    private val bridge: AssistantBridge,
    private val transcriber: SpeechTranscriber,
    private val callbacks: VoiceCallbacks,
    private val send: suspend (Command) -> Unit,
    private val notify: suspend (String, String) -> Unit,
    private val connected: () -> Boolean,
    private val lease: WakeLease,
    private val followupTimeoutMsProvider: () -> Long = { 5_000L },
    private val decoderFactory: () -> PacketDecoder = ::OpusDecoder,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    dispatcher: CoroutineDispatcher? = null,
) : AutoCloseable {
    constructor(context: Context, bridge: AssistantBridge, transcriber: SpeechTranscriber, callbacks: VoiceCallbacks,
                send: suspend (Command) -> Unit, notify: suspend (String, String) -> Unit, connected: () -> Boolean,
                followupTimeoutMsProvider: () -> Long) :
        this(bridge, transcriber, callbacks, send, notify, connected, AndroidWakeLease(context), followupTimeoutMsProvider)

    private enum class State { IDLE, LISTENING, TRANSCRIBING, THINKING, ANSWERED, CLOSING }
    private val worker = if (dispatcher == null) Executors.newSingleThreadExecutor { Thread(it, "neon-voice") }
        .asCoroutineDispatcher() else null
    private val scope = CoroutineScope(SupervisorJob() + (dispatcher ?: checkNotNull(worker)))
    private val events = Channel<VoiceEvent>(128)
    private val client = newId()
    private var state = State.IDLE
    private var id = ""
    private var prompt = ""
    private var decoder: PacketDecoder? = null
    private var vad: Vad? = null
    private var started = 0L
    private var lastPacket = 0L
    private var task: Job? = null
    private var keepalive: Job? = null
    private var holding = false

    init {
        scope.launch {
            try {
                for (event in events) {
                    try { handle(event) }
                    catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        // A failed write or malformed packet must never take down the consumer.
                        if (state != State.IDLE) runCatching { stopNative() }
                        reset()
                    }
                }
            } finally { reset() }
        }.invokeOnCompletion { worker?.close() }
    }

    suspend fun accept(event: GlassesEvent) = events.send(VoiceEvent.Incoming(event))
    suspend fun disconnected() = events.send(VoiceEvent.Disconnected)

    private suspend fun handle(event: VoiceEvent) {
        when (event) {
            is VoiceEvent.Incoming -> when (val input = event.event) {
                is GlassesEvent.Wake -> if (!input.nextRound || state == State.ANSWERED) wake(input.nextRound)
                is GlassesEvent.Audio -> if (state == State.LISTENING) audio(input.packet)
                GlassesEvent.AssistantExit -> reset()
                else -> Unit
            }
            VoiceEvent.Disconnected -> reset()
            is VoiceEvent.Tick -> if (event.id == id && state == State.LISTENING) {
                val time = now()
                if (checkNotNull(vad).expired(time - started, time - lastPacket)) finishCapture()
            }
            is VoiceEvent.ThinkingKeepalive -> if (event.id == id && state == State.THINKING) {
                // Keep the RayNeo iO native 0x0D screen awake while the model thinks.
                send(Commands.assistantState(3))
            }
            is VoiceEvent.Transcript -> if (event.id == id) transcript(event.text)
            is VoiceEvent.Answer -> if (event.id == id) answer(event.response)
            is VoiceEvent.Exit -> if (event.id == id) stopNative()
            is VoiceEvent.Failure -> if (event.id == id) {
                callbacks.onBridgeError("Assistant unavailable.", event.kind)
                display("Assistant unavailable.", true)
            }
        }
    }

    private suspend fun wake(followup: Boolean) {
        reset()
        id = newId()
        state = State.LISTENING
        lease.acquire()
        holding = true
        started = now()
        lastPacket = started
        vad = Vad(if (followup) followupTimeoutMsProvider() else 6_000)
        decoder = decoderFactory()
        callbacks.onTurnPhaseChanged(TurnPhase.LISTENING)
        send(Commands.assistantRecorder(true))
        send(Commands.assistantState(1))
        val turn = id
        task = scope.launch {
            while (isActive) {
                delay(50)
                events.send(VoiceEvent.Tick(turn))
            }
        }
    }

    private suspend fun audio(packet: ByteArray) {
        val detector = checkNotNull(vad)
        val wasSpeaking = detector.heardSpeech
        val samples = checkNotNull(decoder).decode(packet)
        if (samples.isEmpty()) return
        lastPacket = now()
        detector.feed(samples)
        if (!wasSpeaking && detector.heardSpeech) send(Commands.assistantVad(1))
        if (detector.finished) finishCapture()
    }

    private suspend fun finishCapture() {
        task?.cancel()
        val detector = checkNotNull(vad)
        vad = null
        decoder?.close()
        decoder = null
        state = State.TRANSCRIBING
        send(Commands.assistantRecorder(false))
        send(Commands.assistantVad(if (detector.heardSpeech) 2 else 3))
        if (!detector.heardSpeech) return stopNative()
        send(Commands.assistantState(3))
        callbacks.onTurnPhaseChanged(TurnPhase.TRANSCRIBING)
        val pcm = detector.bytes()
        background { turn ->
            val text = transcriber.transcribePcm16(pcm) ?: bridge.transcribeFallback(wav(pcm))
            VoiceEvent.Transcript(turn, text?.trim())
        }
    }

    private fun background(block: suspend (String) -> VoiceEvent) {
        val turn = id
        task = scope.launch(io) {
            val result = try { block(turn) } catch (e: Exception) {
                ensureActive()
                VoiceEvent.Failure(turn, errorKind(e))
            }
            events.send(result)
        }
    }

    private suspend fun transcript(text: String?) {
        if (text == null) return display("Speech recognition unavailable.", true)
        if (text.isBlank() || isExitPhrase(text)) return stopNative()
        prompt = text
        send(Commands.assistantAsr(text))
        if (isScreenshotRequest(text)) {
            val saved = callbacks.onScreenshotRequested()
            return display(if (saved) "Saved HUD shot to your phone." else "No HUD shot saved.", true)
        }
        state = State.THINKING
        callbacks.onTurnPhaseChanged(TurnPhase.THINKING)
        val turn = id
        keepalive?.cancel()
        keepalive = scope.launch {
            while (isActive) {
                delay(THINKING_KEEPALIVE_MS)
                events.send(VoiceEvent.ThinkingKeepalive(turn))
            }
        }
        background { t -> VoiceEvent.Answer(t, bridge.ask(t, text)) }
    }

    private suspend fun answer(response: AskResponse) {
        check(response.requestId == id)
        keepalive?.cancel()
        keepalive = null
        if (response.status == "working") {
            pollLater(id, prompt)
            return display("Still working. I'll ping you.", true)
        }
        if (response.status == "error") callbacks.onBridgeError("T3 request failed.", ErrorKind.OTHER)
        val exchange = response.exchange(prompt)
        if (exchange.reply.isNotBlank()) callbacks.onExchangeUpdated(exchange)
        if (response.endSession && exchange.displayReply.isBlank()) return stopNative()
        display(exchange.displayReply.ifBlank { "Done." }, response.endSession)
    }

    private suspend fun display(text: String, endSession: Boolean) {
        // Firmware can emit type 11 immediately upon receiving either answer frame.
        state = if (endSession) State.CLOSING else State.ANSWERED
        callbacks.onTurnPhaseChanged(TurnPhase.ANSWERING)
        send(Commands.assistantState(3))
        send(Commands.assistantAnswer(id, client, prompt, text))
        send(Commands.assistantDone())
        if (endSession) {
            val turn = id
            task = scope.launch { delay(2_200); events.send(VoiceEvent.Exit(turn)) }
        } else {
            releaseLease()
            callbacks.onTurnPhaseChanged(TurnPhase.IDLE)
        }
    }

    private fun pollLater(turn: String, question: String) {
        scope.launch {
            var unauthorized = false
            val result = withTimeoutOrNull(600_000L) {
                var backoff = 2_000L
                var response: AskResponse? = null
                while (response == null) {
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(15_000L)
                    try {
                        val polled = withContext(io) { bridge.poll(turn) }
                        if (polled.requestId == turn && polled.status != "working") response = polled
                    } catch (e: Exception) {
                        ensureActive()
                        if (errorKind(e) == ErrorKind.UNAUTHORIZED) {
                            callbacks.onBridgeError("Bridge authorization failed.", ErrorKind.UNAUTHORIZED)
                            unauthorized = true
                            return@withTimeoutOrNull null
                        }
                    }
                }
                response
            }
            if (unauthorized) return@launch
            if (result == null) {
                callbacks.onBridgeError("Answer timed out. Check T3.", ErrorKind.BRIDGE_UNREACHABLE)
                return@launch
            }
            // An unusually fast first poll can finish during the handoff's sign-off hold.
            while (state == State.CLOSING && id == turn) delay(50)
            val exchange = result.exchange(question)
            // Report actual delivery so NeonService can fall back to the phone on a link failure.
            val delivered = connected() && exchange.displayReply.isNotBlank() && runCatching {
                notify("Neon", exchange.displayReply.take(220))
            }.isSuccess
            ensureActive()
            callbacks.onDeferredAnswer(exchange, delivered)
        }
    }

    private suspend fun stopNative() {
        val recording = state == State.LISTENING
        state = State.CLOSING
        try {
            if (recording) send(Commands.assistantRecorder(false))
            send(Commands.assistantExit())
        } finally { reset() }
    }

    private fun releaseLease() {
        if (holding) {
            holding = false
            runCatching { lease.release() }
        }
    }

    private fun reset() {
        task?.cancel()
        task = null
        keepalive?.cancel()
        keepalive = null
        runCatching { decoder?.close() }
        decoder = null
        vad = null
        id = ""
        prompt = ""
        if (state != State.IDLE) {
            state = State.IDLE
            releaseLease()
            runCatching { callbacks.onTurnPhaseChanged(TurnPhase.IDLE) }
        }
    }

    override fun close() {
        scope.cancel()
        events.cancel()
    }

    private fun newId() = UUID.randomUUID().toString().replace("-", "")
    private fun AskResponse.exchange(question: String) = Exchange(
        requestId, question, reply, displayReply.ifBlank { reply.take(1024) }, System.currentTimeMillis(),
    )
    private fun errorKind(e: Exception) = when {
        e is BridgeException -> e.kind
        e.message?.contains("401") == true -> ErrorKind.UNAUTHORIZED
        e is IOException -> ErrorKind.BRIDGE_UNREACHABLE
        else -> ErrorKind.OTHER
    }

    private companion object {
        const val THINKING_KEEPALIVE_MS = 5_000L
    }
}
