package com.ricklearns.neon

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MainAction { SET_UP, TURN_ON, TURN_OFF, TRY_AGAIN, NONE }

private class Screen(val headline: String, val subline: String?, val button: String, val action: MainAction)

/** Headline and button always come from the same state, so they can never disagree. */
private fun screenFor(s: NeonState): Screen = when {
    s.setupPhase == SetupPhase.SEARCHING ->
        Screen("Looking for your glasses…", "Keep them on and close to your phone.", "Connecting…", MainAction.NONE)
    !s.hasGlasses -> Screen(
        "Let's connect your glasses",
        if (s.setupPhase == SetupPhase.NOT_FOUND) "Couldn't find them. Put them on, keep them close and try again."
        else "Put them on and keep them close to your phone.",
        "Connect my glasses", MainAction.SET_UP,
    )
    !s.enabled -> Screen("Lens is off", null, "Turn on", MainAction.TURN_ON)
    s.linkStopped -> Screen("Can't connect to your glasses", explain(s.connectionError.orEmpty()), "Try again", MainAction.TRY_AGAIN)
    s.connectionState != ConnectionState.CONNECTED -> Screen("Looking for your glasses…", null, "Turn off", MainAction.TURN_OFF)
    else -> when (s.turnPhase) {
        TurnPhase.IDLE -> Screen("Say “Hey RayNeo”", null, "Turn off", MainAction.TURN_OFF)
        TurnPhase.LISTENING -> Screen("Listening…", s.turnStatusText, "Turn off", MainAction.TURN_OFF)
        TurnPhase.TRANSCRIBING, TurnPhase.THINKING -> Screen("Thinking…", s.turnStatusText, "Turn off", MainAction.TURN_OFF)
        TurnPhase.ANSWERING -> Screen("Answering…", null, "Turn off", MainAction.TURN_OFF)
    }
}

/** One plain sentence for each failure that stops the link. */
private fun explain(error: String): String = when {
    error.contains("no longer paired", true) -> "They're no longer paired with this phone. Pair them in Bluetooth settings, then try again."
    error.contains("bound", true) || error.contains("unbind", true) ->
        "They're linked to another phone. Unbind them in the RayNeo app, then try again."
    error.contains("declined", true) -> "Pairing was declined. Try again and accept it."
    error.contains("permission", true) -> "Allow Nearby devices for T3 RayNeo Lens, then try again."
    else -> "They refused the connection. Restart them, then try again."
}

class MainActivity : Activity() {
    private val scope = MainScope()
    private var visibleScope: CoroutineScope? = null
    private lateinit var bridge: BridgeClient
    private var settings: SettingsDialog? = null
    private var picker: AlertDialog? = null
    private var action = MainAction.NONE
    private var savingShot = false
    /** The user already said no once; next time Android won't show its dialog, so open App info instead. */
    private var askedFromBanner = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        bridge = BridgeClient.get(this)
        setContentView(R.layout.activity_main)
        // Targeting API 35 draws edge to edge.
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val side = resources.getDimensionPixelSize(R.dimen.screen_margin)
            view.setPadding(bars.left + side, bars.top, bars.right + side, bars.bottom)
            WindowInsets.CONSUMED
        }
        findViewById<View>(R.id.primary_button).setOnClickListener { onPrimary() }
        findViewById<View>(R.id.secondary_off).setOnClickListener { NeonService.turnOff(this) }
        findViewById<View>(R.id.settings_button).setOnClickListener { openSettings() }
        findViewById<View>(R.id.banner_action).setOnClickListener { onBanner(AppState.current.bannerAction) }
        findViewById<View>(R.id.shot_button).setOnClickListener { onShot() }
        findViewById<View>(R.id.voice_chip).setOnClickListener { NeonService.start(this, NeonService.ACTION_DOWNLOAD) }
    }

    override fun onStart() {
        super.onStart()
        SystemHooks.refresh(this)
        val state = AppState.current
        // Covers a service that Android stopped, and permission granted from App info.
        if (state.enabled && state.hasGlasses) NeonService.start(this)
        if (state.bridgeConfigured) scope.launch { bridge.fetchConfig() }
        visibleScope = MainScope().also { it.launch { AppState.state.collect(::render) } }
    }

    override fun onStop() {
        visibleScope?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        settings?.dismiss()
        picker?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    // ---- Drawing ----

    private fun render(s: NeonState) {
        val screen = screenFor(s)
        action = screen.action
        text(R.id.headline, screen.headline)
        text(R.id.subline, screen.subline)
        findViewById<Button>(R.id.primary_button).apply {
            if (text.toString() != screen.button) text = screen.button
            isEnabled = screen.action != MainAction.NONE
            isActivated = screen.action == MainAction.TURN_OFF
        }
        show(R.id.secondary_off, screen.action == MainAction.TRY_AGAIN)

        text(R.id.model_badge, s.modelBadge)
        renderStatus(s)
        text(R.id.banner_text, s.bannerMessage)
        show(R.id.banner, s.bannerMessage != null)
        text(R.id.banner_action, bannerLabel(s.bannerAction))
        renderCard(s)
        renderVoice(s)

        if (s.setupChoices.isNotEmpty() && picker == null) choose(s)
        if (s.connectionState == ConnectionState.CONNECTED && s.turnPhase == TurnPhase.IDLE) {
            SystemHooks.offerCompanionLink(this, REQUEST_COMPANION)
        }
    }

    private fun renderStatus(s: NeonState) {
        show(R.id.status_row, s.hasGlasses)
        val connected = s.enabled && s.connectionState == ConnectionState.CONNECTED
        val (label, tint) = when {
            !s.enabled -> "Off" to R.color.idle_dot
            connected -> "Connected" to R.color.emerald
            s.linkStopped -> "Not connected" to R.color.red
            else -> "Connecting" to R.color.amber
        }
        text(R.id.status_text, "${s.glassesName} · $label")
        findViewById<View>(R.id.status_dot).backgroundTintList = ColorStateList.valueOf(getColor(tint))
        text(R.id.battery_pill, s.glassesInfo.battery?.takeIf { connected }?.let { "$it%" })
    }

    private fun renderCard(s: NeonState) {
        val exchange = s.lastExchange
        show(R.id.card_area, exchange != null)
        if (exchange == null) return
        val reply = findViewById<TextView>(R.id.reply_text)
        val before = reply.text.toString()
        text(R.id.prompt_text, exchange.prompt)
        text(R.id.reply_text, exchange.readableReply())
        if (reply.text.toString() != before) findViewById<ScrollView>(R.id.card_scroll).scrollTo(0, 0)
        val flags = if (DateUtils.isToday(exchange.timestampMs)) DateUtils.FORMAT_SHOW_TIME
        else DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
        text(R.id.exchange_time, DateUtils.formatDateTime(this, exchange.timestampMs, flags))
        text(
            R.id.shot_button,
            when {
                savingShot -> "Saving…"
                exchange.savedShotUri != null -> "Saved · View"
                else -> getString(R.string.save_hud_shot)
            },
        )
        findViewById<View>(R.id.shot_button).isEnabled = !savingShot
    }

    private fun renderVoice(s: NeonState) {
        val download = "Download (${ModelDownloader.TOTAL_MB} MB)"
        val (label, tappable) = when (s.sttStatus) {
            SttStatus.READY -> "Voice: on this phone" to false
            SttStatus.LOADING -> "Voice: getting ready…" to false
            SttStatus.DOWNLOADING -> "Downloading ${s.sttDownloadProgress}%" to false
            SttStatus.MISSING -> (if (s.remoteSttFallback) "Voice: via ${s.bridgeName} · $download" else "Voice: $download") to true
            SttStatus.FAILED -> "${s.sttError ?: "Download failed"} · Retry" to true
        }
        text(R.id.voice_chip, label.takeIf { s.enabled && s.hasGlasses })
        findViewById<TextView>(R.id.voice_chip).apply {
            isEnabled = tappable
            setTextColor(getColor(if (tappable) R.color.emerald else R.color.text_secondary))
        }
    }

    /** Null hides the view. Unchanged text is left alone so selection and screen readers aren't disturbed. */
    private fun text(id: Int, value: String?) {
        val view = findViewById<TextView>(id)
        if (value != null && view.text.toString() != value) view.text = value
        view.visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun show(id: Int, visible: Boolean) {
        findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }

    // ---- Primary button and setup ----

    private fun onPrimary() = when (action) {
        MainAction.SET_UP, MainAction.TURN_ON -> connect()
        MainAction.TURN_OFF -> NeonService.turnOff(this)
        MainAction.TRY_AGAIN -> { NeonService.start(this, NeonService.ACTION_RECONNECT); Unit }
        MainAction.NONE -> Unit
    }

    /** Permission, then Bluetooth, then the glasses. Each step returns here once it is satisfied. */
    private fun connect() {
        when {
            !SystemHooks.canUseBluetooth(this) -> askPermissions()
            !SystemHooks.bluetoothOn(this) -> askBluetoothOn()
            AppState.current.hasGlasses -> {
                AppState.update { it.copy(enabled = true) }
                NeonService.start(this)
            }
            else -> NeonService.start(this, NeonService.ACTION_SETUP)
        }
    }

    private fun askPermissions() = requestPermissions(
        arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS),
        REQUEST_PERMISSIONS,
    )

    @Suppress("DEPRECATION") // The Activity Result API would need the androidx.activity dependency.
    private fun askBluetoothOn() = launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) { startActivityForResult(it, REQUEST_BLUETOOTH) }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS || grantResults.isEmpty()) return
        val fromBanner = askedFromBanner.also { askedFromBanner = false }
        if (SystemHooks.canUseBluetooth(this)) {
            SystemHooks.refresh(this)
            connect()
        } else {
            AppState.update { it.copy(bluetoothDenied = true) }
            if (fromBanner && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) openAppInfo(packageName)
        }
    }

    @Deprecated("Platform Activity callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_BLUETOOTH && resultCode == RESULT_OK) {
            SystemHooks.refresh(this)
            connect()
        }
    }

    private fun choose(s: NeonState) {
        val choices = s.setupChoices
        picker = AlertDialog.Builder(this)
            .setTitle("Which glasses are yours?")
            .setItems(choices.map { "${it.name} (${it.bleAddress})" }.toTypedArray()) { _, i ->
                NeonService.start(this, NeonService.ACTION_PICK) { putExtra(NeonService.EXTRA_BLE_ADDRESS, choices[i].bleAddress) }
            }
            .setOnCancelListener { NeonService.turnOff(this) }
            .setOnDismissListener { picker = null }
            .show()
    }

    // ---- Banner ----

    private fun bannerLabel(action: BannerAction): String? = when (action) {
        BannerAction.NONE -> null
        BannerAction.GRANT_BLUETOOTH -> "Allow"
        BannerAction.ENABLE_BLUETOOTH -> "Turn on"
        BannerAction.RAYNEO_APP_INFO -> "Fix"
        BannerAction.OPEN_TAILSCALE -> "Open Tailscale"
        BannerAction.RETRY_BRIDGE -> "Retry"
        BannerAction.OPEN_SETTINGS -> "Settings"
    }

    private fun onBanner(action: BannerAction) {
        when (action) {
            BannerAction.NONE -> Unit
            BannerAction.GRANT_BLUETOOTH -> { askedFromBanner = true; askPermissions() }
            BannerAction.ENABLE_BLUETOOTH -> askBluetoothOn()
            BannerAction.RAYNEO_APP_INFO -> openAppInfo(RAYNEO_PACKAGE)
            BannerAction.OPEN_TAILSCALE ->
                launch(packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE) ?: Intent(Settings.ACTION_VPN_SETTINGS))
            BannerAction.RETRY_BRIDGE -> scope.launch {
                bridge.fetchConfig().onFailure { toast(it.message) }
            }
            BannerAction.OPEN_SETTINGS -> openSettings()
        }
    }

    private fun openAppInfo(pkg: String) =
        launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))

    private fun launch(intent: Intent, how: (Intent) -> Unit = ::startActivity) = try {
        how(intent)
    } catch (_: ActivityNotFoundException) {
        toast("Nothing on this phone can open that.")
    }

    private fun toast(message: String?) {
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ---- HUD shot ----

    private fun onShot() {
        val state = AppState.current
        val exchange = state.lastExchange ?: return
        val saved = exchange.savedShotUri
        if (saved == null) saveShot(exchange, state) else scope.launch { viewShot(exchange, Uri.parse(saved)) }
    }

    private fun saveShot(exchange: Exchange, state: NeonState) {
        if (savingShot) return
        savingShot = true
        renderCard(state)
        scope.launch {
            val uri = withContext(Dispatchers.IO) {
                HudShot.save(applicationContext, exchange, state.lastExchangeModel, state.glassesInfo.firmware)
            }
            savingShot = false
            if (uri == null) toast("Couldn't save the HUD shot.") else AppState.setShotUri(exchange.requestId, uri.toString())
            renderCard(AppState.current)
        }
    }

    private suspend fun viewShot(exchange: Exchange, uri: Uri) {
        val exists = withContext(Dispatchers.IO) {
            runCatching { contentResolver.openFileDescriptor(uri, "r")?.close() != null }.getOrDefault(false)
        }
        if (exists) {
            launch(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/png").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } else { // Deleted from the Gallery: offer to save it again.
            AppState.setShotUri(exchange.requestId, null)
            toast("That shot was deleted.")
        }
    }

    // ---- Settings ----

    private fun openSettings() {
        if (settings?.isShowing == true) return
        settings = SettingsDialog(this, bridge, scope).also { it.show() }
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 1
        const val REQUEST_BLUETOOTH = 2
        const val REQUEST_COMPANION = 3
    }
}

/** Everything applies as you change it; the bridge address and token are saved when the dialog closes. */
private class SettingsDialog(
    private val activity: Activity,
    private val bridge: BridgeClient,
    private val scope: CoroutineScope,
) : Dialog(activity, R.style.Theme_Neon_Settings) {
    private lateinit var models: Spinner
    private lateinit var levels: RadioGroup
    private lateinit var modelStatus: TextView
    private lateinit var url: EditText
    private lateinit var token: EditText
    private lateinit var testStatus: TextView
    private var config: BridgeConfig? = null
    private var presets: List<ModelPreset> = emptyList()
    private var modelJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dialog_settings)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        models = findViewById(R.id.model_spinner)
        levels = findViewById(R.id.level_group)
        modelStatus = findViewById(R.id.model_status)
        url = findViewById(R.id.bridge_url)
        token = findViewById(R.id.bridge_token)
        testStatus = findViewById(R.id.test_status)

        setUpModels()
        setUpFollowup()
        setUpNewThread()
        setUpBridge()
        findViewById<View>(R.id.battery_button).setOnClickListener {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        }
        findViewById<View>(R.id.settings_done).setOnClickListener {
            if (BridgeClient.parseUrl(typedUrl()) == null && typedUrl().isNotEmpty()) say(testStatus, INVALID_URL, R.color.red)
            else dismiss()
        }
        setOnDismissListener { if (saveBridge()) scope.launch { bridge.fetchConfig() } }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Re-checked on return from battery settings.
        val exempt = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
        findViewById<View>(R.id.battery_section).visibility = if (exempt) View.GONE else View.VISIBLE
    }

    // ---- Model and thinking ----

    private fun setUpModels() {
        models.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val now = config ?: return
                val chosen = presets.getOrNull(position) ?: return
                // Also fires for our own setSelection calls; those always match the current config.
                if (chosen.provider == now.provider && chosen.model == now.model) return
                apply(chosen, now.level.takeIf { it in chosen.levels } ?: chosen.levels.firstOrNull() ?: return)
            }
        }
        levels.setOnCheckedChangeListener { group, id ->
            val now = config ?: return@setOnCheckedChangeListener
            val level = group.findViewById<View>(id)?.tag as? String ?: return@setOnCheckedChangeListener
            if (level != now.level) currentPreset(now)?.let { apply(it, level) }
        }
        AppState.current.bridgeConfig?.let(::bind)
        loadModels()
    }

    private fun loadModels() {
        if (!AppState.current.bridgeConfigured) {
            say(modelStatus, "Add your bridge below to choose a model.")
            return
        }
        modelJob?.cancel()
        modelJob = scope.launch {
            // The last known list is on screen already; lock it until the bridge confirms it is current.
            enableModels(false)
            say(modelStatus, "Checking…")
            bridge.fetchConfig()
                .onSuccess { bind(it); say(modelStatus, null) }
                .onFailure { say(modelStatus, it.message, R.color.red) }
        }
    }

    private fun apply(preset: ModelPreset, level: String) {
        val previous = config ?: return
        modelJob?.cancel()
        modelJob = scope.launch {
            enableModels(false)
            say(modelStatus, "Switching to ${preset.label}…")
            bridge.updateConfig(preset.provider, preset.model, level)
                .onSuccess { bind(it); say(modelStatus, "Applies to your next question.", R.color.emerald) }
                .onFailure { bind(previous); say(modelStatus, it.message, R.color.red) }
        }
    }

    private fun currentPreset(c: BridgeConfig) = presets.firstOrNull { it.provider == c.provider && it.model == c.model }

    private fun bind(c: BridgeConfig) {
        config = c
        // A model set from T3 may not be a preset; list it so the picker still tells the truth.
        presets = if (c.presets.any { it.provider == c.provider && it.model == c.model }) c.presets
        else c.presets + ModelPreset(c.model, c.model, c.provider, c.model, "", listOfNotNull(c.level.ifBlank { null }))

        models.adapter = ArrayAdapter(context, R.layout.item_spinner, android.R.id.text1, presets.map { it.label })
        models.setSelection(presets.indexOfFirst { it.provider == c.provider && it.model == c.model }, false)

        levels.removeAllViews()
        currentPreset(c)?.levels.orEmpty().forEach { level ->
            val segment = LayoutInflater.from(context).inflate(R.layout.item_segment, levels, false) as RadioButton
            segment.id = View.generateViewId()
            segment.tag = level
            segment.text = level.replaceFirstChar(Char::uppercase)
            levels.addView(segment)
            if (level == c.level) levels.check(segment.id)
        }
        enableModels(true)
    }

    private fun enableModels(on: Boolean) {
        models.isEnabled = on
        for (i in 0 until levels.childCount) levels.getChildAt(i).isEnabled = on
    }

    // ---- Follow-up and new thread ----

    private fun setUpFollowup() {
        val seconds = mapOf(R.id.followup_3 to 3, R.id.followup_5 to 5, R.id.followup_8 to 8)
        findViewById<RadioGroup>(R.id.followup_group).apply {
            seconds.entries.firstOrNull { it.value == AppState.current.followupSeconds }?.let { check(it.key) }
            setOnCheckedChangeListener { _, id -> seconds[id]?.let { s -> AppState.update { it.copy(followupSeconds = s) } } }
        }
    }

    private fun setUpNewThread() {
        val button = findViewById<View>(R.id.new_thread)
        val status = findViewById<TextView>(R.id.new_thread_status)
        button.setOnClickListener {
            button.isEnabled = false
            scope.launch {
                bridge.resetContext()
                    .onSuccess { say(status, "Ready. Your next question starts a new thread.", R.color.emerald) }
                    .onFailure { say(status, it.message, R.color.red) }
                button.isEnabled = true
            }
        }
    }

    // ---- Bridge ----

    private fun typedUrl() = url.text.toString().trim().trimEnd('/')

    private fun sameOrigin(a: String, b: String): Boolean {
        val ua = BridgeClient.parseUrl(a) ?: return false
        val ub = BridgeClient.parseUrl(b) ?: return false
        return ua.scheme == ub.scheme && ua.host.equals(ub.host, ignoreCase = true) && ua.port == ub.port
    }

    /** Blank reuses the saved token ONLY for the same bridge origin, so a token can never cross hosts. */
    private fun typedToken(candidateUrl: String = typedUrl()): String {
        val entered = token.text.toString().trim()
        if (entered.isNotEmpty()) return entered
        return if (sameOrigin(candidateUrl, AppState.current.bridgeUrl)) AppState.current.bridgeToken else ""
    }

    private fun setUpBridge() {
        url.setText(AppState.current.bridgeUrl)
        token.isSaveEnabled = false
        showTokenHint()
        findViewById<CheckBox>(R.id.remote_stt_fallback).apply {
            isChecked = AppState.current.remoteSttFallback
            setOnCheckedChangeListener { _, checked -> AppState.update { it.copy(remoteSttFallback = checked) } }
        }
        val button = findViewById<View>(R.id.test_connection)
        button.setOnClickListener {
            button.isEnabled = false
            say(testStatus, "Testing…")
            scope.launch {
                val targetUrl = typedUrl()
                val (ok, message) = bridge.testConnection(targetUrl, typedToken(targetUrl))
                say(testStatus, message, if (ok) R.color.emerald else R.color.red)
                button.isEnabled = true
                if (ok) {
                    AppState.clearBridgeError()
                    if (saveBridge() || config == null) loadModels()
                }
            }
        }
    }

    private fun showTokenHint() {
        token.hint = if (AppState.current.bridgeToken.isBlank()) "Paste your access token" else "Saved. Type to replace"
    }

    /** Returns true if the address or token changed. An address that can't work is dropped, not saved. */
    private fun saveBridge(): Boolean {
        val before = AppState.current
        val newUrl = typedUrl().takeIf { BridgeClient.parseUrl(it) != null } ?: before.bridgeUrl
        val newToken = typedToken(newUrl)
        if (newUrl == before.bridgeUrl && newToken == before.bridgeToken) return false
        AppState.setBridge(newUrl, newToken)
        token.text.clear()
        showTokenHint()
        return true
    }

    private fun say(view: TextView, message: String?, color: Int = R.color.text_secondary) {
        view.text = message
        view.setTextColor(context.getColor(color))
        view.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private companion object {
        const val INVALID_URL = "Enter a bridge URL that starts with https://"
    }
}
