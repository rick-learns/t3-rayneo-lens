package com.ricklearns.neon.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Mono 16 kHz PCM. Codec and transport chunk boundaries have no effect on detection. */
class Vad(private val noSpeechMs: Long = 6_000) {
    companion object {
        const val MAX_BYTES = 480_000
        const val MAX_MS = 15_000L
        const val SILENCE_MS = 700L
        private const val WINDOW = 160
    }

    private val pcm = ByteBuffer.allocate(MAX_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val history = BooleanArray(20)
    private var windows = 0
    private var voiced = 0
    private var energy = 0.0
    private var silenceMs = 0L
    var heardSpeech = false
        private set
    var finished = false
        private set

    fun feed(samples: ShortArray) {
        for (sample in samples) {
            if (finished) return
            pcm.putShort(sample)
            energy += sample.toDouble() * sample
            if (pcm.position() % (2 * WINDOW) != 0) continue
            val loud = (sqrt(energy / WINDOW) / 32768).toFloat() >= 0.011f
            energy = 0.0
            val index = windows++ % history.size
            if (history[index]) voiced--
            history[index] = loud
            if (loud) voiced++
            if (voiced >= 14) heardSpeech = true
            silenceMs = if (loud) 0 else silenceMs + 10
            finished = !pcm.hasRemaining() || if (heardSpeech) silenceMs >= SILENCE_MS else windows * 10 >= noSpeechMs
        }
    }

    /** Wall-clock guard covers a stalled recorder, even if it never delivers a packet. */
    fun expired(elapsedMs: Long, stalledMs: Long): Boolean =
        finished || elapsedMs >= MAX_MS || if (heardSpeech) silenceMs + stalledMs >= SILENCE_MS else elapsedMs >= noSpeechMs

    fun bytes(): ByteArray = pcm.array().copyOf(pcm.position())
}

internal fun wav(pcm: ByteArray): ByteArray =
    ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(pcm.size).put(pcm).array()
