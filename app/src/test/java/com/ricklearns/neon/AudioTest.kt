package com.ricklearns.neon.voice

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioTest {
    private fun samples(ms: Int, value: Int) = ShortArray(16 * ms) { value.toShort() }

    @Test fun wholePhraseOnly() {
        for (text in listOf("Thanks!", "thank you", "okay, thanks.", "ALRIGHT THANKS", "done", "I’m done",
            "we're done", "that's all", "that's it", "all good", "I'm good", "we’re good", "close", "close it",
            "exit", "goodbye", "bye", "stop", "stop listening", "cancel", "never mind", "dismiss", "turn off",
            "go   to\nsleep…")) assertTrue(text, isExitPhrase(text))
        for (text in listOf("cancel my 3 pm meeting", "stop the deploy", "turn off the lights",
            "thanks what time is it", "done yet", "say goodbye", "okay", "")) assertFalse(text, isExitPhrase(text))
        for (text in listOf("Screenshot that!", "take a screenshot", "save that", "save screenshot", "screenshot this")) {
            assertTrue(text, isScreenshotRequest(text))
            assertFalse(isScreenshotRequest("$text for later"))
        }
    }

    @Test fun onsetIsRollingAndIndependentOfPacketSize() {
        val detector = Vad()
        repeat(15) {
            detector.feed(samples(10, 361))
            detector.feed(samples(10, 0))
        }
        assertFalse(detector.heardSpeech)
        detector.feed(samples(200, 360))
        assertFalse(detector.heardSpeech)
        detector.feed(samples(70, 361))
        detector.feed(samples(60, 0))
        val remaining = samples(70, -361)
        for (i in 0 until remaining.lastIndex) detector.feed(shortArrayOf(remaining[i]))
        assertFalse(detector.heardSpeech)
        detector.feed(shortArrayOf(remaining.last()))
        assertTrue(detector.heardSpeech)
        detector.feed(samples(699, 0))
        assertFalse(detector.finished)
        detector.feed(samples(1, 0))
        assertTrue(detector.finished)
    }

    @Test fun timeoutsAndCaptureCeiling() {
        for (timeout in listOf(6_000L, 5_000L, 2_300L)) {
            val detector = if (timeout == 6_000L) Vad() else Vad(timeout)
            assertFalse(detector.expired(timeout - 1, timeout - 1))
            assertTrue(detector.expired(timeout, timeout))
            detector.feed(samples(timeout.toInt(), 0))
            assertTrue(detector.finished)
            assertFalse(detector.heardSpeech)
        }
        val detector = Vad()
        detector.feed(samples(140, 2000))
        assertFalse(detector.expired(839, 699))
        assertTrue(detector.expired(840, 700))
        detector.feed(samples(16_000, 2000))
        assertEquals(480_000, detector.bytes().size)
        assertTrue(detector.finished)
        val header = ByteBuffer.wrap(wav(detector.bytes())).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(480_044, header.capacity())
        assertEquals(16_000, header.getInt(24))
        assertEquals(480_000, header.getInt(40))
        assertEquals(2000, header.getShort(44).toInt())
    }

    @Test fun wearerChannelTimingAndRateValidation() {
        val d = WearerDownsampler()
        assertTrue(d.process(shortArrayOf(3, 99, 6, 99), 2).isEmpty())
        assertArrayEquals(shortArrayOf(6), d.process(shortArrayOf(9, 99), 2))
        assertArrayEquals(shortArrayOf(3, 6), d.process(shortArrayOf(3, 99, 6, 99), 2, 16000))
        assertArrayEquals(shortArrayOf(9), d.process(shortArrayOf(9), 1, 16000))
        assertThrows(IllegalArgumentException::class.java) { d.process(shortArrayOf(1), 2) }
        assertThrows(IllegalArgumentException::class.java) { d.process(shortArrayOf(1), 1, 44100) }
        assertThrows(IllegalArgumentException::class.java) { d.process(shortArrayOf(1), 0) }
        assertEquals(20_000L, OpusTiming.durationUs(byteArrayOf(0xf8.toByte())))
        assertThrows(IllegalArgumentException::class.java) { OpusTiming.durationUs(byteArrayOf(3)) }
        assertThrows(IllegalArgumentException::class.java) { OpusTiming.durationUs(byteArrayOf(3, 63)) }
    }
}
