// Copyright (c) 2026 RayNeo iO HUD contributors (MIT)
// SPDX-License-Identifier: MIT
package com.ricklearns.neon.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import com.ricklearns.neon.SpeechTranscriber
import com.ricklearns.neon.SttStatus
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

internal interface RecognitionEngine : AutoCloseable {
    fun decode(samples: FloatArray, sampleRate: Int): String
}

private class SherpaEngine(dir: File) : RecognitionEngine {
    private val recognizer = OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
        modelConfig = OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(
                encoder = File(dir, "base.en-encoder.int8.onnx").absolutePath,
                decoder = File(dir, "base.en-decoder.int8.onnx").absolutePath,
                language = "en", task = "transcribe",
            ),
            tokens = File(dir, "base.en-tokens.txt").absolutePath,
            numThreads = 4, debug = false, provider = "cpu",
        ),
    ))

    override fun decode(samples: FloatArray, sampleRate: Int): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally { stream.release() }
    }
    override fun close() = recognizer.release()
}

class LocalStt internal constructor(
    private val directories: () -> List<File>,
    private val load: (File) -> RecognitionEngine,
) : SpeechTranscriber {
    constructor(context: Context) : this({
        listOf(File(context.filesDir, "stt"))
    }, ::SherpaEngine)

    private val loader = Executors.newSingleThreadExecutor { Thread(it, "neon-stt-load") }
    private val lock = Any()
    private var engine: RecognitionEngine? = null
    @Volatile private var state = SttStatus.MISSING
    private val files = listOf("base.en-encoder.int8.onnx", "base.en-decoder.int8.onnx", "base.en-tokens.txt")

    init { reloadAsync() }
    override fun status() = state

    @Synchronized override fun reloadAsync() {
        if (loader.isShutdown) return
        loader.execute {
            synchronized(lock) {
                if (loader.isShutdown) return@execute
                val old = engine
                engine = null
                try {
                    old?.close()
                    val dir = directories().firstOrNull { root -> files.all { File(root, it).isFile } }
                    if (dir == null) {
                        state = SttStatus.MISSING
                        return@execute
                    }
                    state = SttStatus.LOADING
                    engine = load(dir)
                    state = SttStatus.READY
                } catch (_: Throwable) { state = SttStatus.FAILED }
            }
        }
    }

    override fun transcribePcm16(pcmBytes: ByteArray, sampleRate: Int): String? {
        if (state != SttStatus.READY) return null
        return synchronized(lock) {
            val rec = engine ?: return null
            val pcm = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            try {
                rec.decode(FloatArray(pcm.remaining()) { pcm.get() / 32768f }, sampleRate)
            } catch (_: Throwable) {
                state = SttStatus.FAILED
                null
            }
        }
    }

    @Synchronized override fun release() {
        loader.shutdown()
        synchronized(lock) {
            val old = engine
            engine = null
            state = SttStatus.MISSING
            runCatching { old?.close() }
        }
    }
}
