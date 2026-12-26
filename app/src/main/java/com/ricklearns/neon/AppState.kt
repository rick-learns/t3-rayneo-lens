package com.ricklearns.neon

import android.content.Context
import android.content.SharedPreferences
import com.ricklearns.neon.link.RayNeoDevice
import com.ricklearns.neon.link.ReconnectPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

enum class SetupPhase { IDLE, SEARCHING, NOT_FOUND }

enum class BannerAction {
    NONE, GRANT_BLUETOOTH, ENABLE_BLUETOOTH, RAYNEO_APP_INFO, OPEN_TAILSCALE, RETRY_BRIDGE, OPEN_SETTINGS,
}

/** Everything the screen and the notification draw from. Immutable; replaced as a whole. */
data class NeonState(
    // Persisted
    val enabled: Boolean = false,
    val savedAddress: String? = null,
    val savedBleAddress: String? = null,
    val savedName: String? = null,
    val bridgeUrl: String = "",
    val bridgeToken: String = "",
    val followupSeconds: Int = AppState.DEFAULT_FOLLOWUP_SECONDS,
    val remoteSttFallback: Boolean = false,
    val bridgeConfig: BridgeConfig? = null,
    val lastExchange: Exchange? = null,
    /** Model that produced [lastExchange], so a later HUD shot is labelled correctly after a switch. */
    val lastExchangeModel: String? = null,
    // Live
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val connectionError: String? = null,
    val glassesInfo: GlassesInfo = GlassesInfo(),
    val setupPhase: SetupPhase = SetupPhase.IDLE,
    /** More than one pair was found; the user has to pick. */
    val setupChoices: List<RayNeoDevice> = emptyList(),
    val turnPhase: TurnPhase = TurnPhase.IDLE,
    val turnStatusText: String? = null,
    val sttStatus: SttStatus = SttStatus.MISSING,
    val sttDownloadProgress: Int = 0,
    val sttError: String? = null,
    // Banner inputs
    val bluetoothDenied: Boolean = false,
    val bluetoothOff: Boolean = false,
    val officialAppActive: Boolean = false,
    val bridgeError: ErrorKind = ErrorKind.NONE,
    val bridgeErrorMessage: String? = null,
    // Banner output, derived on every update by [resolveBanner]
    val bannerMessage: String? = null,
    val bannerAction: BannerAction = BannerAction.NONE,
) {
    val hasGlasses get() = !savedAddress.isNullOrBlank()
    val glassesName get() = savedName?.takeIf { it.isNotBlank() } ?: "RayNeo iO"
    /** The link gave up on something retrying can't fix. Other errors are just pauses between retries. */
    val linkStopped
        get() = connectionState == ConnectionState.ERROR && connectionError?.let(ReconnectPolicy::isTerminal) == true

    val bridgeConfigured get() = bridgeUrl.isNotBlank() && bridgeToken.isNotBlank()

    /** "myhost" from https://myhost.example.ts.net:8443 */
    val bridgeName: String
        get() = bridgeUrl.substringAfter("://").substringBefore('/').substringBefore(':').substringBefore('.')
            .ifBlank { "the bridge" }

    private val preset get() = bridgeConfig?.let { c -> c.presets.firstOrNull { it.provider == c.provider && it.model == c.model } }

    /** "Neon · Low" for the top bar. */
    val modelBadge: String?
        get() = bridgeConfig?.let { c ->
            joinLevel((preset?.label ?: c.model).replace(VENDOR_PREFIX, ""), c.level)
        }

    /** "Gemini Neon · Low" for the HUD shot header. */
    val modelLabel: String?
        get() = bridgeConfig?.let { c -> joinLevel(preset?.label ?: c.model, c.level) }

    private fun joinLevel(name: String, level: String) =
        if (level.isBlank()) name else "$name · ${level.replaceFirstChar(Char::uppercase)}"

    private companion object {
        val VENDOR_PREFIX = Regex("^(Gemini|Claude|GPT-[\\d.]+)\\s+")
    }
}

/** At most one banner, most fundamental problem first: Bluetooth, app conflict, network, token. */
fun resolveBanner(s: NeonState): Pair<String?, BannerAction> = when {
    s.bluetoothDenied -> "Allow Nearby devices so T3 RayNeo Lens can reach your glasses." to BannerAction.GRANT_BLUETOOTH
    !s.enabled -> null to BannerAction.NONE
    s.bluetoothOff -> "Bluetooth is off." to BannerAction.ENABLE_BLUETOOTH
    s.connectionState != ConnectionState.CONNECTED && s.connectionError != null && s.officialAppActive ->
        "If your glasses are on, the RayNeo app may be holding them. Force stop it to free them." to BannerAction.RAYNEO_APP_INFO
    !s.bridgeConfigured -> "Add your bridge URL and access token." to BannerAction.OPEN_SETTINGS
    else -> when (s.bridgeError) {
        ErrorKind.NONE -> null to BannerAction.NONE
        ErrorKind.NO_INTERNET -> "No internet connection." to BannerAction.RETRY_BRIDGE
        ErrorKind.TAILSCALE_OFF -> "Tailscale is off." to BannerAction.OPEN_TAILSCALE
        ErrorKind.BRIDGE_UNREACHABLE -> "Can't reach ${s.bridgeName}." to BannerAction.RETRY_BRIDGE
        ErrorKind.UNAUTHORIZED -> "Access token rejected." to BannerAction.OPEN_SETTINGS
        ErrorKind.OTHER -> (s.bridgeErrorMessage ?: "Something went wrong on ${s.bridgeName}.") to BannerAction.RETRY_BRIDGE
    }
}

/**
 * Process-wide state. Call [init] before use from every entry point (activity, service, receivers);
 * it is idempotent. All writers go through [update], which persists whatever changed.
 */
object AppState {
    const val DEFAULT_FOLLOWUP_SECONDS = 5
    val FOLLOWUP_CHOICES = listOf(3, 5, 8)

    private val lock = Any()
    private val flow = MutableStateFlow(NeonState())
    private var prefs: SharedPreferences? = null

    val state: StateFlow<NeonState> = flow.asStateFlow()
    val current: NeonState get() = flow.value

    fun init(context: Context) = synchronized(lock) {
        if (prefs != null) return@synchronized
        val p = context.applicationContext.getSharedPreferences("neon", Context.MODE_PRIVATE)
        prefs = p
        val loaded = NeonState(
            enabled = p.getBoolean("enabled", false),
            savedAddress = p.getString("address", null),
            savedBleAddress = p.getString("bleAddress", null),
            savedName = p.getString("name", null),
            bridgeUrl = p.getString("bridgeUrl", null)?.ifBlank { null } ?: BuildConfig.BRIDGE_URL,
            bridgeToken = p.getString("bridgeToken", null)?.ifBlank { null } ?: BuildConfig.BRIDGE_TOKEN,
            followupSeconds = p.getInt("followupSeconds", DEFAULT_FOLLOWUP_SECONDS),
            remoteSttFallback = p.getBoolean("remoteSttFallback", false),
            bridgeConfig = p.json("bridgeConfig") { BridgeJson.config(it) },
            lastExchange = p.json("lastExchange", ::exchangeFromJson),
            lastExchangeModel = p.getString("lastExchangeModel", null),
        )
        flow.value = withBanner(loaded)
    }

    fun update(change: (NeonState) -> NeonState) = synchronized(lock) {
        val before = flow.value
        val after = withBanner(change(before))
        if (after != before) {
            persist(before, after)
            flow.value = after
        }
    }

    // ---- Glasses ----

    fun rememberGlasses(device: RayNeoDevice) = update {
        it.copy(
            enabled = true,
            savedAddress = device.classicAddress ?: device.bleAddress,
            savedBleAddress = device.bleAddress,
            savedName = device.name,
            setupPhase = SetupPhase.IDLE,
            setupChoices = emptyList(),
        )
    }

    /** The service is gone: nothing below can still be true. */
    fun clearLive() = update {
        it.copy(
            connectionState = ConnectionState.DISCONNECTED,
            connectionError = null,
            glassesInfo = it.glassesInfo.copy(battery = null),
            turnPhase = TurnPhase.IDLE,
            turnStatusText = null,
            setupPhase = if (it.setupPhase == SetupPhase.SEARCHING) SetupPhase.IDLE else it.setupPhase,
        )
    }

    // ---- Bridge ----

    fun setBridgeError(kind: ErrorKind, message: String? = null) = update {
        it.copy(bridgeError = kind, bridgeErrorMessage = message.takeIf { kind == ErrorKind.OTHER })
    }

    fun clearBridgeError() = setBridgeError(ErrorKind.NONE)

    /** Changing the address or token makes any earlier verdict and model list stale. */
    fun setBridge(url: String, token: String) = update {
        if (it.bridgeUrl == url && it.bridgeToken == token) it
        else it.copy(
            bridgeUrl = url,
            bridgeToken = token,
            bridgeConfig = if (it.bridgeUrl == url) it.bridgeConfig else null,
            bridgeError = ErrorKind.NONE,
            bridgeErrorMessage = null,
        )
    }

    // ---- Exchanges ----

    /**
     * Keeps the last exchange that has a reply. A turn that is still waiting, or that failed without an
     * answer, never replaces it, so "save that" always has something real to save.
     */
    fun recordExchange(exchange: Exchange) = update {
        if (exchange.reply.isBlank() && exchange.displayReply.isBlank()) return@update it
        val same = it.lastExchange?.requestId == exchange.requestId
        val unchanged = same && it.lastExchange?.reply == exchange.reply
        it.copy(
            lastExchange = exchange.copy(
                savedShotUri = exchange.savedShotUri ?: it.lastExchange?.savedShotUri.takeIf { unchanged },
            ),
            lastExchangeModel = if (same) it.lastExchangeModel else it.modelLabel,
        )
    }

    fun setShotUri(requestId: String, uri: String?) = update {
        val e = it.lastExchange
        if (e?.requestId == requestId) it.copy(lastExchange = e.copy(savedShotUri = uri)) else it
    }

    // ---- Internals ----

    private fun withBanner(s: NeonState): NeonState {
        val (message, action) = resolveBanner(s)
        return s.copy(bannerMessage = message, bannerAction = action)
    }

    private fun persist(old: NeonState, new: NeonState) {
        val editor = prefs?.edit() ?: return
        var dirty = false
        fun <T> on(field: (NeonState) -> T, write: SharedPreferences.Editor.(T) -> Unit) {
            val value = field(new)
            if (value != field(old)) { editor.write(value); dirty = true }
        }
        on({ it.enabled }) { putBoolean("enabled", it) }
        on({ it.savedAddress }) { putString("address", it) }
        on({ it.savedBleAddress }) { putString("bleAddress", it) }
        on({ it.savedName }) { putString("name", it) }
        on({ it.bridgeUrl }) { putString("bridgeUrl", it) }
        on({ it.bridgeToken }) { putString("bridgeToken", it) }
        on({ it.followupSeconds }) { putInt("followupSeconds", it) }
        on({ it.remoteSttFallback }) { putBoolean("remoteSttFallback", it) }
        on({ it.bridgeConfig }) { putString("bridgeConfig", it?.let(BridgeJson::encode)?.toString()) }
        on({ it.lastExchange }) { putString("lastExchange", it?.let(::exchangeToJson)?.toString()) }
        on({ it.lastExchangeModel }) { putString("lastExchangeModel", it) }
        if (dirty) editor.apply()
    }

    private fun <T> SharedPreferences.json(key: String, parse: (JsonObject) -> T): T? =
        getString(key, null)?.let { raw -> runCatching { parse(Json.parseToJsonElement(raw).jsonObject) }.getOrNull() }

    private fun exchangeToJson(e: Exchange) = buildJsonObject {
        put("requestId", e.requestId)
        put("prompt", e.prompt)
        put("reply", e.reply)
        put("displayReply", e.displayReply)
        put("timestampMs", e.timestampMs)
        put("savedShotUri", e.savedShotUri)
    }

    private fun exchangeFromJson(o: JsonObject) = Exchange(
        requestId = o.string("requestId").orEmpty(),
        prompt = o.string("prompt").orEmpty(),
        reply = o.string("reply").orEmpty(),
        displayReply = o.string("displayReply").orEmpty(),
        timestampMs = o.string("timestampMs")?.toLongOrNull() ?: 0L,
        savedShotUri = o.string("savedShotUri"),
    )
}

/** Strictly linear-time O(n) markdown link stripper `[label](url)` -> `label`. */
private fun stripMarkdownLinks(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    var noMoreCloseBracket = false
    var noMoreCloseParen = false
    while (i < text.length) {
        if (!noMoreCloseBracket && !noMoreCloseParen && text[i] == '[') {
            val closeBracket = text.indexOf(']', i + 1)
            if (closeBracket == -1) {
                noMoreCloseBracket = true
            } else if (closeBracket > i + 1 && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                val nextOpen = text.indexOf('[', i + 1)
                if (nextOpen == -1 || nextOpen > closeBracket) {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen == -1) {
                        noMoreCloseParen = true
                    } else if (closeParen > closeBracket + 2) {
                        out.append(text, i + 1, closeBracket)
                        i = closeParen + 1
                        continue
                    }
                }
            }
        }
        out.append(text[i++])
    }
    return out.toString()
}

/**
 * The full reply for phone-sized surfaces. `displayReply` is ASCII-only and cut to fit the lens, so it is
 * just the fallback here.
 */
fun Exchange.readableReply(): String = stripMarkdownLinks(
    reply.take(32_768).replace(Regex("```\\w*\\n?"), "")
)
    .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
    .replace(Regex("(?m)^#{1,6}\\s+"), "")
    .replace(Regex("(?m)^(\\s*)[*-]\\s+"), "$1• ")
    .replace("`", "")
    .trim()
    .ifEmpty { displayReply.trim() }
