package com.friday.assistant.core

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.friday.assistant.ui.PaymentModeTileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages temporary "Payment Mode" using WRITE_SECURE_SETTINGS (granted once via ADB):
 * clears ENABLED_ACCESSIBILITY_SERVICES and disables DEVELOPMENT_SETTINGS_ENABLED before
 * opening banking/payment apps, then automatically restores them after 60 seconds (or on tap).
 */
object PaymentModeManager {
    private const val TAG = "PaymentModeManager"
    private const val PREFS_NAME = "friday_payment_mode_prefs"
    private const val KEY_ACTIVE = "is_active"
    private const val KEY_RESTORE_DEADLINE_MS = "restore_deadline_ms"
    private const val KEY_PREV_SERVICES = "prev_enabled_services"
    private const val KEY_PREV_ACCESSIBILITY = "prev_accessibility_enabled"
    private const val KEY_PREV_DEV_SETTINGS = "prev_dev_settings"
    private const val KEY_AUTO_DETECT_BANKING = "auto_detect_banking"

    const val ACTION_RESTORE_PAYMENT_MODE = "com.friday.assistant.ACTION_RESTORE_PAYMENT_MODE"
    const val DEFAULT_RESTORE_DELAY_MS = 180_000L // 3 minutes
    const val ADB_GRANT_COMMAND = "adb shell pm grant com.friday.assistant android.permission.WRITE_SECURE_SETTINGS"

    val BANKING_APP_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM
        "com.dreamplug.androidapp",               // CRED
        "com.snapwork.hdfc",                      // HDFC Bank
        "com.hdfc.hdfcnow",                       // HDFC PayZapp / Now
        "com.csam.icici.bank.imobile",            // ICICI iMobile
        "com.sbi.lotusintouch",                   // SBI YONO
        "com.sbi.SBIFreedomPlus",                 // SBI YONO Lite
        "com.axis.mobile",                        // Axis Mobile
        "com.kotak.bank.mobile",                  // Kotak Mobile Banking
        "com.msf.kbank.mobile",                   // Kotak811
        "com.bankofbaroda.mconnect",              // bob World
        "com.bob.upi",                            // bob UPI
        "com.canarabank.mobility",                // Canara ai1
        "com.mobikwik_new",                       // MobiKwik
        "com.freecharge.android",                 // Freecharge
        "com.jupiter.money",                      // Jupiter
        "com.fi.money",                           // Fi Money
        "com.razorpay.payments.app"               // Razorpay
    )

    fun isBankingPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in BANKING_APP_PACKAGES
    }

    fun isAutoDetectEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_DETECT_BANKING, true)
    }

    fun setAutoDetectEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_DETECT_BANKING, enabled).apply()
    }

    private const val ALARM_REQUEST_CODE = 4401

    sealed class ToggleResult {
        data class Enabled(val restoreDeadlineMs: Long) : ToggleResult()
        data object Restored : ToggleResult()
        data object MissingWriteSecureSettings : ToggleResult()
        data class Error(val message: String) : ToggleResult()
    }

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var inProcessRestoreRunnable: Runnable? = null

    private val _isActiveFlow = MutableStateFlow(false)
    val isActiveFlow: StateFlow<Boolean> = _isActiveFlow.asStateFlow()

    fun hasWriteSecureSettings(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isPaymentModeActive(context: Context): Boolean {
        val active = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)
        _isActiveFlow.value = active
        return active
    }

    fun getRestoreDeadlineMs(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_RESTORE_DEADLINE_MS, 0L)
    }

    fun remainingSeconds(context: Context): Int {
        if (!isPaymentModeActive(context)) return 0
        val remMs = (getRestoreDeadlineMs(context) - System.currentTimeMillis()).coerceAtLeast(0L)
        return ((remMs + 999L) / 1000L).toInt()
    }

    fun togglePaymentMode(context: Context, durationMs: Long = DEFAULT_RESTORE_DELAY_MS): ToggleResult {
        return if (isPaymentModeActive(context)) {
            disablePaymentMode(context)
        } else {
            enablePaymentMode(context, durationMs)
        }
    }

    fun enablePaymentMode(context: Context, durationMs: Long = DEFAULT_RESTORE_DELAY_MS): ToggleResult {
        val appContext = context.applicationContext
        if (!hasWriteSecureSettings(appContext)) {
            FridayLogger.w(TAG, "Cannot enable Payment Mode: WRITE_SECURE_SETTINGS not granted")
            return ToggleResult.MissingWriteSecureSettings
        }

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cr = appContext.contentResolver

        try {
            // Snapshot existing settings only when transitioning from inactive -> active
            if (!prefs.getBoolean(KEY_ACTIVE, false)) {
                val prevServices = Settings.Secure.getString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val prevAccEnabled = Settings.Secure.getInt(
                    cr,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                )
                val prevDevEnabled = Settings.Global.getInt(
                    cr,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    0
                )
                prefs.edit()
                    .putString(KEY_PREV_SERVICES, prevServices)
                    .putInt(KEY_PREV_ACCESSIBILITY, prevAccEnabled)
                    .putInt(KEY_PREV_DEV_SETTINGS, prevDevEnabled)
                    .apply()
            }

            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            try {
                Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
            } catch (e: SecurityException) {
                FridayLogger.w(TAG, "Unable to modify DEVELOPMENT_SETTINGS_ENABLED: ${e.message}")
            }

            val deadlineMs = System.currentTimeMillis() + durationMs
            prefs.edit()
                .putBoolean(KEY_ACTIVE, true)
                .putLong(KEY_RESTORE_DEADLINE_MS, deadlineMs)
                .apply()

            _isActiveFlow.value = true
            scheduleAutoRestore(appContext, durationMs)
            requestTileRefresh(appContext)
            FridayLogger.i(TAG, "Payment Mode ENABLED — Accessibility & Dev Settings paused for ${durationMs / 1000}s")
            return ToggleResult.Enabled(deadlineMs)
        } catch (e: Exception) {
            FridayLogger.e(TAG, "Failed enabling Payment Mode", e)
            return ToggleResult.Error(e.message ?: "Failed to update secure settings")
        }
    }

    fun disablePaymentMode(context: Context): ToggleResult {
        val appContext = context.applicationContext
        cancelAutoRestore(appContext)

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!hasWriteSecureSettings(appContext)) {
            prefs.edit()
                .putBoolean(KEY_ACTIVE, false)
                .putLong(KEY_RESTORE_DEADLINE_MS, 0L)
                .apply()
            _isActiveFlow.value = false
            requestTileRefresh(appContext)
            return ToggleResult.MissingWriteSecureSettings
        }

        val cr = appContext.contentResolver
        return try {
            val prevServices = prefs.getString(KEY_PREV_SERVICES, null)
            val prevDevEnabled = prefs.getInt(KEY_PREV_DEV_SETTINGS, 0)
            val restoredServices = resolveServicesToRestore(prevServices, AccessibilityHelper.SERVICE_ID)

            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, restoredServices)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            if (prevDevEnabled == 1) {
                try {
                    Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
                } catch (e: SecurityException) {
                    FridayLogger.w(TAG, "Unable to restore DEVELOPMENT_SETTINGS_ENABLED: ${e.message}")
                }
            }

            prefs.edit()
                .putBoolean(KEY_ACTIVE, false)
                .putLong(KEY_RESTORE_DEADLINE_MS, 0L)
                .apply()

            _isActiveFlow.value = false
            requestTileRefresh(appContext)
            FridayLogger.i(TAG, "Payment Mode DISABLED — restored Accessibility ($restoredServices) & Dev Settings ($prevDevEnabled)")
            ToggleResult.Restored
        } catch (e: Exception) {
            FridayLogger.e(TAG, "Failed restoring settings from Payment Mode", e)
            ToggleResult.Error(e.message ?: "Failed to restore secure settings")
        }
    }

    internal fun resolveServicesToRestore(
        savedServices: String?,
        fridayComponent: String = AccessibilityHelper.SERVICE_ID
    ): String {
        val trimmed = savedServices?.trim().orEmpty()
        return if (trimmed.isNotEmpty()) trimmed else fridayComponent
    }

    private fun buildRestorePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PaymentModeRestoreReceiver::class.java).apply {
            action = ACTION_RESTORE_PAYMENT_MODE
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAutoRestore(context: Context, durationMs: Long) {
        cancelAutoRestore(context)

        val runnable = Runnable {
            if (isPaymentModeActive(context)) {
                FridayLogger.i(TAG, "In-process 60s timer fired — restoring from Payment Mode")
                disablePaymentMode(context)
            }
        }
        inProcessRestoreRunnable = runnable
        mainHandler.postDelayed(runnable, durationMs)

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pendingIntent = buildRestorePendingIntent(context)
        val triggerAtElapsed = SystemClock.elapsedRealtime() + durationMs

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtElapsed,
                        pendingIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtElapsed,
                        pendingIntent
                    )
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsed,
                    pendingIntent
                )
            } else {
                alarmManager.setExact(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsed,
                    pendingIntent
                )
            }
        } catch (e: Exception) {
            FridayLogger.w(TAG, "Failed scheduling AlarmManager restore; relying on Handler fallback: ${e.message}")
        }
    }

    private fun cancelAutoRestore(context: Context) {
        inProcessRestoreRunnable?.let { mainHandler.removeCallbacks(it) }
        inProcessRestoreRunnable = null
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(buildRestorePendingIntent(context))
    }

    fun requestTileRefresh(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, PaymentModeTileService::class.java)
                )
            } catch (e: Exception) {
                FridayLogger.w(TAG, "Unable to request Quick Settings tile refresh: ${e.message}")
            }
        }
    }
}
