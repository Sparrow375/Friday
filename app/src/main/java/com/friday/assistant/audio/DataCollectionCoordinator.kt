package com.friday.assistant.audio

import android.content.Context
import com.friday.assistant.ble.FridayBleWearableManager
import com.friday.assistant.core.FridayLogger
import com.friday.assistant.core.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Application-scoped coordinator for Option B College False-Positive Data Collection.
 * Hosted inside [com.friday.assistant.core.FridayApplication] so continuous BLE 0x11
 * streaming, silent wake-word detection, and WAV slicing work reliably even if
 * FridayService (VoiceInteractionService) is not bound as the system default assistant.
 */
class DataCollectionCoordinator(private val appContext: Context) {

    companion object {
        private const val TAG = "DataCollectionCoord"
        private const val PREFS_NAME = "friday_assistant_prefs"
        private const val KEY_ENABLED = "data_collection_mode"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val modelManager = ModelManager(appContext)
    val collector: FalsePositiveCollector = FalsePositiveCollector.forContext(appContext)
    private val bleManager = FridayBleWearableManager.getInstance(appContext)

    private val wakeDetector = WakeWordDetector(
        context = appContext,
        modelManager = modelManager,
        onWakeWordDetectedWithScore = { score ->
            collector.onWakeWordTrigger(score)
        },
        onWakeWordDetected = {}
    )

    private val _isActive = MutableStateFlow(
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
    )
    val isActiveFlow: StateFlow<Boolean> = _isActive.asStateFlow()

    val triggerCount: StateFlow<Int> = collector.triggerCount
    val bgClipCount: StateFlow<Int> = collector.bgClipCount
    val storageBytes: StateFlow<Long> = collector.storageBytes

    init {
        bleManager.onDataCollectionChunkReceived = { samples ->
            if (_isActive.value) {
                collector.feedChunk(samples)
                wakeDetector.feedFloatStream(samples)
            }
        }

        bleManager.connectionState.onEach { state ->
            if (state == FridayBleWearableManager.ConnectionState.CONNECTED && _isActive.value) {
                FridayLogger.i(TAG, "BLE connected while Data Collection Mode active — auto-starting 0x11 stream")
                bleManager.setDataCollectionMode(true)
                bleManager.sendControlByte(0x11)
            }
        }.launchIn(scope)

        if (_isActive.value) {
            wakeDetector.startListening()
            bleManager.setDataCollectionMode(true)
            if (bleManager.connectionState.value == FridayBleWearableManager.ConnectionState.CONNECTED) {
                bleManager.sendControlByte(0x11)
            }
        }
    }

    fun isActive(): Boolean = _isActive.value

    fun setEnabled(enabled: Boolean) {
        if (_isActive.value == enabled) return
        _isActive.value = enabled
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()

        val connected = bleManager.connectionState.value == FridayBleWearableManager.ConnectionState.CONNECTED
        if (enabled) {
            FridayLogger.i(TAG, "Enabling Option B Data Collection Mode (connected=$connected)")
            wakeDetector.startListening()
            bleManager.setDataCollectionMode(true)
            if (connected) {
                bleManager.sendControlByte(0x11)
            }
        } else {
            FridayLogger.i(TAG, "Disabling Option B Data Collection Mode (connected=$connected)")
            wakeDetector.stopListening()
            collector.flushPartialBackground()
            bleManager.setDataCollectionMode(false)
            if (connected) {
                bleManager.sendControlByte(0x12)
            }
        }
    }

    fun clearAll(): Int = collector.clearAll()

    fun refreshStats() = collector.refreshStats()
}
