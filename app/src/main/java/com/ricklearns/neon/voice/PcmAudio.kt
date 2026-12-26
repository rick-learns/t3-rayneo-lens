// Copyright (c) 2026 T3 RayNeo Lens contributors
// Copyright (c) 2026 RayNeo iO HUD contributors
// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
// TOC timing adapted from OpenRayneo PromptAudio.kt; see NOTICE.
package com.ricklearns.neon.voice

object OpusTiming {
    fun durationUs(packet: ByteArray): Long {
        require(packet.isNotEmpty())
        val toc = packet[0].toInt() and 255
        val frame = when {
            toc and 128 != 0 -> 2500L shl ((toc ushr 3) and 3)
            toc and 96 == 96 -> if (toc and 8 != 0) 20000L else 10000L
            else -> (10000L shl ((toc ushr 3) and 3)).coerceAtMost(60000)
        }
        val count = when (toc and 3) { 0 -> 1; 3 -> { require(packet.size >= 2); packet[1].toInt() and 63 }; else -> 2 }
        return (frame * count).also { require(it in 2500..120000) }
    }
}

/** Streaming 3-tap box low-pass + decimate by 3, selecting channel zero before filtering.
 * Modest stop-band attenuation; sufficient first-pass dictation, not archival audio fidelity.
 * Carries partial sample groups across codec output buffers.
 */
class WearerDownsampler {
    private var count = 0
    private var sum = 0
    fun reset() { count = 0; sum = 0 }
    fun process(interleaved: ShortArray, channels: Int, sampleRate: Int = 48_000): ShortArray {
        require(sampleRate == 48_000 || sampleRate == 16_000)
        require(channels in 1..2 && interleaved.size % channels == 0)
        if (sampleRate == 16_000) {
            reset()
            return if (channels == 1) interleaved else ShortArray(interleaved.size / 2) { interleaved[it * 2] }
        }
        val result = ShortArray((interleaved.size / channels + count) / 3)
        var cursor = 0
        for (i in interleaved.indices step channels) {
            sum += interleaved[i]
            if (++count == 3) { result[cursor++] = (sum / 3).toShort(); sum = 0; count = 0 }
        }
        return result
    }
}
