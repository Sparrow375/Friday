package com.friday.assistant.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PaymentModeRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != PaymentModeManager.ACTION_RESTORE_PAYMENT_MODE) return
        if (PaymentModeManager.isPaymentModeActive(context)) {
            FridayLogger.i("PaymentModeRestoreReceiver", "60s alarm fired — restoring Accessibility & Dev Settings")
            PaymentModeManager.disablePaymentMode(context)
        }
    }
}
