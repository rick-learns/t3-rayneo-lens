// Copyright (c) 2026 T3 RayNeo Lens contributors
// Copyright (c) 2026 RayNeo iO HUD contributors
// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
// Adapted from OpenRayneo and rayneo-io-hud frame parsing; modified for T3 RayNeo Lens. See NOTICE.
package com.ricklearns.neon.protocol

import kotlinx.serialization.json.*

fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
sealed interface GlassesEvent {
    data class Wake(val nextRound: Boolean) : GlassesEvent
    data object AssistantExit : GlassesEvent
    data class Audio(val packet: ByteArray) : GlassesEvent
    data class Paused(val sid: String) : GlassesEvent
    data class Status(val battery: Int?, val brightness: Int?, val firmware: String?) : GlassesEvent
}

object EventParser {
    fun parse(frame: RayneoFrame): GlassesEvent? {
        if (frame.acknowledgement || frame.business !in setOf(9, 0x0d, 0x0f, 0x17)) return null
        val envelope = Envelope.decode(frame.payload)
        val type = envelope.type
        if (frame.business == 0x0d) return when (type) {
            1, 11 -> GlassesEvent.Wake(type == 11)
            3 -> envelope.audio?.takeIf { it.isNotEmpty() }?.let { GlassesEvent.Audio(it) }
            8 -> GlassesEvent.AssistantExit
            else -> null
        }
        if (envelope.json.isBlank()) return null
        val body = Json.parseToJsonElement(envelope.json) as? JsonObject ?: return null
        if (frame.business == 0x17 && type == 11 && body.string("state") == "paused") {
            val sid = body.string("sid")?.takeUnless { it.isBlank() || it == "null" } ?: return null
            return GlassesEvent.Paused(sid)
        }
        if (frame.business == 0x0f) {
            val status = body["generalStatus"] as? JsonObject ?: return null
            return GlassesEvent.Status(status.int("battery")?.coerceIn(0, 100), status.int("brightness"), null)
        }
        if (frame.business == 9 && type in 1..2) {
            return GlassesEvent.Status(body.int("BatteryLevel")?.coerceIn(0, 100), null, body.string("OsVersion"))
        }
        return null
    }
}
