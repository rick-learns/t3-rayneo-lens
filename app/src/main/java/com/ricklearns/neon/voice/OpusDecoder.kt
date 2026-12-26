// Copyright (c) 2026 T3 RayNeo Lens contributors
// Copyright (c) 2026 RayNeo iO HUD contributors
// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
// MediaCodec OpusHead/CSD setup adapted from OpenRayneo PromptAudio.kt; modified for T3 RayNeo Lens. See NOTICE.
package com.ricklearns.neon.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal interface PacketDecoder : AutoCloseable {
    fun decode(packet: ByteArray): ShortArray
}

/** Owned exclusively by the voice consumer. A decoder never crosses a wake boundary. */
internal class OpusDecoder : PacketDecoder {
    private var codec: MediaCodec? = null
    private var channels = 0
    private var outputChannels = 0
    private var rate = 0
    private var timestampUs = 0L
    private val info = MediaCodec.BufferInfo()
    private val downsampler = WearerDownsampler()

    override fun decode(packet: ByteArray): ShortArray {
        val duration = OpusTiming.durationUs(packet)
        val count = if (packet[0].toInt() and 4 != 0) 2 else 1
        if (channels != count) configure(count)
        val decoder = checkNotNull(codec)
        val out = mutableListOf<ShortArray>()
        drain(decoder, out, 0)
        val index = decoder.dequeueInputBuffer(20_000)
        check(index >= 0) { "Opus decoder stalled" }
        checkNotNull(decoder.getInputBuffer(index)).apply { clear(); put(packet) }
        decoder.queueInputBuffer(index, 0, packet.size, timestampUs, 0)
        timestampUs += duration
        drain(decoder, out, 2_000)
        if (out.size == 1) return out.single()
        val result = ShortArray(out.sumOf { it.size })
        var offset = 0
        for (chunk in out) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    private fun configure(count: Int) {
        close()
        channels = count
        val header = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray()).put(1).put(count.toByte()).putShort(0)
            .putInt(48_000).putShort(0).put(0).array()
        fun nanos(value: Long) = ByteBuffer.wrap(ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).array())
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, count).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(header))
            setByteBuffer("csd-1", nanos(0))
            setByteBuffer("csd-2", nanos(80_000_000))
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()
    }

    private fun format(fmt: MediaFormat) {
        val encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        outputChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        require(encoding == AudioFormat.ENCODING_PCM_16BIT && outputChannels in 1..2 && (rate == 48_000 || rate == 16_000))
        downsampler.reset()
    }

    private fun drain(decoder: MediaCodec, out: MutableList<ShortArray>, waitUs: Long) {
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, waitUs)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> format(decoder.outputFormat)
                index >= 0 -> try {
                    if (rate == 0) format(decoder.getOutputFormat(index))
                    require(info.size % (2 * outputChannels) == 0)
                    val buffer = checkNotNull(decoder.getOutputBuffer(index))
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val pcm = buffer.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val samples = ShortArray(pcm.remaining()).also { pcm.get(it) }
                    out += downsampler.process(samples, outputChannels, rate)
                } finally {
                    decoder.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    override fun close() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        channels = 0
        rate = 0
        timestampUs = 0
        downsampler.reset()
    }
}
