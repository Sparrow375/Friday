package com.friday.assistant.ui

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.friday.assistant.core.PaymentModeManager
import com.friday.assistant.ui.screens.MainActivity

/**
 * Quick Settings tile ("Payment Mode") that pauses Friday Accessibility & Developer Options
 * for 60 seconds (or until tapped again) so banking/UPI apps open cleanly.
 */
class PaymentModeTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        if (!PaymentModeManager.hasWriteSecureSettings(this)) {
            Toast.makeText(
                this,
                "Grant WRITE_SECURE_SETTINGS via ADB first (see Friday Settings).",
                Toast.LENGTH_LONG
            ).show()
            openFridayApp()
            refreshTileState()
            return
        }

        when (val result = PaymentModeManager.togglePaymentMode(this)) {
            is PaymentModeManager.ToggleResult.Enabled -> {
                Toast.makeText(
                    this,
                    "Payment Mode ON — paused for 3 min (tap tile again to restore)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            PaymentModeManager.ToggleResult.Restored -> {
                Toast.makeText(
                    this,
                    "Payment Mode OFF — Friday Accessibility restored",
                    Toast.LENGTH_SHORT
                ).show()
            }
            PaymentModeManager.ToggleResult.MissingWriteSecureSettings -> {
                Toast.makeText(
                    this,
                    "Missing WRITE_SECURE_SETTINGS permission",
                    Toast.LENGTH_LONG
                ).show()
            }
            is PaymentModeManager.ToggleResult.Error -> {
                Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
            }
        }
        refreshTileState()
    }

    private fun openFridayApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                4402,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val hasPerm = PaymentModeManager.hasWriteSecureSettings(this)
        val active = PaymentModeManager.isPaymentModeActive(this)

        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Payment Mode"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !hasPerm -> "ADB grant needed"
                active -> {
                    val rem = PaymentModeManager.remainingSeconds(this)
                    if (rem > 0) "Paused (${rem}s left)" else "Restoring..."
                }
                else -> "Tap to pause (3m)"
            }
        }
        tile.updateTile()
    }
}
