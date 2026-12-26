package com.ricklearns.neon

/**
 * Shared immutable contract between the Bluetooth/voice core (protocol/, link/, voice/)
 * and the Android service/UI/bridge layer. Pure Kotlin — zero Android imports so JVM tests stay fast.
 */
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

enum class TurnPhase { IDLE, LISTENING, TRANSCRIBING, THINKING, ANSWERING }

enum class SttStatus { MISSING, DOWNLOADING, LOADING, READY, FAILED }

enum class ErrorKind { NONE, NO_INTERNET, TAILSCALE_OFF, BRIDGE_UNREACHABLE, UNAUTHORIZED, OTHER }

data class Exchange(
    val requestId: String,
    val prompt: String,
    val reply: String,
    val displayReply: String,
    val timestampMs: Long,
    val savedShotUri: String? = null,
)

data class AskResponse(
    val requestId: String,
    val status: String, // "working" | "done" | "approval_needed" | "error"
    val prompt: String,
    val reply: String,
    val displayReply: String,
    val endSession: Boolean,
    val error: String?,
)

data class ModelPreset(
    val id: String,
    val label: String,
    val provider: String,
    val model: String,
    val optionKey: String, // "thought_level" | "reasoningEffort" | "effort"
    val levels: List<String>,
)

data class BridgeConfig(
    val provider: String,
    val model: String,
    val level: String,
    val presets: List<ModelPreset>,
)

interface AssistantBridge {
    /** Submit a prompt; waits up to ~18s on the bridge before returning status="working". */
    suspend fun ask(requestId: String, prompt: String): AskResponse
    /** Poll a specific pending requestId after a 202 working handoff. */
    suspend fun poll(requestId: String): AskResponse
    /** Optional remote Whisper fallback when local STT is unavailable. */
    suspend fun transcribeFallback(wavBytes: ByteArray): String?
}

interface SpeechTranscriber {
    fun status(): SttStatus
    fun reloadAsync()
    /** Returns transcript text if local STT ran, or null to allow remote fallback. */
    fun transcribePcm16(pcmBytes: ByteArray, sampleRate: Int = 16_000): String?
    fun release()
}

interface VoiceCallbacks {
    fun onTurnPhaseChanged(phase: TurnPhase, statusText: String? = null)
    fun onExchangeUpdated(exchange: Exchange)
    fun onScreenshotRequested(): Boolean
    fun onDeferredAnswer(exchange: Exchange, notifyGlasses: Boolean)
    fun onBridgeError(message: String, kind: ErrorKind)
}

data class GlassesInfo(
    val battery: Int? = null,
    val firmware: String? = null,
    val brightness: Int? = null,
)
