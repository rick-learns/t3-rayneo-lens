package com.ricklearns.neon

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** [message] is always short, plain and safe to show on the phone or the lens. */
class BridgeException(val kind: ErrorKind, override val message: String) : IOException(message)

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** DOM-only JSON mapping: no serialization compiler plugin. */
internal object BridgeJson {
    fun config(o: JsonObject) = BridgeConfig(
        provider = o.string("provider").orEmpty(),
        model = o.string("model").orEmpty(),
        level = o.string("level").orEmpty(),
        presets = (o["presets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { p ->
            ModelPreset(
                id = p.string("id").orEmpty(),
                label = p.string("label") ?: p.string("model").orEmpty(),
                provider = p.string("provider").orEmpty(),
                model = p.string("model").orEmpty(),
                optionKey = p.string("optionKey").orEmpty(),
                levels = (p["levels"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            )
        },
    )

    fun encode(c: BridgeConfig) = buildJsonObject {
        put("provider", c.provider)
        put("model", c.model)
        put("level", c.level)
        putJsonArray("presets") {
            c.presets.forEach { p ->
                add(buildJsonObject {
                    put("id", p.id)
                    put("label", p.label)
                    put("provider", p.provider)
                    put("model", p.model)
                    put("optionKey", p.optionKey)
                    putJsonArray("levels") { p.levels.forEach { add(it) } }
                })
            }
        }
    }

    fun ask(o: JsonObject): AskResponse {
        val reply = o.string("reply").orEmpty()
        return AskResponse(
            requestId = o.string("requestId").orEmpty(),
            status = o.string("status") ?: "error",
            prompt = o.string("prompt").orEmpty(),
            reply = reply,
            displayReply = o.string("displayReply") ?: reply,
            endSession = o.string("endSession") == "true",
            error = o.string("error"),
        )
    }
}

/**
 * HTTP client for the private bridge. URL and token are read from [AppState] on every call, so settings
 * apply immediately. Failures throw [BridgeException] with a diagnosed [ErrorKind], and also drive the
 * phone banner; the next success clears it.
 */
class BridgeClient private constructor(private val context: Context) : AssistantBridge {
    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .followRedirects(false) // The bridge never redirects; don't carry the token elsewhere.
        .build()

    /** Keeps the CPU up while slow answers are being polled with the screen off. */
    private val pendingLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "neon:pending-answer")
        .apply { setReferenceCounted(false) }
    private val pending = mutableSetOf<String>()

    // ---- AssistantBridge ----

    override suspend fun ask(requestId: String, prompt: String): AskResponse {
        val body = json { put("requestId", requestId); put("text", prompt) }
        val send = suspend { stateOf(call("POST", "ask", mapOf("wait" to "1"), body, timeoutSeconds = 45)) }
        val answer = try {
            send()
        } catch (e: BridgeException) {
            // A Wi-Fi to cellular switch drops the socket mid-answer. The bridge is idempotent per
            // requestId, so one retry picks the same turn back up instead of asking twice.
            if (e.kind != ErrorKind.BRIDGE_UNREACHABLE) throw e
            delay(600)
            send()
        }
        if (answer.status == "working") synchronized(pending) {
            pending += requestId
            pendingLock.acquire(PENDING_LOCK_MS)
        }
        return answer
    }

    override suspend fun poll(requestId: String): AskResponse = try {
        stateOf(call("GET", "latest", mapOf("requestId" to requestId))).also {
            if (it.status != "working") settled(requestId)
        }
    } catch (e: BridgeException) {
        if (e.kind == ErrorKind.UNAUTHORIZED) settled(requestId) // Polling stops here; anything else is retried.
        throw e
    }

    /** Neon was turned off, so nobody is polling any more. */
    fun stopWaiting() = synchronized(pending) {
        pending.clear()
        if (pendingLock.isHeld) pendingLock.release()
    }

    private fun settled(requestId: String) = synchronized(pending) {
        pending -= requestId
        if (pending.isEmpty()) stopWaiting()
    }

    override suspend fun transcribeFallback(wavBytes: ByteArray): String? {
        if (!AppState.current.remoteSttFallback) return null
        return try {
            call("POST", "transcribe", body = wavBytes.toRequestBody(WAV), timeoutSeconds = 20).string("text")
        } catch (e: BridgeException) {
            Log.w(TAG, "Remote transcription failed: ${e.kind}")
            null
        }
    }

    // ---- Settings ----

    suspend fun fetchConfig(): Result<BridgeConfig> = result { readConfig(call("GET", "config", timeoutSeconds = 15)) }

    suspend fun updateConfig(provider: String, model: String, level: String): Result<BridgeConfig> = result {
        val body = json { put("provider", provider); put("model", model); put("level", level) }
        readConfig(call("POST", "config", body = body, timeoutSeconds = 20))
    }

    /** The next prompt starts a fresh thread context. */
    suspend fun resetContext(): Result<Unit> = result { call("POST", "reset", body = json {}); Unit }

    /** Checks an authenticated route, so a wrong token fails. Accepts unsaved values from the settings form. */
    suspend fun testConnection(
        url: String = AppState.current.bridgeUrl,
        token: String = AppState.current.bridgeToken,
    ): Pair<Boolean, String> = try {
        val config = BridgeJson.config(configObject(call("GET", "config", timeoutSeconds = 15, url = url, token = token, report = false)))
        val label = AppState.current.copy(bridgeConfig = config).modelLabel
        true to if (label == null) "Connected." else "Connected. Using $label."
    } catch (e: BridgeException) {
        false to e.message
    }

    // ---- Plumbing ----

    private fun configObject(o: JsonObject) =
        o["config"] as? JsonObject ?: throw BridgeException(ErrorKind.OTHER, NOT_A_BRIDGE)

    private fun readConfig(o: JsonObject): BridgeConfig =
        BridgeJson.config(configObject(o)).also { c -> AppState.update { it.copy(bridgeConfig = c) } }

    private fun stateOf(o: JsonObject): AskResponse =
        BridgeJson.ask(o["state"] as? JsonObject ?: throw BridgeException(ErrorKind.OTHER, "No answer from the bridge."))

    private inline fun <T> result(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: BridgeException) {
        Result.failure(e)
    }

    private inline fun json(fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): RequestBody =
        buildJsonObject(fill).toString().toRequestBody(JSON)

    private suspend fun call(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: RequestBody? = null,
        timeoutSeconds: Long = 12,
        url: String = AppState.current.bridgeUrl,
        token: String = AppState.current.bridgeToken,
        report: Boolean = true,
    ): JsonObject = try {
        send(method, path, query, body, timeoutSeconds, url, token).also { if (report) AppState.clearBridgeError() }
    } catch (e: BridgeException) {
        Log.w(TAG, "$method /$path failed: ${e.kind}")
        // OTHER means the bridge answered and refused this one request; the caller shows that where it matters.
        if (report) AppState.setBridgeError(if (e.kind == ErrorKind.OTHER) ErrorKind.NONE else e.kind)
        throw e
    }

    private suspend fun send(
        method: String, path: String, query: Map<String, String>, body: RequestBody?,
        timeoutSeconds: Long, url: String, token: String,
    ): JsonObject {
        val base = parseUrl(url) ?: throw BridgeException(ErrorKind.OTHER, "Enter a bridge URL that starts with https://")
        if (token.isBlank()) throw BridgeException(ErrorKind.UNAUTHORIZED, "Add an access token.")
        // Header values must be printable ASCII; OkHttp would throw on anything else.
        if (token.any { it !in '!'..'~' }) throw BridgeException(ErrorKind.UNAUTHORIZED, "Access token rejected.")

        val target = base.newBuilder().addPathSegment(path).query(null)
            .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val request = Request.Builder().url(target).method(method, body)
            .header("Authorization", "Bearer $token").build()
        val client = http.newBuilder()
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds + 6, TimeUnit.SECONDS)
            .build()

        val (code, text) = try {
            client.newCall(request).await()
        } catch (e: IOException) {
            throw diagnose(base)
        }
        val parsed = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        val said = parsed?.string("error")
        when {
            code == 401 || code == 403 -> throw BridgeException(ErrorKind.UNAUTHORIZED, "Access token rejected.")
            // Tailscale's proxy answers 502 itself when the bridge process is down; the bridge's own errors are JSON.
            code in 502..504 && said == null -> throw unreachable(base)
            code !in 200..299 -> throw BridgeException(ErrorKind.OTHER, said?.take(120)?.sentence() ?: "Bridge error ($code).")
            parsed == null -> throw BridgeException(ErrorKind.OTHER, NOT_A_BRIDGE)
        }
        return parsed!!
    }

    /** Turns "the request failed" into the one thing the user can act on. */
    @Suppress("DEPRECATION") // allNetworks is the only synchronous way to see the VPN and what is under it.
    private fun diagnose(base: HttpUrl): BridgeException {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val networks = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
        val vpn = networks.any { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        // The VPN network outlives Wi-Fi and cellular, so only the networks beneath it count as internet.
        val online = networks.any {
            !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        return when {
            !online -> BridgeException(ErrorKind.NO_INTERNET, "No internet connection.")
            !vpn && base.isTailnet() -> BridgeException(ErrorKind.TAILSCALE_OFF, "Tailscale is off.")
            else -> unreachable(base)
        }
    }

    private fun unreachable(base: HttpUrl) =
        BridgeException(ErrorKind.BRIDGE_UNREACHABLE, "Can't reach ${base.host.substringBefore('.')}.")

    companion object {
        private const val TAG = "NeonBridge"
        private const val NOT_A_BRIDGE = "That address isn't a T3 RayNeo Lens bridge."
        private const val PENDING_LOCK_MS = 10 * 60_000L
        private val JSON = "application/json".toMediaType()
        private val WAV = "audio/wav".toMediaType()

        @Volatile private var instance: BridgeClient? = null

        /** One client per process: the service and the settings screen share connections and diagnostics. */
        fun get(context: Context): BridgeClient = instance ?: synchronized(this) {
            instance ?: BridgeClient(context.applicationContext).also { instance = it }
        }

        /** HTTPS only: the token must never travel in the clear. */
        fun parseUrl(raw: String): HttpUrl? = raw.trim().trimEnd('/').toHttpUrlOrNull()?.takeIf { it.isHttps }

        private fun HttpUrl.isTailnet(): Boolean {
            if (host.endsWith(".ts.net")) return true
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            return octets.size == 4 && octets[0] == 100 && octets[1] in 64..127
        }

        private fun String.sentence() = if (endsWith('.')) this else "$this."
    }
}

private const val MAX_BODY_BYTES = 1024L * 1024L

/** Status code and full body; cancelling the coroutine cancels the request. */
private suspend fun Call.await(): Pair<Int, String> = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val read = try {
                response.use {
                    val body = it.body ?: return@use it.code to ""
                    val source = body.source()
                    source.request(MAX_BODY_BYTES + 1)
                    if (source.buffer.size > MAX_BODY_BYTES) throw IOException("Response body too large")
                    it.code to source.buffer.readUtf8()
                }
            } catch (e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
                return
            }
            if (!cont.isCancelled) cont.resume(read)
        }
    })
}
