// Copyright (c) 2026 T3 RayNeo Lens contributors
// Copyright (c) 2026 RayNeo iO HUD contributors
// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
// Adapted from OpenRayneo Android/Swift and rayneo-io-hud; 0x0D assistant JSON encoders
// (assistantVad..assistantAnswer) are independent Kotlin encoders of documented wire shapes. See NOTICE.
package com.ricklearns.neon.protocol

import kotlinx.serialization.json.*

internal fun jsonValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Iterable<*> -> JsonArray(value.map(::jsonValue))
    else -> error("Unsupported JSON value")
}
fun obj(vararg fields: Pair<String, Any?>): JsonObject = JsonObject(linkedMapOf(*fields.map { it.first to jsonValue(it.second) }.toTypedArray()))

data class Command(val business: Int, val envelope: Envelope) {
    fun frame(sequence: Int): RayneoFrame {
        // Hard guard at the wire boundary. No firmware flashing is implemented.
        require(business != 9 || envelope.type in setOf(1, 2, 11)) { "Only read-only OTA queries are permitted" }
        return RayneoFrame(business, sequence and 65535, envelope.encode())
    }
}

object Commands {
    private fun command(business: Int, type: Int, body: JsonObject, emptyAudio: Boolean = false, action: Int = 1) =
        Command(business, Envelope(type, body.toString(), if (emptyAudio) byteArrayOf() else null, action))
    fun notification(title: String, body: String, now: Long = System.currentTimeMillis(), appId: String = "com.ricklearns.neon", category: Int = 0) = command(0x15, 2, obj(
        "notificationUID" to now.toString(), "appId" to appId, "appName" to "T3 RayNeo Lens",
        "title" to title, "subtitle" to null, "content" to body, "timestamp" to now.toString(),
        "category" to category, "reply" to false, "type" to 1), true)
    fun notificationSwitch(enabled: Boolean) = command(0x15, 18, obj("notification" to enabled), true)
    fun pageClose(sid: String, prompt: Boolean = false) = command(if (prompt) 0x17 else 0x13, 3, obj("sid" to sid, "reason_code" to if (prompt) 2 else 10, "text" to ""))

    fun launcher(cmd: String, type: Int, value: Int = 0, mode: Int = 0, data: String = "", timestamp: String? = null) = command(0x0f, type,
        obj("cmd" to cmd, "payload" to JsonObject(obj("value" to value, "mode" to mode, "data" to data) +
            (timestamp?.let { obj("ts" to it) } ?: obj()))), true)
    fun generalStatus() = launcher("request_general_status", 1)
    fun firmwareVersion() = Command(9, Envelope(1))
    fun firmwareBattery() = Command(9, Envelope(2))
    fun assistantRecorder(on: Boolean) = command(0x0d, 2, obj("rc" to if (on) 1 else 2))
    fun assistantVad(rc: Int) = command(0x0d, 4, obj("rc" to rc))
    fun assistantAsr(text: String, final: Boolean = true) = command(0x0d, 5, obj("text" to text, "final" to final))
    fun assistantExit() = command(0x0d, 7, obj("rc" to 1))
    fun assistantState(rc: Int) = command(0x0d, 9, obj("rc" to rc))
    fun assistantDone() = command(0x0d, 12, obj())
    fun assistantAnswer(sid: String, uuid: String, query: String, text: String, isFinal: Boolean = true) = command(0x0d, 32, obj(
        "sub" to "workflow",
        "vendor" to "OpenRayneo",
        "uuid" to uuid,
        "sid" to sid,
        "round" to -1,
        "timestamp" to (System.currentTimeMillis() / 1000L),
        "query" to query,
        "domain" to "chat",
        "intent" to "chat",
        "offline" to false,
        "answer" to obj("text" to text, "isFinal" to isFinal),
    ))
}
