package com.friday.assistant.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.friday.assistant.core.FridayApplication
import com.friday.assistant.core.FridayLogger
import com.friday.assistant.core.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Manages Bluetooth Low Energy (BLE) connection to the Friday Pendant (Seeed Studio XIAO nRF52840 Sense).
 * Handles:
 * 1. Automatic background scanning and reconnection
 * 2. High MTU negotiation (512) for ultra-fast audio packet transfer
 * 3. Wake-word detection alerts from wearable (< 15ms)
 * 4. Chunked IMA-ADPCM audio packet reception and decoding to 16kHz PCM
 */
class FridayBleWearableManager private constructor(private val context: Context) {

    enum class ConnectionState {
        DISCONNECTED,
        SCANNING,
        CONNECTING,
        CONNECTED
    }

    companion object {
        private const val TAG = "FridayBleWearable"

        val SERVICE_UUID: UUID = UUID.fromString("1F81DA00-B5A3-F393-E0A9-E50E24DCCA9E")
        val STATE_CHAR_UUID: UUID = UUID.fromString("1F81DA01-B5A3-F393-E0A9-E50E24DCCA9E")
        val COMMAND_CHAR_UUID: UUID = UUID.fromString("1F81DA02-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val DEVICE_NAME = "Friday-Pendant"
        const val LEGACY_DEVICE_NAME = "Friday-Wearable"

        @Volatile
        private var instance: FridayBleWearableManager? = null

        fun getInstance(context: Context): FridayBleWearableManager {
            return instance ?: synchronized(this) {
                instance ?: FridayBleWearableManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default)

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _characteristicsReady = MutableStateFlow(false)
    val characteristicsReady: StateFlow<Boolean> = _characteristicsReady.asStateFlow()

    private val _deviceName = MutableStateFlow<String?>(null)
    val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    private var activeGatt: BluetoothGatt? = null
    private var isScanning = false
    private var isEnabled = false

    // Incoming audio packet reassembly & zero-allocation streaming ADPCM decoder
    private var expectedChunks = 0
    private var expectedBytes = 0
    private var sampleRate = 16000
    private val streamAdpcmDecoder = StreamImaAdpcmDecoder()
    private val decodedChunksAccumulator = ArrayList<FloatArray>()
    private var decodedTotalSamples = 0
    private val audioStreamLock = Any()

    // Live debug StateFlows for UI & Service
    private val _isAudioStreaming = MutableStateFlow(false)
    val isAudioStreaming: StateFlow<Boolean> = _isAudioStreaming.asStateFlow()

    private val _streamChunksReceived = MutableStateFlow(0)
    val streamChunksReceived: StateFlow<Int> = _streamChunksReceived.asStateFlow()

    private val _lastAudioDurationMs = MutableStateFlow(0)
    val lastAudioDurationMs: StateFlow<Int> = _lastAudioDurationMs.asStateFlow()

    private val _batteryPercent = MutableStateFlow<Int?>(null)
    val batteryPercent: StateFlow<Int?> = _batteryPercent.asStateFlow()

    private val _batteryMillivolts = MutableStateFlow<Int?>(null)
    val batteryMillivolts: StateFlow<Int?> = _batteryMillivolts.asStateFlow()

    // Callbacks for Friday Service
    var onWakeWordDetected: (() -> Unit)? = null
    var onAudioStreamStarted: (() -> Unit)? = null
    var onAudioChunkReceived: ((Int, FloatArray) -> Unit)? = null
    var onCommandAudioReceived: ((FloatArray) -> Unit)? = null
    var onDictationSegmentReady: ((FloatArray) -> Unit)? = null
    var onDictationFinished: ((FloatArray) -> Unit)? = null
    var onCommandTextReceived: ((String) -> Unit)? = null
    var onDataCollectionChunkReceived: ((FloatArray) -> Unit)? = null

    @Volatile
    private var continuousDictationMode = false
    @Volatile
    private var dataCollectionMode = false
    @Volatile
    private var suppressNextEndDispatch = false

    private val gattWriteQueue = java.util.ArrayDeque<Pair<ByteArray, String>>()
    private var isGattWriteInFlight = false
    private val gattWriteLock = Any()

    private val gattWriteTimeoutRunnable = Runnable {
        synchronized(gattWriteLock) {
            if (isGattWriteInFlight) {
                FridayLogger.w(TAG, "GATT write callback timed out; advancing write queue")
                isGattWriteInFlight = false
            }
        }
        drainGattWriteQueue()
    }

    private fun clearGattWriteQueue() {
        mainHandler.removeCallbacks(gattWriteTimeoutRunnable)
        synchronized(gattWriteLock) {
            gattWriteQueue.clear()
            isGattWriteInFlight = false
        }
    }

    fun setContinuousDictationMode(enabled: Boolean) {
        continuousDictationMode = enabled
        if (enabled) {
            suppressNextEndDispatch = false
            mainHandler.removeCallbacks(streamTimeoutRunnable)
        }
    }

    /**
     * Enables Option B continuous BLE data-collection sink mode: keeps decoded audio
     * out of the in-memory dictation accumulator so 3-4h continuous 0x11 runs stay O(1) RAM.
     */
    fun setDataCollectionMode(enabled: Boolean) {
        dataCollectionMode = enabled
        if (enabled) {
            suppressNextEndDispatch = true
            mainHandler.removeCallbacks(streamTimeoutRunnable)
            synchronized(audioStreamLock) {
                decodedChunksAccumulator.clear()
                decodedTotalSamples = 0
            }
        } else {
            suppressNextEndDispatch = false
        }
    }

    /**
     * Marks that FridayService is stopping dictation and will drain finalizeAudioStream(dispatchCallback = false)
     * synchronously after 0x12 flushes. Prevents 0x03/IDLE notifications from clearing the buffer prematurely.
     */
    fun beginManualDictationStop() {
        suppressNextEndDispatch = true
        mainHandler.removeCallbacks(streamTimeoutRunnable)
    }

    fun sendControlByte(opcode: Byte) {
        enqueueCommandWrite(byteArrayOf(opcode), "control byte 0x%02X".format(opcode))
    }

    fun sendTextToWearable(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8).take(240).toByteArray()
        if (bytes.isNotEmpty()) {
            enqueueCommandWrite(bytes, "text echo (${bytes.size}B)")
        }
    }

    private fun enqueueCommandWrite(bytes: ByteArray, label: String) {
        synchronized(gattWriteLock) {
            if (activeGatt == null) return
            gattWriteQueue.addLast(bytes to label)
        }
        drainGattWriteQueue()
    }

    @SuppressLint("MissingPermission")
    private fun drainGattWriteQueue() {
        val item: Pair<ByteArray, String>
        synchronized(gattWriteLock) {
            if (isGattWriteInFlight) return
            item = gattWriteQueue.pollFirst() ?: return
            isGattWriteInFlight = true
        }

        val (bytes, label) = item
        val gatt = activeGatt
        val char = gatt?.getService(SERVICE_UUID)?.getCharacteristic(COMMAND_CHAR_UUID)
        if (gatt == null || char == null) {
            synchronized(gattWriteLock) { isGattWriteInFlight = false }
            return
        }

        mainHandler.removeCallbacks(gattWriteTimeoutRunnable)
        mainHandler.postDelayed(gattWriteTimeoutRunnable, 450L)

        var dispatched = false
        try {
            dispatched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val status = gatt.writeCharacteristic(char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                if (status != android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                    FridayLogger.w(TAG, "GATT write busy/failed for $label (status=$status); retrying...")
                }
                status == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                char.value = bytes
                @Suppress("DEPRECATION")
                val ok = gatt.writeCharacteristic(char)
                if (!ok) {
                    FridayLogger.w(TAG, "GATT write returned false for $label; retrying...")
                }
                ok
            }
            if (dispatched) {
                FridayLogger.i(TAG, "Sent $label to wearable")
            }
        } catch (e: Exception) {
            FridayLogger.w(TAG, "Error sending $label to wearable: ${e.message}")
            dispatched = false
        }

        if (!dispatched) {
            mainHandler.removeCallbacks(gattWriteTimeoutRunnable)
            synchronized(gattWriteLock) {
                isGattWriteInFlight = false
                // Re-queue at front once if GATT is still connected
                if (activeGatt != null) {
                    gattWriteQueue.addFirst(item)
                }
            }
            mainHandler.postDelayed({ drainGattWriteQueue() }, 30L)
        }
    }

    fun setEnabled(enabled: Boolean) {
        FridayLogger.i(TAG, "setEnabled called: $enabled (current: $isEnabled)")
        isEnabled = enabled
        if (enabled) {
            startScan()
        } else {
            disconnect()
        }
    }

    fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scan = ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            val connect = ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            return scan && connect
        }
        return true
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!isEnabled) return
        if (!hasPermissions()) {
            FridayLogger.w(TAG, "Cannot start scan: missing Bluetooth permissions")
            _connectionState.value = ConnectionState.DISCONNECTED
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            FridayLogger.w(TAG, "Bluetooth adapter is disabled or unavailable")
            _connectionState.value = ConnectionState.DISCONNECTED
            return
        }

        if (isScanning || _connectionState.value == ConnectionState.CONNECTED) {
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            FridayLogger.e(TAG, "BluetoothLeScanner is null")
            return
        }

        FridayLogger.i(TAG, "Starting BLE scan for '$DEVICE_NAME' ($SERVICE_UUID)...")
        _connectionState.value = ConnectionState.SCANNING

        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build(),
            ScanFilter.Builder().setDeviceName(DEVICE_NAME).build(),
            ScanFilter.Builder().setDeviceName(LEGACY_DEVICE_NAME).build()
        )

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        try {
            scanner.startScan(filters, settings, scanCallback)
            // Timeout scan after 30 seconds to save power, retry later
            mainHandler.postDelayed(scanTimeoutRunnable, 30000L)
        } catch (e: Exception) {
            FridayLogger.e(TAG, "Exception starting BLE scan", e)
            isScanning = false
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }

    private val scanTimeoutRunnable = Runnable {
        if (isScanning && _connectionState.value == ConnectionState.SCANNING) {
            FridayLogger.d(TAG, "Scan window timed out. Pausing scan before retry...")
            stopScan()
            if (isEnabled) {
                mainHandler.postDelayed({ startScan() }, 10000L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        if (isScanning) {
            isScanning = false
            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                FridayLogger.w(TAG, "Error stopping scan: ${e.message}", e)
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            val name = device.name ?: result.scanRecord?.deviceName
            val serviceUuids = result.scanRecord?.serviceUuids

            val isMatch = (name?.contains("Friday", ignoreCase = true) == true) ||
                    (serviceUuids?.any { it.uuid == SERVICE_UUID } == true)

            if (!isMatch) return

            FridayLogger.i(TAG, "Found target BLE pendant: $name (${device.address})")

            stopScan()
            connectToDevice(device)
        }

        override fun onScanFailed(errorCode: Int) {
            FridayLogger.e(TAG, "BLE scan failed with error code: $errorCode")
            isScanning = false
            _connectionState.value = ConnectionState.DISCONNECTED
            if (isEnabled) {
                mainHandler.postDelayed({ startScan() }, 8000L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        FridayLogger.i(TAG, "Connecting to GATT device: ${device.address}")
        _connectionState.value = ConnectionState.CONNECTING
        _deviceName.value = device.name ?: DEVICE_NAME

        activeGatt?.close()
        activeGatt = device.connectGatt(
            context,
            false,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopScan()
        clearGattWriteQueue()
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        try {
            activeGatt?.disconnect()
            activeGatt?.close()
        } catch (e: Exception) {
            FridayLogger.w(TAG, "Error closing GATT: ${e.message}", e)
        }
        activeGatt = null
        _characteristicsReady.value = false
        _connectionState.value = ConnectionState.DISCONNECTED
        _deviceName.value = null
        _batteryPercent.value = null
        _batteryMillivolts.value = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            FridayLogger.d(TAG, "onConnectionStateChange: status=$status, newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                FridayLogger.i(TAG, "Connected to Friday-Wearable GATT server. Requesting MTU 512 and High Priority...")
                _characteristicsReady.value = false
                _connectionState.value = ConnectionState.CONNECTED
                gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                gatt?.requestMtu(512)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                FridayLogger.w(TAG, "Disconnected from Friday-Wearable GATT server.")
                clearGattWriteQueue()
                _characteristicsReady.value = false
                _connectionState.value = ConnectionState.DISCONNECTED
                _batteryPercent.value = null
                _batteryMillivolts.value = null
                activeGatt?.close()
                activeGatt = null

                if (isEnabled) {
                    FridayLogger.i(TAG, "Scheduling reconnection scan in 4 seconds...")
                    mainHandler.postDelayed({ startScan() }, 4000L)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            FridayLogger.i(TAG, "BLE MTU changed to: $mtu (status: $status). Discovering services...")
            gatt?.discoverServices()
        }

        private val pendingSubscriptions = java.util.ArrayDeque<BluetoothGattCharacteristic>()

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || gatt == null) {
                FridayLogger.e(TAG, "Service discovery failed with status: $status")
                return
            }

            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                FridayLogger.e(TAG, "Service $SERVICE_UUID not found on device!")
                return
            }

            FridayLogger.i(TAG, "Found Friday Wearable Service! Subscribing to characteristics sequentially...")

            pendingSubscriptions.clear()
            val stateChar = service.getCharacteristic(STATE_CHAR_UUID)
            val commandChar = service.getCharacteristic(COMMAND_CHAR_UUID)

            if (stateChar != null) pendingSubscriptions.add(stateChar)
            if (commandChar != null) pendingSubscriptions.add(commandChar)

            subscribeNextCharacteristic(gatt)
        }

        @SuppressLint("MissingPermission")
        private fun subscribeNextCharacteristic(gatt: BluetoothGatt) {
            val char = pendingSubscriptions.pollFirst() ?: run {
                FridayLogger.i(TAG, "All wearable characteristics subscribed successfully! Ready for wake-word and audio.")
                _characteristicsReady.value = true
                return
            }

            val registered = gatt.setCharacteristicNotification(char, true)
            FridayLogger.d(TAG, "setCharacteristicNotification on ${char.uuid}: $registered")

            val descriptor = char.getDescriptor(CCCD_UUID)
            if (descriptor != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
                FridayLogger.d(TAG, "Writing CCCD notification descriptor for: ${char.uuid}")
            } else {
                subscribeNextCharacteristic(gatt)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(gatt: BluetoothGatt?, descriptor: BluetoothGattDescriptor?, status: Int) {
            FridayLogger.d(TAG, "onDescriptorWrite for ${descriptor?.characteristic?.uuid}, status=$status")
            if (gatt != null) {
                mainHandler.post {
                    subscribeNextCharacteristic(gatt)
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            mainHandler.removeCallbacks(gattWriteTimeoutRunnable)
            synchronized(gattWriteLock) {
                isGattWriteInFlight = false
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                FridayLogger.w(TAG, "onCharacteristicWrite failed: uuid=${characteristic?.uuid}, status=$status")
            }
            drainGattWriteQueue()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            // Android 13+ (Tiramisu+) uses onCharacteristicChanged(gatt, characteristic, value).
            // Only process here on older Android versions to prevent double invocation and reading stale cached buffers!
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                handleCharacteristicUpdate(characteristic)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicBytes(characteristic.uuid, value)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleCharacteristicUpdate(characteristic: BluetoothGattCharacteristic?) {
        if (characteristic == null) return
        val value = characteristic.value ?: return
        handleCharacteristicBytes(characteristic.uuid, value)
    }

    private val streamTimeoutRunnable = Runnable {
        if (_isAudioStreaming.value || synchronized(audioStreamLock) { decodedTotalSamples > 0 }) {
            FridayLogger.w(TAG, "Wearable audio stream silence timeout reached (no chunks for 1800ms) - finalizing buffer")
            finalizeAudioStream()
        }
    }

    private fun resetStreamTimeout() {
        mainHandler.removeCallbacks(streamTimeoutRunnable)
        if (!continuousDictationMode && !dataCollectionMode) {
            mainHandler.postDelayed(streamTimeoutRunnable, 1800L)
        }
    }

    private fun resetStreamBuffers() {
        synchronized(audioStreamLock) {
            streamAdpcmDecoder.reset()
            decodedChunksAccumulator.clear()
            decodedTotalSamples = 0
        }
    }

    fun finalizeAudioStream(dispatchCallback: Boolean = true): FloatArray {
        mainHandler.removeCallbacks(streamTimeoutRunnable)
        val wasDictation = continuousDictationMode
        suppressNextEndDispatch = false
        if (!dispatchCallback) {
            continuousDictationMode = false
        }

        val chunksSnapshot: List<FloatArray>
        val totalSamples: Int
        synchronized(audioStreamLock) {
            if (!_isAudioStreaming.value && decodedTotalSamples == 0) return FloatArray(0)
            chunksSnapshot = ArrayList(decodedChunksAccumulator)
            totalSamples = decodedTotalSamples
            decodedChunksAccumulator.clear()
            decodedTotalSamples = 0
            streamAdpcmDecoder.reset()
        }

        _isAudioStreaming.value = false
        val chunks = _streamChunksReceived.value
        _lastAudioDurationMs.value = chunks * 16

        FridayLogger.i(TAG, "Wearable audio stream finalized: $totalSamples decoded PCM samples ($chunks chunks, ${totalSamples / 16000.0f}s)")

        if (totalSamples > 0) {
            val merged = FloatArray(totalSamples)
            var offset = 0
            for (chunk in chunksSnapshot) {
                System.arraycopy(chunk, 0, merged, offset, chunk.size)
                offset += chunk.size
            }
            if (dispatchCallback) {
                mainHandler.post {
                    if (wasDictation) {
                        onDictationFinished?.invoke(merged)
                        onDictationSegmentReady?.invoke(merged)
                    } else {
                        onCommandAudioReceived?.invoke(merged)
                    }
                }
            }
            return merged
        }
        return FloatArray(0)
    }

    private fun handleCharacteristicBytes(uuid: UUID, value: ByteArray) {
        if (value.isEmpty()) return

        when (uuid) {
            STATE_CHAR_UUID -> {
                val stateByte = value[0].toInt() and 0xFF
                FridayLogger.i(TAG, "Received Wearable STATE update: 0x%02X".format(stateByte))
                when (stateByte) {
                    0x01 -> {
                        // Wake-word detected on wearable!
                        FridayLogger.i(TAG, "★ Wearable reported wake-word trigger 'Friday'!")
                        mainHandler.post {
                            onWakeWordDetected?.invoke()
                        }
                    }
                    0x02 -> {
                        FridayLogger.d(TAG, "★ Wearable reported VOICE RECORDING started!")
                        continuousDictationMode = false
                        if (!_isAudioStreaming.value) {
                            _isAudioStreaming.value = true
                            _streamChunksReceived.value = 0
                            resetStreamBuffers()
                            resetStreamTimeout()
                            mainHandler.post {
                                onAudioStreamStarted?.invoke()
                            }
                        } else {
                            resetStreamTimeout()
                        }
                    }
                    0x03 -> {
                        if (dataCollectionMode) {
                            FridayLogger.i(TAG, "★ Wearable entered CONTINUOUS STREAM (0x11) for Data Collection Mode!")
                        } else {
                            FridayLogger.i(TAG, "★ Wearable entered CONTINUOUS LISTEN (dictation) mode!")
                            continuousDictationMode = true
                        }
                        mainHandler.removeCallbacks(streamTimeoutRunnable)
                        _isAudioStreaming.value = true
                    }
                    0x00 -> {
                        FridayLogger.d(TAG, "Wearable is idle.")
                        if (suppressNextEndDispatch) {
                            _isAudioStreaming.value = false
                        } else {
                            val hasPendingAudio = synchronized(audioStreamLock) { decodedTotalSamples > 0 }
                            if (hasPendingAudio) {
                                FridayLogger.i(TAG, "Wearable signaled IDLE while decoded audio remains in buffer; finalizing stream")
                                finalizeAudioStream()
                            } else {
                                _isAudioStreaming.value = false
                            }
                        }
                    }
                }
            }

            COMMAND_CHAR_UUID -> {
                val packetType = value[0].toInt() and 0xFF
                when (packetType) {
                    0x00 -> {
                        // Direct text command (only if non-binary printable text with at least 2 letters)
                        if (value.size > 2) {
                            val text = String(value, 1, value.size - 1, Charsets.UTF_8).trim()
                            val isClean = text.isNotBlank() && !text.contains("\uFFFD") && text.count { it.isLetter() } >= 2
                            if (isClean) {
                                FridayLogger.i(TAG, "Received direct text command from wearable: '$text'")
                                mainHandler.post {
                                    onCommandTextReceived?.invoke(text)
                                }
                            }
                        }
                    }

                    0x01 -> {
                        // Audio Header: 0x01 | totalChunks (2B) | totalBytes (4B) | sampleRate (2B) = exactly 9 bytes
                        if (value.size == 9) {
                            val rate = ((value[7].toInt() and 0xFF) shl 8) or (value[8].toInt() and 0xFF)
                            if (rate == 16000) {
                                expectedChunks = ((value[1].toInt() and 0xFF) shl 8) or (value[2].toInt() and 0xFF)
                                expectedBytes = ((value[3].toInt() and 0xFF) shl 24) or
                                        ((value[4].toInt() and 0xFF) shl 16) or
                                        ((value[5].toInt() and 0xFF) shl 8) or
                                        (value[6].toInt() and 0xFF)
                                sampleRate = rate

                                _isAudioStreaming.value = true
                                _streamChunksReceived.value = 0
                                suppressNextEndDispatch = false
                                resetStreamBuffers()
                                resetStreamTimeout()
                                FridayLogger.i(TAG, "Incoming Wearable Audio Header: $expectedChunks chunks, $expectedBytes bytes @ ${sampleRate}Hz")

                                mainHandler.post {
                                    onAudioStreamStarted?.invoke()
                                }
                            } else {
                                FridayLogger.w(TAG, "Ignored invalid audio header (rate: $rate != 16000Hz)")
                            }
                        }
                    }

                    0x02 -> {
                        // Audio Chunk: 0x02 | chunkIndex (2B) | chunkPayload
                        if (value.size > 3) {
                            val chunkIdx = ((value[1].toInt() and 0xFF) shl 8) or (value[2].toInt() and 0xFF)
                            val payloadLen = value.size - 3
                            val collectionBypass = dataCollectionMode && !continuousDictationMode
                            val chunkSamples = synchronized(audioStreamLock) {
                                val decoded = streamAdpcmDecoder.decodeChunk(value, 3, payloadLen)
                                if (!collectionBypass) {
                                    decodedChunksAccumulator.add(decoded)
                                    decodedTotalSamples += decoded.size
                                }
                                decoded
                            }
                            _streamChunksReceived.value = _streamChunksReceived.value + 1
                            _isAudioStreaming.value = true

                            if (collectionBypass) {
                                onDataCollectionChunkReceived?.invoke(chunkSamples)
                            } else {
                                if (!continuousDictationMode) {
                                    resetStreamTimeout()
                                }

                                mainHandler.post {
                                    onAudioChunkReceived?.invoke(chunkIdx, chunkSamples)
                                }
                            }
                        }
                    }

                    0x03 -> {
                        // Audio End: 0x03 -> Finalize and dispatch (unless FridayService is synchronously draining manual dictation stop)
                        FridayLogger.i(TAG, "Wearable signaled end-of-audio sentinel (0x03)")
                        if (suppressNextEndDispatch) {
                            _isAudioStreaming.value = false
                        } else {
                            finalizeAudioStream()
                        }
                    }

                    0x04 -> {
                        // Battery Telemetry: 0x04 | percent (1B) | mv_hi | mv_lo
                        if (value.size >= 4) {
                            val rawPct = (value[1].toInt() and 0xFF).coerceIn(0, 100)
                            val mv = ((value[2].toInt() and 0xFF) shl 8) or (value[3].toInt() and 0xFF)

                            val currentPct = _batteryPercent.value
                            val stabilizedPct = if (currentPct == null) {
                                rawPct
                            } else {
                                // Phone-side hysteresis filter: prevents transient drops while charging or discharging
                                if (mv >= 4180 || rawPct >= currentPct + 2) {
                                    val step = (rawPct - currentPct).coerceIn(1, 3)
                                    currentPct + step
                                } else if (rawPct <= currentPct - 1) {
                                    currentPct - 1
                                } else {
                                    currentPct
                                }
                            }
                            _batteryPercent.value = stabilizedPct
                            _batteryMillivolts.value = mv
                            FridayLogger.d(TAG, "Wearable battery telemetry: $stabilizedPct% (raw: $rawPct%, ${mv}mV)")
                        }
                    }
                }
            }
        }
    }
}

/**
 * High-performance, zero-dependency IMA-ADPCM 4-bit audio decoder in Kotlin.
 * Expands compressed 4-bit audio frames back into standard 16-bit PCM float samples [-1.0f, 1.0f].
 */
object ImaAdpcmDecoder {
    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    fun decode(adpcmData: ByteArray): FloatArray {
        val decoder = StreamImaAdpcmDecoder()
        return decoder.decodeChunk(adpcmData, 0, adpcmData.size)
    }
}

/**
 * Stateful, zero-allocation IMA-ADPCM 4-bit streaming decoder.
 * Preserves predictor state (valprev, index) across BLE chunk boundaries to eliminate
 * inter-chunk clicks/drift and avoid redundant end-of-stream re-decoding.
 */
class StreamImaAdpcmDecoder {
    companion object {
        private val STEP_TABLE = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
            19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )

        private val INDEX_TABLE = intArrayOf(
            -1, -1, -1, -1, 2, 4, 6, 8,
            -1, -1, -1, -1, 2, 4, 6, 8
        )
    }

    private var valprev = 0
    private var index = 0

    fun reset() {
        valprev = 0
        index = 0
    }

    private fun decodeNibble(delta: Int): Float {
        val step = STEP_TABLE[index]
        var vpdiff = step shr 3
        if ((delta and 4) != 0) vpdiff += step
        if ((delta and 2) != 0) vpdiff += (step shr 1)
        if ((delta and 1) != 0) vpdiff += (step shr 2)

        if ((delta and 8) != 0) {
            valprev -= vpdiff
        } else {
            valprev += vpdiff
        }

        if (valprev > 32767) valprev = 32767
        else if (valprev < -32768) valprev = -32768

        index += INDEX_TABLE[delta]
        if (index < 0) index = 0
        else if (index > 88) index = 88

        return valprev / 32768.0f
    }

    fun decodeChunk(adpcmData: ByteArray, offset: Int = 0, length: Int = adpcmData.size - offset): FloatArray {
        if (length <= 0) return FloatArray(0)
        val out = FloatArray(length * 2)
        var outIdx = 0
        val end = offset + length
        for (i in offset until end) {
            val byteVal = adpcmData[i].toInt() and 0xFF
            out[outIdx++] = decodeNibble(byteVal and 0x0F)
            out[outIdx++] = decodeNibble((byteVal shr 4) and 0x0F)
        }
        return out
    }
}
