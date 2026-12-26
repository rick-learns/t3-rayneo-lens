package com.ricklearns.neon

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log

private const val TAG = "NeonHooks"

const val RAYNEO_PACKAGE = "com.rayneo.venus.pub"
const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

/** Brings Neon back after a reboot or an app update, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AppState.init(context)
        if (AppState.current.enabled && AppState.current.hasGlasses) NeonService.start(context)
    }
}

/** Android calls this when the associated glasses come into range, even if the app was killed. */
class GlassesPresenceService : CompanionDeviceService() {
    @Deprecated("Replaced by onDevicePresenceEvent in API 36; still delivered for address-based observers")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        AppState.init(this)
        val state = AppState.current
        if (state.enabled && state.hasGlasses && state.connectionState != ConnectionState.CONNECTED) {
            NeonService.start(this, NeonService.ACTION_RECONNECT)
        }
    }
}

object SystemHooks {
    fun canUseBluetooth(context: Context): Boolean =
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            .all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun bluetoothOn(context: Context): Boolean =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    /**
     * Whether the official app could be holding the glasses: installed, allowed to use Bluetooth, and not
     * force-stopped or disabled. A stopped app can't hold a link, so the banner clears once the user stops it.
     */
    fun officialAppActive(context: Context): Boolean {
        val pm = context.packageManager
        val info = try {
            pm.getApplicationInfo(RAYNEO_PACKAGE, PackageManager.ApplicationInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        return info.enabled && info.flags and ApplicationInfo.FLAG_STOPPED == 0 &&
            pm.checkPermission(Manifest.permission.BLUETOOTH_CONNECT, RAYNEO_PACKAGE) == PackageManager.PERMISSION_GRANTED
    }

    /** Re-reads everything outside our control that the banner depends on. */
    fun refresh(context: Context) {
        val allowed = canUseBluetooth(context)
        val on = !allowed || bluetoothOn(context)
        val conflict = officialAppActive(context)
        AppState.update {
            it.copy(
                bluetoothDenied = !allowed && (it.enabled || it.bluetoothDenied),
                bluetoothOff = !on,
                officialAppActive = conflict,
            )
        }
    }

    // ---- Companion device: an optional backstop that wakes Neon when the glasses come into range ----

    private var associating = false

    /**
     * Offers the one-time system confirmation for the saved glasses. Skipping it is fine: the reconnect loop
     * and [BootReceiver] still work, so a refusal is remembered and never asked again.
     */
    fun offerCompanionLink(activity: Activity, requestCode: Int) {
        val address = AppState.current.savedAddress ?: return
        val prefs = activity.getSharedPreferences("companion", Context.MODE_PRIVATE)
        if (associating || prefs.getString("askedFor", null) == address) return
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) return
        val manager = activity.getSystemService(CompanionDeviceManager::class.java) ?: return
        fun asked() = prefs.edit().putString("askedFor", address).apply()

        try {
            manager.myAssociations.firstOrNull { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }?.let {
                observe(manager, it)
                asked()
                return
            }
            associating = true
            val request = AssociationRequest.Builder()
                .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(address.uppercase()).build())
                .setSingleDevice(true)
                .build()
            manager.associate(request, activity.mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    if (activity.isFinishing || activity.isDestroyed) return
                    runCatching { activity.startIntentSenderForResult(intentSender, requestCode, null, 0, 0, 0) }
                        .onSuccess { asked() }
                        .onFailure { Log.w(TAG, "Companion dialog unavailable", it) }
                }

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    associating = false
                    asked()
                    observe(manager, associationInfo)
                }

                override fun onFailure(error: CharSequence?) {
                    associating = false
                    Log.i(TAG, "Companion link not made: $error")
                }
            })
        } catch (e: RuntimeException) { // SecurityException, IllegalArgumentException, IllegalStateException by OEM
            associating = false
            Log.w(TAG, "Companion link unavailable", e)
        }
    }

    @Suppress("DEPRECATION") // The replacement needs API 36.
    private fun observe(manager: CompanionDeviceManager, info: AssociationInfo) {
        val address = info.deviceMacAddress?.toString() ?: return
        runCatching { manager.startObservingDevicePresence(address) }
            .onFailure { Log.w(TAG, "Presence observation unavailable", it) }
    }
}
