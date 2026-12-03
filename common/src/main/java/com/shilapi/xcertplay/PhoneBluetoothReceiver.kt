package com.shilapi.xcertplay

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.hud.Kx11DimSettings
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** Optional DiLink wake-up path for the iPhone the user selected in connection setup. */
class PhoneBluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (Kx11WakeGuardService.shouldRun(context)) Kx11WakeGuardService.sync(context)
        if (!DiPlayPreferences.connectOnPhoneBluetooth(context)) return skipped("disabled")
        if (CarPlayBackgroundSession.active) return skipped("active_session")
        val selected = DiPlayPreferences.phoneAddress(context) ?: return skipped("no_selected_phone")
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return skipped("bluetooth_permission")
        }
        val device = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        } ?: return skipped("missing_device")
        val address = runCatching { device.address }.getOrNull() ?: return skipped("missing_address")
        if (!address.equals(selected, ignoreCase = true)) return skipped("address_mismatch")
        val kx11 = Kx11DimSettings.isSupported()
        if (!kx11 && CarPlayBackgroundSession.hasSession()) return skipped("existing_session")

        val now = SystemClock.elapsedRealtime()
        val lastLaunchElapsedMs = launchReservation(context.applicationContext)
        if (!reserveLaunch(lastLaunchElapsedMs, now)) return skipped("cooldown")
        PhoneWakeDiagnostics.record(context, "matched")
        if (kx11) {
            // On KX11_A2, STR deep sleep tears down uap0 and may kill DiPlay's process; ACL_CONNECTED
            // is the static broadcast that reliably revives the process when the driver returns.
            if (!Kx11WakeGuardService.triggerBtWake(context)) {
                lastLaunchElapsedMs.compareAndSet(now, NO_LAUNCH)
                PhoneWakeDiagnostics.record(context, "failed")
                Log.w(TAG, "Bluetooth wake service start failed")
            }
            return
        }
        val launch = Intent(context, DiPlayActivity::class.java).apply {
            putExtra(EXTRA_AUTO_CONNECT, launchToken)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { context.startActivity(launch) }
            .onSuccess { PhoneWakeDiagnostics.record(context, "startActivity-returned") }
            .onFailure { error ->
                lastLaunchElapsedMs.compareAndSet(now, NO_LAUNCH)
                PhoneWakeDiagnostics.record(context, "failed", error)
                Log.w(TAG, "Bluetooth wake launch failed: ${error.javaClass.simpleName}")
            }
    }

    private fun skipped(reason: String) {
        Log.d(TAG, "Bluetooth wake skipReason=$reason")
    }

    companion object {
        private const val TAG = "DiPlayPhoneWake"
        private const val NO_LAUNCH = Long.MIN_VALUE
        private const val COOLDOWN_MS = 15_000L
        const val EXTRA_AUTO_CONNECT = "com.shihab.diplay.AUTO_CONNECT_SELECTED_PHONE"
        private val launchReservations = WeakHashMap<Context, AtomicLong>()

        private fun launchReservation(app: Context): AtomicLong = synchronized(launchReservations) {
            launchReservations.getOrPut(app) { AtomicLong(NO_LAUNCH) }
        }

        private fun reserveLaunch(slot: AtomicLong, now: Long): Boolean {
            while (true) {
                val previous = slot.get()
                if (previous != NO_LAUNCH && now >= previous && now - previous < COOLDOWN_MS) return false
                if (slot.compareAndSet(previous, now)) return true
            }
        }

        internal fun resetDedupForTest() {
            synchronized(launchReservations) { launchReservations.clear() }
        }

        /** DiPlayActivity is exported. Only this process knows the token, so only its own launch can connect. */
        internal val launchToken: String = java.util.UUID.randomUUID().toString()
    }
}

/** Only a timestamp and fixed outcome; the Bluetooth address and broadcast extras stay out of reports. */
internal object PhoneWakeDiagnostics {
    private const val PREFS = "diplay_phone_wake_diagnostics"

    fun record(context: Context, result: String, error: Throwable? = null) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("at", System.currentTimeMillis())
            .putString("result", result)
            .putString("failureClass", error?.javaClass?.simpleName ?: "none")
            .apply()
    }

    fun report(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong("at", 0)
        return if (at == 0L) "Phone Bluetooth wake: no matching event recorded"
        else "Phone Bluetooth wake: matchedAtEpochMs=$at result=${prefs.getString("result", "unknown")} " +
            "failureClass=${prefs.getString("failureClass", "none")}; " +
            "startActivity-returned does not prove the car displayed DiPlay."
    }
}
