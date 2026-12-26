package com.ricklearns.neon.voice

import com.ricklearns.neon.*
import com.ricklearns.neon.protocol.Command
import com.ricklearns.neon.protocol.GlassesEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAssistantTest {
    private class Fixture(val scheduler: TestCoroutineScheduler) :
        VoiceCallbacks, AssistantBridge, SpeechTranscriber, WakeLease {
        val commands = mutableListOf<Command>()
        val phases = mutableListOf<TurnPhase>()
        val packets = mutableListOf<Int>()
        val polls = mutableListOf<Long>()
        val notifications = mutableListOf<String>()
        val errors = mutableListOf<ErrorKind>()
        var transcript: String? = "stop the deploy"
        var result = "done"
        var end = false
        var held = false
        var locks = 0
        var releases = 0
        var decodersClosed = 0
        var shots = 0
        var asks = 0
        var failWrite = false
        var fallback = false
        var failDecode = false
        var connected = true
        var exchange: Exchange? = null
        var deferred: Pair<Exchange, Boolean>? = null
        var nextRoundOnAnswer = false
        var busyPolls = 3
        var askWait = 0L
        val dispatcher = StandardTestDispatcher(scheduler)
        val voice: VoiceAssistant = VoiceAssistant(
            this, this, this, ::send, { _, body -> notifications.add(body) }, { connected }, this, { 2_000L },
            decoderFactory = {
                object : PacketDecoder {
                    override fun decode(packet: ByteArray): ShortArray {
                        if (failDecode) error("decoder")
                        val value = packet[0].toInt()
                        packets.add(value)
                        return if (value == 0) ShortArray(700 * 16) else ShortArray(10 * 16) { 1000 }
                    }
                    override fun close() { decodersClosed++ }
                }
            },
            now = { scheduler.currentTime }, io = dispatcher, dispatcher = dispatcher,
        )

        private suspend fun send(command: Command) {
            if (failWrite) throw IOException()
            commands.add(command)
            if (nextRoundOnAnswer && command.envelope.type == 32) voice.accept(GlassesEvent.Wake(true))
        }
        suspend fun speak() {
            voice.accept(GlassesEvent.Wake(false))
            for (value in 1..14) voice.accept(GlassesEvent.Audio(byteArrayOf(value.toByte())))
            voice.accept(GlassesEvent.Audio(byteArrayOf(0)))
            scheduler.runCurrent()
        }
        fun types() = commands.map { it.envelope.type }
        fun advance(ms: Long) { scheduler.advanceTimeBy(ms); scheduler.runCurrent() }
        override fun acquire() { assertFalse(held); held = true; locks++ }
        override fun release() { assertTrue(held); held = false; releases++ }
        override fun onTurnPhaseChanged(phase: TurnPhase, statusText: String?) { phases.add(phase) }
        override fun onExchangeUpdated(exchange: Exchange) { this.exchange = exchange }
        override fun onScreenshotRequested(): Boolean { shots++; return true }
        override fun onDeferredAnswer(exchange: Exchange, notifyGlasses: Boolean) { deferred = exchange to notifyGlasses }
        override fun onBridgeError(message: String, kind: ErrorKind) { errors.add(kind) }
        override fun status() = SttStatus.READY
        override fun reloadAsync() {}
        override fun transcribePcm16(pcmBytes: ByteArray, sampleRate: Int): String? {
            assertEquals(840 * 32, pcmBytes.size)
            return transcript
        }
        override suspend fun transcribeFallback(wavBytes: ByteArray): String {
            assertEquals("RIFF", String(wavBytes, 0, 4))
            fallback = true
            return "fallback"
        }
        override suspend fun ask(requestId: String, prompt: String): AskResponse {
            asks++
            delay(askWait)
            if (result == "throw") throw BridgeException(ErrorKind.NO_INTERNET, "Offline")
            return AskResponse(requestId, result, prompt, "reply", "display", end, null)
        }
        override suspend fun poll(requestId: String): AskResponse {
            polls.add(scheduler.currentTime)
            val status = if (polls.size > busyPolls) "done" else "working"
            return AskResponse(requestId, status, "", "deferred", "final", false, null)
        }
    }

    private fun checkVoice(block: suspend Fixture.() -> Unit) = runTest {
        val f = Fixture(testScheduler)
        try { f.block() } finally {
            f.voice.close()
            runCurrent()
            assertFalse(f.held)
            assertEquals(f.locks, f.releases)
        }
    }

    @Test fun packetsAreFifoAndFollowupHasOwnTimeout() = checkVoice {
        speak()
        assertEquals((1..14).toList() + 0, packets)
        assertEquals("stop the deploy", exchange!!.prompt)
        assertEquals(1, decodersClosed)
        assertEquals(listOf(2, 9, 4, 2, 4, 9, 5, 9, 32, 12), types())
        assertEquals(listOf(TurnPhase.LISTENING, TurnPhase.TRANSCRIBING, TurnPhase.THINKING,
            TurnPhase.ANSWERING, TurnPhase.IDLE), phases)
        assertFalse(held)
        voice.accept(GlassesEvent.Wake(true))
        advance(1_999)
        assertTrue(held)
        advance(1)
        assertFalse(held)
        assertEquals(7, types().last())
        assertEquals(1, asks)
    }

    @Test fun firstRoundTimeoutAndAssistantExitReleaseLease() = checkVoice {
        voice.accept(GlassesEvent.Wake(false))
        advance(5_999)
        assertTrue(held)
        advance(1)
        assertFalse(held)
        assertEquals(listOf(2, 9, 2, 4, 7), types())
        voice.accept(GlassesEvent.Wake(false))
        voice.accept(GlassesEvent.AssistantExit)
        advance(0)
        assertFalse(held)
        assertEquals(2, decodersClosed)
        assertEquals(0, asks)
    }

    @Test fun immediateFirmwareNextRoundDuringEndIsIgnored() = checkVoice {
        nextRoundOnAnswer = true
        end = true
        speak()
        assertEquals(1, locks)
        assertEquals(12, types().last())
        advance(2_199)
        assertTrue(held)
        advance(1)
        assertFalse(held)
        assertEquals(7, types().last())
        voice.accept(GlassesEvent.Wake(true))
        advance(0)
        assertEquals(1, locks)
    }

    @Test fun screenshotAndExitNeverReachBridge() = checkVoice {
        transcript = "Save that."
        speak()
        assertEquals(1, shots)
        assertTrue(commands.single { it.envelope.type == 32 }.envelope.json.contains("Saved HUD shot to your phone."))
        advance(2_200)
        assertEquals(7, types().last())
        transcript = "Thanks."
        speak()
        assertEquals(7, types().last())
        assertEquals(0, asks)
        assertNull(exchange)
    }

    @Test fun workingHandoffPollsExactTurnAndRequestsOneNotification() = checkVoice {
        result = "working"
        speak()
        assertTrue(commands.single { it.envelope.type == 32 }.envelope.json.contains("Still working. I'll ping you."))
        advance(2_200)
        assertFalse(held)
        assertEquals(7, types().last())
        advance(30_000)
        assertEquals(listOf(2000L, 6000L, 14000L, 29000L), polls)
        assertEquals("deferred", deferred!!.first.reply)
        assertEquals(transcript, deferred!!.first.prompt)
        assertTrue(deferred!!.second)
        assertEquals(listOf("final"), notifications)
        assertNull(exchange)
    }

    @Test fun disconnectedDeferredResultFallsBackToPhone() = checkVoice {
        result = "working"
        busyPolls = 0
        speak()
        connected = false
        voice.disconnected()
        advance(2_500)
        assertEquals("final", deferred!!.first.displayReply)
        assertFalse(deferred!!.second)
        assertTrue(notifications.isEmpty())
    }

    @Test fun deferredPollStopsAtTenMinutes() = checkVoice {
        result = "working"
        busyPolls = Int.MAX_VALUE
        speak()
        advance(700_000)
        assertTrue(polls.last() < 600_000)
        assertNull(deferred)
        assertEquals(listOf(ErrorKind.BRIDGE_UNREACHABLE), errors)
    }

    @Test fun interruptedTurnCannotWriteIntoNextWake() = checkVoice {
        askWait = 500
        speak()
        voice.disconnected()
        advance(0)
        assertFalse(held)
        voice.accept(GlassesEvent.Wake(false))
        advance(1_000)
        assertTrue(held)
        assertNull(exchange)
        assertFalse(types().contains(32))
    }

    @Test fun nativeAndBridgeFailuresDoNotPoisonTheConsumer() = checkVoice {
        failWrite = true
        speak()
        assertFalse(held)
        failWrite = false
        failDecode = true
        speak()
        assertFalse(held)
        failDecode = false
        transcript = null
        result = "throw"
        speak()
        assertTrue(fallback)
        assertEquals(listOf(ErrorKind.NO_INTERNET), errors)
        advance(2_200)
        assertFalse(held)
    }

    @Test fun thinkingSendsPeriodicKeepaliveAndStopsOnReply() = checkVoice {
        askWait = 12_000L
        speak()
        val before = types().count { it == 9 }
        advance(11_000)
        val during = types().count { it == 9 }
        assertEquals(before + 2, during)
        advance(2_000)
        assertEquals("reply", exchange!!.reply)
        val after = types().count { it == 9 }
        advance(15_000)
        assertEquals(after, types().count { it == 9 })
    }
}
