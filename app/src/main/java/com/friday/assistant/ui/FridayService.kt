package com.friday.assistant.ui

import android.service.voice.VoiceInteractionService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.friday.assistant.audio.PipelineState
import com.friday.assistant.audio.SpeechToTextHelper
import com.friday.assistant.core.FridayApplication
import com.friday.assistant.core.ModelManager
import com.friday.assistant.intelligence.AgentCore
import com.friday.assistant.tools.ToolRegistrar
import com.friday.assistant.ui.overlay.OverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class FridayService : VoiceInteractionService(), TextToSpeech.OnInitListener {

    companion object {
        private const val TAG = "FridayService"
        const val ACTION_RELOAD_MODELS = "com.friday.assistant.ACTION_RELOAD_MODELS"
        const val ACTION_SHOW_OVERLAY = "com.friday.assistant.ACTION_SHOW_OVERLAY"
        const val ACTION_TRIGGER_GESTURE = "com.friday.assistant.ACTION_TRIGGER_GESTURE"
        const val ACTION_PAUSE_WAKEWORD = "com.friday.assistant.ACTION_PAUSE_WAKEWORD"
        const val ACTION_RESUME_WAKEWORD = "com.friday.assistant.ACTION_RESUME_WAKEWORD"
        const val ACTION_SPEAK_REMINDER = "com.friday.assistant.ACTION_SPEAK_REMINDER"

        @Volatile
        var instance: FridayService? = null
            private set

        const val ACTION_RELOAD_BLE_WEARABLE = "com.friday.assistant.ACTION_RELOAD_BLE_WEARABLE"
        const val ACTION_TOGGLE_DATA_COLLECTION = "com.friday.assistant.ACTION_TOGGLE_DATA_COLLECTION"
        const val ACTION_RELOAD_WHISPER = "com.friday.assistant.ACTION_RELOAD_WHISPER"
        const val EXTRA_DATA_COLLECTION_ENABLED = "extra_data_collection_enabled"

        fun reloadModels() {
            instance?.let { service ->
                service.serviceScope.launch(Dispatchers.IO) {
                    val modelManager = com.friday.assistant.core.ModelManager(service)
                    if (modelManager.isLlmLoaded()) {
                        val path = modelManager.getLlmModelPath()
                        com.friday.assistant.core.FridayLogger.i(TAG, "Reloading LLM GGUF model: $path")
                        FridayApplication.llamaEngine.loadModel(path)
                    }
                }
            }
        }

        fun reloadWhisperModel() {
            instance?.reloadWhisperModelInternal()
        }

        fun setDataCollectionEnabled(enabled: Boolean) {
            instance?.setDataCollectionEnabledInternal(enabled)
        }

        fun reloadBleWearable() {
            instance?.reloadBleWearableInternal()
        }

        fun showOverlay(startListening: Boolean = true) {
            instance?.showOverlay(startListening)
        }

        fun triggerGestureActivation() {
            instance?.triggerGestureActivationInternal()
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main)

    // Core engine dependencies
    private lateinit var modelManager: ModelManager
    // agentCore and memoryManager are application-level singletons (FridayApplication.agentCore /
    // FridayApplication.memoryManager) — accessed via property delegation to avoid duplicating
    // the heavy NLU ONNX session on every service restart.
    private val agentCore: AgentCore get() = FridayApplication.agentCore
    private lateinit var audioCaptureManager: com.friday.assistant.audio.AudioCaptureManager
    private lateinit var speechToTextHelper: SpeechToTextHelper
    private var wakeWordDetector: com.friday.assistant.audio.WakeWordDetector? = null
    private var dictationStopDetector: com.friday.assistant.audio.WakeWordDetector? = null
    private var dataCollectionWakeDetector: com.friday.assistant.audio.WakeWordDetector? = null
    private var falsePositiveCollector: com.friday.assistant.audio.FalsePositiveCollector? = null
    private var bleWearableManager: com.friday.assistant.ble.FridayBleWearableManager? = null
    @Volatile
    private var isDataCollectionActive = false
    
    private var overlayManager: OverlayManager? = null
    private var tts: TextToSpeech? = null
    private var isTtsInitialized = false

    // Audio focus management
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var ttsSafetyTimeoutJob: kotlinx.coroutines.Job? = null

    val pipelineState = MutableStateFlow(PipelineState.IDLE)

    override fun onCreate() {
        super.onCreate()
        com.friday.assistant.core.FridayLogger.i(TAG, "FridayService onCreate")
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        // 1. Initialize core logic components
        modelManager = ModelManager(this)
        audioCaptureManager = com.friday.assistant.audio.AudioCaptureManager(this)
        FridayApplication.agentCore  // warm up singleton

        // Pre-warm contacts and installed-app cache in background so first query has zero Binder/DB stall
        serviceScope.launch(Dispatchers.IO) {
            try {
                com.friday.assistant.intelligence.ContactHelper.getContacts(this@FridayService)
                com.friday.assistant.core.InstalledAppsCache.getApps(this@FridayService)
            } catch (_: Exception) {}
        }

        // 2. Register Agentic Tools
        ToolRegistrar.registerAll(this, FridayApplication.memoryManager)

        // 3. Setup TTS
        tts = TextToSpeech(applicationContext, this)

        // 4. Setup Speech to Text Helper
        speechToTextHelper = SpeechToTextHelper(
            context = this,
            onTranscriptUpdate = { text ->
                if (isContinuousDictationActive) {
                    val existing = synchronized(dictationTranscriptParts) {
                        dictationTranscriptParts.joinToString(" ")
                    }.trim()
                    val combined = listOf(existing, text).filter { it.isNotBlank() }.joinToString(" ")
                    val preview = if (combined.length > 240) "...${combined.takeLast(240)}" else combined
                    overlayManager?.updateState(pipelineState.value, "Listening (Dictation)", trans = preview)
                } else {
                    overlayManager?.updateState(pipelineState.value, "Listening...", trans = text)
                }
            },
            onFinalResult = { finalResult ->
                launchAgentQuery(finalResult)
            },
            onRmsUpdate = { amplitude ->
                if (pipelineState.value == PipelineState.LISTENING) {
                    overlayManager?.updateAmplitude(amplitude)
                }
            },
            onStateChanged = { state ->
                if (isContinuousDictationActive) {
                    if (state == PipelineState.IDLE) {
                        serviceScope.launch {
                            kotlinx.coroutines.delay(150L)
                            if (isContinuousDictationActive) {
                                speechToTextHelper.startListening()
                            }
                        }
                    }
                    return@SpeechToTextHelper
                }
                transitionToState(state)
            },
            onEarlyCommit = { _ -> /* Activates fast deterministic command early-commit */ }
        ).apply {
            warmUp()
        }

        // 5. Initialize UI Overlay Manager
        overlayManager = OverlayManager(
            context = this,
            onMicClick = { toggleListening() },
            onClose = {
                com.friday.assistant.core.FridayLogger.i(TAG, "Overlay close clicked - dismissing overlay and stopping speech/listening")
                if (isContinuousDictationActive) {
                    serviceScope.launch { finalizeContinuousDictation(speakConfirmation = false) }
                    return@OverlayManager
                }
                try {
                    tts?.stop()
                } catch (e: Exception) {
                    com.friday.assistant.core.FridayLogger.e(TAG, "Error stopping TTS on close", e)
                }
                overlayManager?.dismiss()
                transitionToState(PipelineState.IDLE)
            }
        )

        // 6. Observe agent updates to keep overlay text in sync
        agentCore.agentStatusFlow.onEach { statusText ->
            if (!isContinuousDictationActive && !isDictationProcessing) {
                overlayManager?.updateState(pipelineState.value, statusText)
            }
        }.launchIn(serviceScope)

        // 7. Setup Two-Stage Neural Wake Word Detector
        wakeWordDetector = com.friday.assistant.audio.WakeWordDetector(this, modelManager) {
            com.friday.assistant.core.FridayLogger.i(TAG, "Neural wake word 'friday' detected!")
            serviceScope.launch {
                onWakeWordTriggered()
            }
        }
        dictationStopDetector = com.friday.assistant.audio.WakeWordDetector(this, modelManager) {
            onDictationWakeWordDetected()
        }
        falsePositiveCollector = com.friday.assistant.audio.FalsePositiveCollector.forContext(this)
        dataCollectionWakeDetector = com.friday.assistant.audio.WakeWordDetector(
            context = this,
            modelManager = modelManager,
            onWakeWordDetected = {},
            onWakeWordDetectedWithScore = { score ->
                falsePositiveCollector?.onWakeWordTrigger(score)
            }
        )

        // 8. Setup BLE Wearable Manager (Seeed Studio XIAO nRF52840 Sense)
        bleWearableManager = com.friday.assistant.ble.FridayBleWearableManager.getInstance(this).apply {
            onWakeWordDetected = {
                onWearableWakeWordTriggered()
            }
            onAudioStreamStarted = {
                onWearableAudioStreamStarted()
            }
            onAudioChunkReceived = { chunkIdx, chunkSamples ->
                onWearableAudioChunkReceived(chunkIdx, chunkSamples)
            }
            onDataCollectionChunkReceived = { chunkSamples ->
                onDataCollectionAudioChunk(chunkSamples)
            }
            onCommandAudioReceived = { audioSamples ->
                onWearableAudioCommandReceived(audioSamples)
            }
            onDictationFinished = { fullAudio ->
                if (isFinalizingDictation || isDictationProcessing) {
                    com.friday.assistant.core.FridayLogger.d(TAG, "Ignoring onDictationFinished — finalization already in progress")
                } else {
                    isContinuousDictationActive = false
                    dictationStopDetector?.stopListening()
                    serviceScope.launch(Dispatchers.Default) {
                        processFullDictationAudio(fullAudio, speakConfirmation = true)
                    }
                }
            }
            onDictationSegmentReady = { segment ->
                // Kept for backward compatibility
            }
            onCommandTextReceived = { text ->
                onWearableTextCommandReceived(text)
            }
            // Pre-load Whisper & resume 0x11 data collection stream whenever pendant connects
            connectionState.onEach { connState ->
                if (connState == com.friday.assistant.ble.FridayBleWearableManager.ConnectionState.CONNECTED) {
                    if (isDataCollectionActive) {
                        com.friday.assistant.core.FridayLogger.i(TAG, "BLE connected while Data Collection Mode active — auto-starting 0x11 stream")
                        setDataCollectionMode(true)
                        sendControlByte(0x11)
                    }
                    serviceScope.launch(Dispatchers.IO) {
                        val whisperEngine = FridayApplication.whisperEngine
                        if (!whisperEngine.isModelLoaded()) {
                            val whisperPath = modelManager.getWhisperModelPath()
                            if (File(whisperPath).exists()) {
                                val ok = whisperEngine.loadModel(whisperPath)
                                com.friday.assistant.core.FridayLogger.i(TAG, "Pre-warmed Whisper model on BLE connect: $ok")
                            }
                        }
                    }
                }
            }.launchIn(serviceScope)
        }
    }

    override fun onReady() {
        super.onReady()
        com.friday.assistant.core.FridayLogger.i(TAG, "VoiceInteractionService is ready")
        instance = this

        // Models are loaded on-demand to minimize startup RAM and battery consumption
        startWakeWordListening()
        reloadBleWearableInternal()
        val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("data_collection_mode", false)) {
            setDataCollectionEnabledInternal(true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        com.friday.assistant.core.FridayLogger.i(TAG, "onStartCommand received action: $action")
        
        if (action == ACTION_SHOW_OVERLAY) {
            showOverlay()
        } else if (action == ACTION_TRIGGER_GESTURE) {
            triggerGestureActivationInternal()
        } else if (action == ACTION_PAUSE_WAKEWORD) {
            stopWakeWordListening()
        } else if (action == ACTION_RESUME_WAKEWORD) {
            startWakeWordListening()
        } else if (action == ACTION_RELOAD_BLE_WEARABLE) {
            reloadBleWearableInternal()
        } else if (action == ACTION_TOGGLE_DATA_COLLECTION) {
            val enabled = intent.getBooleanExtra(EXTRA_DATA_COLLECTION_ENABLED, false)
            setDataCollectionEnabledInternal(enabled)
        } else if (action == ACTION_RELOAD_WHISPER) {
            reloadWhisperModelInternal()
        } else if (action == ACTION_SPEAK_REMINDER) {
            val text = intent.getStringExtra(ReminderReceiver.EXTRA_REMINDER_TEXT) ?: "You have a reminder."
            speakReminder(text)
        }

        return START_STICKY
    }

    private suspend fun setupNativeModels() {
        // GGUF model is loaded lazily inside AgentCore on first complex query to prevent memory starvation at startup
    }

    fun speakReminder(reminderText: String) {
        serviceScope.launch {
            overlayManager?.show(PipelineState.SPEAKING)
            val speech = "Reminder: $reminderText"
            transitionToState(PipelineState.SPEAKING, statusMessage = "Reminder", responseText = speech)
            speakResponse(speech)
        }
    }

    private fun transitionToState(
        newState: PipelineState,
        statusMessage: String? = null,
        responseText: String = "",
        transcriptText: String = ""
    ) {
        if (newState != PipelineState.SPEAKING) {
            cancelTtsSafetyTimeout()
        }
        val oldState = pipelineState.value
        if (oldState != newState) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Transitioning state from $oldState to $newState")
            pipelineState.value = newState
            val status = statusMessage ?: getStatusText(newState)
            overlayManager?.updateState(newState, status, trans = transcriptText, resp = responseText)
            
            if (newState == PipelineState.IDLE) {
                abandonAudioFocus()
                overlayManager?.updateAmplitude(0f)
                speechToTextHelper.onIdle()
                
                // Auto-dismiss overlay — hold for 3 seconds after speaking or 1.5s so user can read response
                val dismissDelay = if (oldState == PipelineState.SPEAKING) 3000L else 1500L
                serviceScope.launch {
                    kotlinx.coroutines.delay(dismissDelay)
                    if (pipelineState.value == PipelineState.IDLE) {
                        com.friday.assistant.core.FridayLogger.i(TAG, "Auto-dismissing overlay after task completion")
                        overlayManager?.dismiss()
                    }
                }

                // Restore normal wake-word mode; stops listener if 24/7 wake_word_enabled is false
                wakeWordDetector?.setBargeInMode(false)
                val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
                if (prefs.getBoolean("wake_word_enabled", false)) {
                    startWakeWordListening()
                } else {
                    stopWakeWordListening()
                }
            } else if (newState == PipelineState.SPEAKING) {
                // Only arm voice barge-in for long answers (not 1-second tool confirmations like "Launching Google")
                val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
                val bargeInEnabled = prefs.getBoolean("barge_in_enabled", true)
                if (bargeInEnabled && shouldArmBargeInForSpeech) {
                    startWakeWordListening(forBargeIn = true)
                    bleWearableManager?.sendControlByte(0x10)
                } else {
                    stopWakeWordListening()
                }
            } else {
                stopWakeWordListening()
            }
        }
    }

    private fun startWakeWordListening(forBargeIn: Boolean = false) {
        val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("assistant_enabled", true)
        val wakeWordEnabled = prefs.getBoolean("wake_word_enabled", false)
        val bargeInEnabled = prefs.getBoolean("barge_in_enabled", true)
        if (!enabled || (!forBargeIn && !wakeWordEnabled) || (forBargeIn && !bargeInEnabled)) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Wake-word listening inactive (assistantEnabled=$enabled, wakeWordEnabled=$wakeWordEnabled, forBargeIn=$forBargeIn)")
            return
        }

        val hasMicPerm = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            com.friday.assistant.core.FridayLogger.w(TAG, "No mic permission - cannot start wake-word listening")
            return
        }

        val allowedState = if (forBargeIn) {
            pipelineState.value == PipelineState.SPEAKING
        } else {
            pipelineState.value == PipelineState.IDLE
        }

        if (allowedState) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Starting wake-word listening (forBargeIn=$forBargeIn)")
            val detector = wakeWordDetector
            if (detector != null) {
                detector.setBargeInMode(forBargeIn)
                audioCaptureManager.registerListener(detector)
                detector.startListening()
                audioCaptureManager.startCapture()
            }
        }
    }

    private fun stopWakeWordListening() {
        com.friday.assistant.core.FridayLogger.d(TAG, "Stopping background wake-word listening")
        val detector = wakeWordDetector
        if (detector != null) {
            detector.stopListening()
            audioCaptureManager.unregisterListener(detector)
        }
        audioCaptureManager.stopCapture()
    }

    fun triggerGestureActivationInternal() {
        val enabled = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE).getBoolean("assistant_enabled", true)
        if (!enabled) {
            com.friday.assistant.core.FridayLogger.d(TAG, "triggerGestureActivation ignored — assistant is disabled by preference")
            return
        }
        com.friday.assistant.core.FridayLogger.i(TAG, "Triggering instant gesture voice activation")
        serviceScope.launch {
            if (pipelineState.value == PipelineState.SPEAKING) {
                try { tts?.stop() } catch (e: Exception) { Log.e(TAG, "Error stopping TTS", e) }
            }
            overlayManager?.show()
            transitionToState(PipelineState.LISTENING)
            speechToTextHelper.startListening()
        }
    }

    private var currentQueryJob: kotlinx.coroutines.Job? = null
    private var queryGenerationId: Long = 0L
    private var shouldArmBargeInForSpeech: Boolean = false

    private fun launchAgentQuery(query: String) {
        currentQueryJob?.cancel()
        val myGen = ++queryGenerationId
        currentQueryJob = serviceScope.launch {
            executeAgentQuery(query, myGen)
        }
    }

    private fun interruptActivePipeline(source: String) {
        com.friday.assistant.core.FridayLogger.i(TAG, "Interrupting active pipeline (source=$source, state=${pipelineState.value})")
        queryGenerationId++
        cancelTtsSafetyTimeout()
        try {
            tts?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping TTS during interrupt", e)
        }
        currentQueryJob?.cancel()
        currentQueryJob = null
        pendantWakeTimeoutJob?.cancel()
        partialWhisperJob?.cancel()
        partialWhisperJob = null
        streamingAudioBuffer.clear()
        lastPartialTranscript = ""
        isPendantWakeActive = false
        FridayApplication.llamaEngine.abortGeneration()
        FridayApplication.whisperEngine.abortTranscription()
    }

    private suspend fun onWakeWordTriggered() {
        interruptActivePipeline("phone_wake")
        overlayManager?.show()
        transitionToState(PipelineState.LISTENING)
        // No delay needed — SpeechRecognizer manages its own audio session setup
        com.friday.assistant.core.FridayLogger.d(TAG, "STT start triggered immediately (no mic handover delay)")
        speechToTextHelper.startListening()
    }

    private fun toggleListening() {
        if (isContinuousDictationActive) {
            serviceScope.launch { finalizeContinuousDictation(speakConfirmation = true) }
            return
        }
        if (pipelineState.value == PipelineState.LISTENING) {
            transitionToState(PipelineState.IDLE)
        } else {
            // Cancel TTS if speaking before listening
            if (pipelineState.value == PipelineState.SPEAKING) {
                tts?.stop()
            }
            serviceScope.launch {
                transitionToState(PipelineState.LISTENING)
                speechToTextHelper.startListening()
            }
        }
    }

    private suspend fun executeAgentQuery(query: String, genId: Long = queryGenerationId) {
        val cleanQuery = cleanAndValidateTranscript(query)
        if (cleanQuery.isBlank()) {
            com.friday.assistant.core.FridayLogger.w(TAG, "executeAgentQuery rejected invalid/garbled query: '$query'")
            if (genId == queryGenerationId) {
                transitionToState(PipelineState.IDLE)
                overlayManager?.dismiss()
            }
            return
        }

        if (isContinuousDictationActive) {
            if (com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand(cleanQuery) ||
                Regex("\\b(stop|done|finish|end|save)\\b").containsMatchIn(cleanQuery.lowercase())
            ) {
                val remainder = com.friday.assistant.audio.DictationAudioProcessor.stripTrailingDictationStop(cleanQuery)
                if (remainder.isNotBlank() && !com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand(remainder)) {
                    appendDictationSnippet(remainder)
                }
                finalizeContinuousDictation(speakConfirmation = true)
            } else {
                appendDictationSnippet(cleanQuery)
                resumeContinuousDictationOnPendant()
            }
            return
        }

        var responseAccumulator = ""
        var ttsBuffer = ""
        var isFirstChunk = true
        var lastUiUpdateMs = 0L

        val queryResult = withContext(Dispatchers.Default) {
            agentCore.processQuery(cleanQuery) { token ->
                serviceScope.launch {
                    if (genId != queryGenerationId) return@launch
                    if (pipelineState.value != PipelineState.THINKING && pipelineState.value != PipelineState.SPEAKING) {
                        transitionToState(PipelineState.THINKING, statusMessage = "Thinking...", transcriptText = query)
                    }
                    responseAccumulator += token
                    ttsBuffer += token

                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastUiUpdateMs >= 50L) {
                        overlayManager?.updateState(
                            state = pipelineState.value,
                            text = if (isFirstChunk) "Thinking..." else "Speaking...",
                            resp = responseAccumulator,
                            trans = query
                        )
                        lastUiUpdateMs = nowMs
                    }

                    val boundaryIndex = findPunctuationBoundary(ttsBuffer)
                    if (boundaryIndex != -1) {
                        val chunk = ttsBuffer.substring(0, boundaryIndex + 1).trim()
                        ttsBuffer = ttsBuffer.substring(boundaryIndex + 1)
                        if (chunk.isNotEmpty()) {
                            speakStreamChunk(chunk, isFirstChunk, responseAccumulator)
                            isFirstChunk = false
                        }
                    }
                }
            }
        }

        if (genId != queryGenerationId) {
            com.friday.assistant.core.FridayLogger.i(TAG, "Discarding stale query result (genId=$genId != current=$queryGenerationId)")
            return
        }

        if (queryResult.shouldStartDictation) {
            startContinuousDictation()
            return
        }

        // Final unconditional UI flush — ensures the complete response is always shown
        // even if the last tokens were gated out by the 50ms debounce
        if (responseAccumulator.isNotEmpty()) {
            overlayManager?.updateState(
                state = pipelineState.value,
                text = "Speaking...",
                resp = responseAccumulator,
                trans = query
            )
        }

        val response = queryResult.message

        if (queryResult.shouldDismissOverlay) {
            com.friday.assistant.core.FridayLogger.i(TAG, "Query requested immediate overlay dismiss (e.g., lock_phone)")
            overlayManager?.dismiss()
            transitionToState(PipelineState.IDLE)
            return
        }

        if (queryResult.isFastTool) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Fast tool result received (${response.length} chars): ${response.take(100)}")
            val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
            val confirmTools = prefs.getBoolean("voice_confirm_tools", true)
            if (confirmTools && response.isNotBlank()) {
                // Speak the confirmation/result then auto-dismiss
                com.friday.assistant.core.FridayLogger.d(TAG, "Speaking fast tool response via TTS")
                speakResponse(response)
            } else if (response.isNotBlank()) {
                // voice_confirm_tools is off — show result on overlay without TTS
                com.friday.assistant.core.FridayLogger.d(TAG, "voice_confirm_tools=false, showing result silently")
                overlayManager?.updateState(PipelineState.IDLE, response, trans = query, resp = response)
                transitionToState(PipelineState.IDLE, responseText = response, transcriptText = query)
            } else {
                transitionToState(PipelineState.IDLE, responseText = response, transcriptText = query)
            }
            return
        }

        if (pipelineState.value != PipelineState.THINKING && pipelineState.value != PipelineState.SPEAKING) {
            transitionToState(PipelineState.THINKING, statusMessage = "Thinking...", transcriptText = query)
        }

        val remainingText = ttsBuffer.trim()
        if (remainingText.isNotEmpty()) {
            speakStreamChunk(remainingText, isFirstChunk, responseAccumulator)
            isFirstChunk = false
        }

        if (responseAccumulator.isEmpty() && response.isNotEmpty()) {
            speakResponse(response)
        } else if (responseAccumulator.isNotEmpty() && isFirstChunk) {
            speakStreamChunk(responseAccumulator, true, responseAccumulator)
        }
    }

    private fun findPunctuationBoundary(text: String): Int {
        val boundaries = charArrayOf('.', '?', '!', '\n', ',', ';', ':')
        for (i in text.indices) {
            val c = text[i]
            if (boundaries.contains(c)) {
                return i
            }
        }
        return -1
    }

    private fun cleanTextForTts(text: String): String {
        var cleaned = text.replace("(?i)source\\s*link:\\s*https?://\\S+".toRegex(), "")
        cleaned = cleaned.replace("(?i)source:\\s*https?://\\S+".toRegex(), "")
        cleaned = cleaned.replace("https?://\\S+".toRegex(), "")
        cleaned = cleaned.replace(Regex("[*#_`~]"), "") // Strip markdown formatting symbols
        cleaned = cleaned.replace(Regex("\\[(.*?)\\]\\(.*?\\)"), "$1") // Strip markdown links
        cleaned = cleaned.replace(Regex("\\s+"), " ")
        return cleaned.trim()
    }

    private fun speakStreamChunk(chunk: String, isFirst: Boolean, fullResponseText: String) {
        if (!isTtsInitialized || tts == null) return
        
        val cleanedChunk = chunk.trim()
        if (cleanedChunk.isEmpty()) return

        val textToSpeak = cleanTextForTts(cleanedChunk)
        if (textToSpeak.isEmpty()) return

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }

        val result = if (isFirst) {
            shouldArmBargeInForSpeech = true // Streaming LLM responses are multi-sentence answers
            transitionToState(PipelineState.SPEAKING, responseText = fullResponseText)
            requestAudioFocus(exclusive = false)
            tts?.speak(textToSpeak, TextToSpeech.QUEUE_FLUSH, params, "${UTTERANCE_ID}_0")
        } else {
            overlayManager?.updateState(PipelineState.SPEAKING, "Speaking...", resp = fullResponseText)
            tts?.speak(textToSpeak, TextToSpeech.QUEUE_ADD, params, "${UTTERANCE_ID}_${System.currentTimeMillis()}")
        }

        if (result == TextToSpeech.ERROR) {
            com.friday.assistant.core.FridayLogger.e(TAG, "tts.speak returned ERROR in speakStreamChunk")
            serviceScope.launch {
                transitionToState(PipelineState.IDLE)
            }
        } else {
            startTtsSafetyTimeout(textToSpeak)
        }
    }

    private fun speakResponse(response: String) {
        if (!isTtsInitialized || tts == null) {
            com.friday.assistant.core.FridayLogger.e(TAG, "TTS not initialized (isTtsInitialized=$isTtsInitialized, tts=$tts)")
            transitionToState(PipelineState.IDLE, responseText = response)
            return
        }

        val textToSpeak = cleanTextForTts(response)
        if (textToSpeak.isBlank()) {
            transitionToState(PipelineState.IDLE, responseText = response)
            return
        }
        // Only arm barge-in on substantial responses (>= 45 chars), skipping short 1s tool confirmations
        shouldArmBargeInForSpeech = textToSpeak.length >= 45
        transitionToState(PipelineState.SPEAKING, responseText = response)
        requestAudioFocus(exclusive = false)
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        com.friday.assistant.core.FridayLogger.i(TAG, "Speaking via TTS (${textToSpeak.length} chars): ${textToSpeak.take(80)}")
        val result = tts?.speak(textToSpeak, TextToSpeech.QUEUE_FLUSH, params, UTTERANCE_ID)

        if (result == TextToSpeech.ERROR) {
            com.friday.assistant.core.FridayLogger.e(TAG, "tts.speak returned ERROR in speakResponse")
            transitionToState(PipelineState.IDLE, responseText = response)
        } else {
            startTtsSafetyTimeout(textToSpeak)
        }
    }

    private fun startTtsSafetyTimeout(text: String) {
        ttsSafetyTimeoutJob?.cancel()
        val timeoutMs = (text.length * 60L) + 3000L
        ttsSafetyTimeoutJob = serviceScope.launch {
            kotlinx.coroutines.delay(timeoutMs)
            if (pipelineState.value == PipelineState.SPEAKING) {
                com.friday.assistant.core.FridayLogger.w(TAG, "TTS safety timeout of ${timeoutMs}ms expired while in SPEAKING state. Forcing to IDLE.")
                transitionToState(PipelineState.IDLE)
            }
        }
    }

    private fun cancelTtsSafetyTimeout() {
        ttsSafetyTimeoutJob?.cancel()
        ttsSafetyTimeoutJob = null
    }

    private val UTTERANCE_ID = "friday_tts_utterance"

    private fun requestAudioFocus(exclusive: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val focusType = if (exclusive) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                            else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            val req = AudioFocusRequest.Builder(focusType)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { focusChange ->
                    com.friday.assistant.core.FridayLogger.d(TAG, "Audio focus change: $focusChange (state=${pipelineState.value})")
                    // Do NOT kill TTS on audio focus loss — the TTS engine itself manages its audio track,
                    // and on many devices (e.g. Samsung One UI) the TTS engine's track triggers a transient
                    // focus notification to our listener.
                }
                .build()
            val result = audioManager.requestAudioFocus(req)
            hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            audioFocusRequest = req
            com.friday.assistant.core.FridayLogger.d(TAG, "Audio focus requested (exclusive=$exclusive), granted=$hasAudioFocus")
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let {
                audioManager.abandonAudioFocusRequest(it)
                audioFocusRequest = null
            }
            hasAudioFocus = false
            com.friday.assistant.core.FridayLogger.d(TAG, "Audio focus abandoned")
        }
    }

    // ==========================================
    // TTS Callbacks
    // ==========================================

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                tts?.setAudioAttributes(audioAttributes)
            }
            var langResult = tts?.setLanguage(Locale.US)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                com.friday.assistant.core.FridayLogger.w(TAG, "Locale.US not supported/missing data, falling back to default locale")
                langResult = tts?.setLanguage(Locale.getDefault())
                com.friday.assistant.core.FridayLogger.i(TAG, "Fallback locale set with result: $langResult")
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    com.friday.assistant.core.FridayLogger.d(TAG, "TTS speaking started: $utteranceId")
                }

                override fun onDone(utteranceId: String?) {
                    com.friday.assistant.core.FridayLogger.d(TAG, "TTS speaking finished: $utteranceId")
                    serviceScope.launch {
                        transitionToState(PipelineState.IDLE)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    com.friday.assistant.core.FridayLogger.e(TAG, "TTS speaking error: $utteranceId")
                    serviceScope.launch {
                        transitionToState(PipelineState.IDLE)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    com.friday.assistant.core.FridayLogger.e(TAG, "TTS speaking error: $utteranceId, errorCode=$errorCode")
                    serviceScope.launch {
                        transitionToState(PipelineState.IDLE)
                    }
                }
            })
            isTtsInitialized = true
            com.friday.assistant.core.FridayLogger.i(TAG, "TTS Initialized successfully")
        } else {
            com.friday.assistant.core.FridayLogger.e(TAG, "TTS Initialization failed with status=$status")
        }
    }



    override fun onDestroy() {
        super.onDestroy()
        com.friday.assistant.core.FridayLogger.i(TAG, "FridayService destroyed")
        instance = null

        stopWakeWordListening()
        wakeWordDetector?.shutdown()
        dictationStopDetector?.shutdown()
        dataCollectionWakeDetector?.shutdown()
        falsePositiveCollector?.flushPartialBackground()
        bleWearableManager?.setEnabled(false)
        speechToTextHelper.destroy()
        overlayManager?.destroyOverlay()
        tts?.shutdown()

        serviceScope.launch(Dispatchers.IO) {
            FridayApplication.llamaEngine.freeModel()
            FridayApplication.whisperEngine.freeModel()
        }
    }

    fun reloadBleWearableInternal() {
        val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
        val assistantEnabled = prefs.getBoolean("assistant_enabled", true)
        val bleEnabled = prefs.getBoolean("ble_wearable_enabled", true)
        val shouldEnable = assistantEnabled && bleEnabled
        com.friday.assistant.core.FridayLogger.i(TAG, "reloadBleWearable: shouldEnable=$shouldEnable (assistant=$assistantEnabled, ble=$bleEnabled)")
        bleWearableManager?.setEnabled(shouldEnable)
    }

    fun reloadWhisperModelInternal() {
        serviceScope.launch(Dispatchers.IO) {
            val whisperEngine = FridayApplication.whisperEngine
            val path = modelManager.getWhisperModelPath()
            if (File(path).exists()) {
                whisperEngine.freeModel()
                val ok = whisperEngine.loadModel(path)
                com.friday.assistant.core.FridayLogger.i(TAG, "Reloaded Whisper model ($path): ok=$ok")
            }
        }
    }

    fun setDataCollectionEnabledInternal(enabled: Boolean) {
        if (isDataCollectionActive == enabled) return
        isDataCollectionActive = enabled
        getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("data_collection_mode", enabled)
            .apply()

        val connected = bleWearableManager?.connectionState?.value ==
            com.friday.assistant.ble.FridayBleWearableManager.ConnectionState.CONNECTED

        if (enabled) {
            com.friday.assistant.core.FridayLogger.i(TAG, "Enabling Option B Data Collection Mode (connected=$connected)")
            dataCollectionWakeDetector?.startListening()
            bleWearableManager?.setDataCollectionMode(true)
            if (connected) {
                bleWearableManager?.sendControlByte(0x11)
            }
        } else {
            com.friday.assistant.core.FridayLogger.i(TAG, "Disabling Option B Data Collection Mode")
            dataCollectionWakeDetector?.stopListening()
            falsePositiveCollector?.flushPartialBackground()
            bleWearableManager?.setDataCollectionMode(false)
            if (connected) {
                bleWearableManager?.sendControlByte(0x12)
            }
        }
    }

    private fun onDataCollectionAudioChunk(chunkSamples: FloatArray) {
        if (!isDataCollectionActive) return
        falsePositiveCollector?.feedChunk(chunkSamples)
        dataCollectionWakeDetector?.feedFloatStream(chunkSamples)
    }

    private var lastWearableWakeTriggerMs = 0L
    @Volatile
    private var isPendantWakeActive = false
    private var pendantWakeTimeoutJob: kotlinx.coroutines.Job? = null
    private var partialWhisperJob: kotlinx.coroutines.Job? = null
    private val streamingAudioBuffer = java.util.ArrayList<FloatArray>()
    private var lastPartialTranscribeChunk = 0
    private var lastPartialTranscript = ""

    // Continuous Listen / Lecture Dictation state ("Friday, listen" ... "Friday, stop")
    @Volatile
    private var isContinuousDictationActive = false
    @Volatile
    private var isDictationProcessing = false
    @Volatile
    private var isFinalizingDictation = false
    @Volatile
    private var isDictationStopCheckPending = false
    private val dictationTranscriptParts = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val dictationRingCapacity = 72_000 // 4.5s @ 16kHz rolling tail for "Friday, stop" detection
    private val dictationRollingRing = FloatArray(dictationRingCapacity)
    private var dictationRollingWriteIdx = 0
    private var dictationRollingCount = 0
    private val dictationRingLock = Any()
    private val dictationPreviewChunks = java.util.ArrayList<FloatArray>()
    private var dictationPreviewSamples = 0
    private var dictationPreviewJob: kotlinx.coroutines.Job? = null
    private var dictationStopCheckJob: kotlinx.coroutines.Job? = null

    private fun resetDictationStreamBuffers() {
        dictationPreviewJob?.cancel()
        dictationPreviewJob = null
        dictationStopCheckJob?.cancel()
        dictationStopCheckJob = null
        isDictationStopCheckPending = false
        synchronized(dictationRingLock) {
            dictationRollingWriteIdx = 0
            dictationRollingCount = 0
            dictationPreviewChunks.clear()
            dictationPreviewSamples = 0
        }
    }

    private fun appendToDictationRollingRing(samples: FloatArray) {
        synchronized(dictationRingLock) {
            for (s in samples) {
                dictationRollingRing[dictationRollingWriteIdx] = s
                dictationRollingWriteIdx = (dictationRollingWriteIdx + 1) % dictationRingCapacity
                if (dictationRollingCount < dictationRingCapacity) {
                    dictationRollingCount++
                }
            }
        }
    }

    private fun snapshotDictationRollingTail(maxSamples: Int): FloatArray {
        synchronized(dictationRingLock) {
            val count = kotlin.math.min(maxSamples, dictationRollingCount)
            if (count <= 0) return FloatArray(0)
            val out = FloatArray(count)
            val startIdx = (dictationRollingWriteIdx - count + dictationRingCapacity) % dictationRingCapacity
            for (i in 0 until count) {
                out[i] = dictationRollingRing[(startIdx + i) % dictationRingCapacity]
            }
            return out
        }
    }

    private suspend fun ensureWhisperModelLoaded(): com.friday.assistant.core.native.WhisperEngine? {
        val whisperEngine = FridayApplication.whisperEngine
        if (!whisperEngine.isModelLoaded()) {
            val whisperPath = modelManager.getWhisperModelPath()
            if (java.io.File(whisperPath).exists()) {
                whisperEngine.loadModel(whisperPath)
            }
        }
        return if (whisperEngine.isModelLoaded()) whisperEngine else null
    }

    private fun currentDictationPreview(): String {
        val full = synchronized(dictationTranscriptParts) {
            dictationTranscriptParts.joinToString(" ")
        }.trim()
        if (full.isEmpty()) return "Recording speech... Say 'Friday, stop' when finished."
        return if (full.length > 240) "...${full.takeLast(240)}" else full
    }

    private fun appendDictationSnippet(snippet: String) {
        val clean = snippet.trim()
        if (clean.isEmpty()) return
        synchronized(dictationTranscriptParts) {
            dictationTranscriptParts.add(clean)
        }
        val preview = currentDictationPreview()
        serviceScope.launch {
            if (isContinuousDictationActive) {
                overlayManager?.updateState(
                    PipelineState.LISTENING,
                    "Listening (Dictation)",
                    trans = preview
                )
            }
        }
    }

    private fun onDictationWakeWordDetected() {
        if (!isContinuousDictationActive || isDictationStopCheckPending) return
        isDictationStopCheckPending = true
        com.friday.assistant.core.FridayLogger.i(TAG, "Dictation stream wake-word ('Friday') detected — checking for stop command...")

        dictationStopCheckJob?.cancel()
        dictationStopCheckJob = serviceScope.launch(Dispatchers.Default) {
            try {
                // Keep streaming uninterrupted while trailing words (e.g. "stop") arrive over BLE
                kotlinx.coroutines.delay(1500L)
                if (!isContinuousDictationActive) return@launch

                // Cancel any preview Whisper call so the stop-check runs immediately
                FridayApplication.whisperEngine.abortTranscription()
                dictationPreviewJob?.cancel()

                val tailAudio = snapshotDictationRollingTail(60_800) // ~3.8s
                if (tailAudio.size < 16000) return@launch

                val whisperEngine = ensureWhisperModelLoaded() ?: return@launch
                val prepared = preprocessPendantAudio(tailAudio)
                val raw = whisperEngine.transcribe(prepared, initialPrompt = null, isLongForm = false).trim()
                val clean = com.friday.assistant.audio.DictationAudioProcessor.cleanDictationSegment(raw)
                com.friday.assistant.core.FridayLogger.i(TAG, "Dictation wake-tail transcript: '$clean' (raw='$raw')")

                if (isContinuousDictationActive &&
                    com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand(clean)
                ) {
                    com.friday.assistant.core.FridayLogger.i(TAG, "★ Voice stop command confirmed during dictation: '$clean'")
                    serviceScope.launch(Dispatchers.Main) {
                        finalizeContinuousDictation(speakConfirmation = true, trimTailSamples = 28_000)
                    }
                }
            } finally {
                isDictationStopCheckPending = false
            }
        }
    }

    private fun startContinuousDictation() {
        if (isDataCollectionActive) {
            setDataCollectionEnabledInternal(false)
        }
        val bleConnected = bleWearableManager?.connectionState?.value ==
            com.friday.assistant.ble.FridayBleWearableManager.ConnectionState.CONNECTED
        isContinuousDictationActive = true
        isPendantWakeActive = false
        pendantWakeTimeoutJob?.cancel()
        dictationTranscriptParts.clear()
        resetDictationStreamBuffers()

        overlayManager?.show()
        transitionToState(
            PipelineState.LISTENING,
            statusMessage = "Listening (Dictation)",
            transcriptText = "Recording speech... Say 'Friday, stop' when finished."
        )

        if (bleConnected) {
            dictationStopDetector?.startListening()
            bleWearableManager?.setContinuousDictationMode(true)
            bleWearableManager?.sendControlByte(0x11)
        } else {
            // Phone fallback if pendant isn't connected
            speechToTextHelper.startListening()
        }
        com.friday.assistant.core.FridayLogger.i(TAG, "Continuous dictation mode started (bleConnected=$bleConnected)")
    }

    private fun resumeContinuousDictationOnPendant() {
        if (!isContinuousDictationActive) return
        isPendantWakeActive = false
        pendantWakeTimeoutJob?.cancel()
        val bleConnected = bleWearableManager?.connectionState?.value ==
            com.friday.assistant.ble.FridayBleWearableManager.ConnectionState.CONNECTED
        if (bleConnected) {
            dictationStopDetector?.startListening()
            bleWearableManager?.setContinuousDictationMode(true)
            bleWearableManager?.sendControlByte(0x11)
        } else {
            speechToTextHelper.startListening()
        }
        transitionToState(
            PipelineState.LISTENING,
            statusMessage = "Listening (Dictation)",
            transcriptText = currentDictationPreview()
        )
    }

    private suspend fun finalizeContinuousDictation(speakConfirmation: Boolean, trimTailSamples: Int = 0) {
        if (isFinalizingDictation || isDictationProcessing) return
        isFinalizingDictation = true
        try {
            com.friday.assistant.core.FridayLogger.i(TAG, "Finalizing continuous dictation mode (trimTail=$trimTailSamples)...")

            isContinuousDictationActive = false
            isPendantWakeActive = false
            isDictationStopCheckPending = false
            pendantWakeTimeoutJob?.cancel()
            dictationStopDetector?.stopListening()
            FridayApplication.whisperEngine.abortTranscription()
            dictationPreviewJob?.cancel()
            dictationStopCheckJob?.cancel()
            resetDictationStreamBuffers()

            val bleConnected = bleWearableManager?.connectionState?.value ==
                com.friday.assistant.ble.FridayBleWearableManager.ConnectionState.CONNECTED
            if (bleConnected) {
                // Keep continuousDictationMode true and suppress 0x03/IDLE callbacks while 0x12 flushes
                // so the accumulated audio buffer stays intact for finalizeAudioStream(dispatchCallback = false).
                bleWearableManager?.beginManualDictationStop()
                bleWearableManager?.sendControlByte(0x12)
                // Brief yield so the pendant drains its final buffered frames before closing the accumulator
                kotlinx.coroutines.delay(180L)
            } else {
                bleWearableManager?.setContinuousDictationMode(false)
                speechToTextHelper.onIdle()
            }

            transitionToState(
                PipelineState.THINKING,
                statusMessage = "Transcribing recording...",
                transcriptText = "Processing recorded audio..."
            )
            overlayManager?.updateState(
                PipelineState.THINKING,
                "Transcribing recording...",
                trans = "Processing full recorded audio with Whisper...",
                resp = ""
            )

            // Drain any pending continuous audio from BLE wearable manager WITHOUT dispatching onCommandAudioReceived
            var fullAudio = bleWearableManager?.finalizeAudioStream(dispatchCallback = false) ?: FloatArray(0)
            if (trimTailSamples > 0 && fullAudio.size > trimTailSamples + 8000) {
                fullAudio = fullAudio.copyOfRange(0, fullAudio.size - trimTailSamples)
            }
            if (fullAudio.isNotEmpty()) {
                processFullDictationAudio(fullAudio, speakConfirmation)
            } else {
                val rawJoined = synchronized(dictationTranscriptParts) {
                    dictationTranscriptParts.joinToString(" ")
                }.replace(Regex("\\s+"), " ").trim()
                val fullTranscript = com.friday.assistant.audio.DictationAudioProcessor.stripTrailingDictationStop(rawJoined)
                dictationTranscriptParts.clear()
                saveAndAnnounceDictation(fullTranscript, speakConfirmation)
            }
        } finally {
            isFinalizingDictation = false
        }
    }

    private suspend fun processFullDictationAudio(audioSamples: FloatArray, speakConfirmation: Boolean) {
        if (isDictationProcessing) return
        isDictationProcessing = true
        try {
            if (audioSamples.isEmpty()) {
                val emptyMsg = "Stopped listening. No speech was captured to save."
                if (speakConfirmation) speakResponse(emptyMsg)
                else {
                    overlayManager?.dismiss()
                    transitionToState(PipelineState.IDLE)
                }
                return
            }

            val totalSeconds = audioSamples.size / 16000
            val utterances = com.friday.assistant.audio.DictationAudioProcessor.segmentSpeechUtterances(audioSamples)
            com.friday.assistant.core.FridayLogger.i(
                TAG,
                "Starting full dictation transcription on ${audioSamples.size} samples (~${totalSeconds}s), segmented into ${utterances.size} utterances"
            )
            transitionToState(
                PipelineState.THINKING,
                statusMessage = "Transcribing recording...",
                transcriptText = "Transcribing ${utterances.size} speech segments (~${totalSeconds}s)..."
            )
            overlayManager?.updateState(
                PipelineState.THINKING,
                "Transcribing recording...",
                trans = "Transcribing audio (~${totalSeconds}s)...",
                resp = ""
            )

            val whisperEngine = ensureWhisperModelLoaded()
            if (whisperEngine == null) {
                com.friday.assistant.core.FridayLogger.e(TAG, "Whisper model unavailable for dictation transcription")
                val errMsg = "Could not transcribe recording: speech model not loaded."
                if (speakConfirmation) speakResponse(errMsg)
                else {
                    overlayManager?.dismiss()
                    transitionToState(PipelineState.IDLE)
                }
                return
            }

            val transcripts = mutableListOf<String>()
            for ((idx, utterance) in utterances.withIndex()) {
                overlayManager?.updateState(
                    PipelineState.THINKING,
                    "Transcribing (${idx + 1}/${utterances.size})...",
                    trans = transcripts.joinToString(" ").ifBlank { "Transcribing speech..." },
                    resp = ""
                )
                val prepared = preprocessPendantAudio(utterance)
                val rawSegment = whisperEngine.transcribe(prepared, initialPrompt = null, isLongForm = true).trim()
                val clean = com.friday.assistant.audio.DictationAudioProcessor.cleanDictationSegment(rawSegment)
                if (clean.isNotBlank()) {
                    transcripts.add(clean)
                    com.friday.assistant.core.FridayLogger.i(TAG, "[Dictation segment $idx/${utterances.size}] '$clean'")
                }
            }

            val joined = transcripts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            val fullTranscript = com.friday.assistant.audio.DictationAudioProcessor.stripTrailingDictationStop(joined)
            saveAndAnnounceDictation(fullTranscript, speakConfirmation)
        } finally {
            isDictationProcessing = false
        }
    }

    private suspend fun saveAndAnnounceDictation(fullTranscript: String, speakConfirmation: Boolean) {
        if (fullTranscript.isBlank()) {
            val emptyMsg = "Stopped listening. No speech was captured to save."
            if (speakConfirmation) {
                speakResponse(emptyMsg)
            } else {
                overlayManager?.dismiss()
                transitionToState(PipelineState.IDLE)
            }
            return
        }

        withContext(Dispatchers.IO) {
            try {
                FridayApplication.database.dao().insertNote(
                    com.friday.assistant.core.db.NoteEntity(
                        content = fullTranscript,
                        tags = "dictation,transcript"
                    )
                )
            } catch (e: Exception) {
                com.friday.assistant.core.FridayLogger.e(TAG, "Failed saving continuous dictation note", e)
            }
        }

        val words = fullTranscript.split(Regex("\\s+")).filter { it.isNotBlank() }.size
        val summary = "Saved transcription of $words words to your notes."
        com.friday.assistant.core.FridayLogger.i(TAG, "Saved dictation note ($words words): ${fullTranscript.take(140)}")
        if (speakConfirmation) {
            overlayManager?.updateState(
                PipelineState.THINKING,
                "Saved Note",
                trans = fullTranscript.takeLast(140),
                resp = summary
            )
            speakResponse(summary)
        } else {
            overlayManager?.dismiss()
            transitionToState(PipelineState.IDLE, responseText = summary)
        }
    }

    private fun schedulePendantWakeTimeout(timeoutMs: Long = 9500L) {
        pendantWakeTimeoutJob?.cancel()
        pendantWakeTimeoutJob = serviceScope.launch {
            kotlinx.coroutines.delay(timeoutMs)
            if (isPendantWakeActive && pipelineState.value == PipelineState.LISTENING) {
                isPendantWakeActive = false
                lastPartialTranscript = ""
                if (isContinuousDictationActive) {
                    com.friday.assistant.core.FridayLogger.i(TAG, "Wake inside dictation timed out without 'stop' — resuming continuous listen")
                    resumeContinuousDictationOnPendant()
                } else {
                    com.friday.assistant.core.FridayLogger.i(TAG, "Pendant wake timed out after ${timeoutMs}ms without command completion — dismissing overlay")
                    transitionToState(PipelineState.IDLE)
                    overlayManager?.dismiss()
                }
            }
        }
    }

    private fun onWearableWakeWordTriggered() {
        val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("assistant_enabled", true)) return
        if (isDataCollectionActive) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Suppressing pendant wake overlay — Option B Data Collection Mode is active")
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastWearableWakeTriggerMs < 900L) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Ignoring wearable wake trigger — inside cooldown (${now - lastWearableWakeTriggerMs}ms)")
            return
        }
        lastWearableWakeTriggerMs = now

        com.friday.assistant.core.FridayLogger.i(TAG, "Wearable wake-word ('Friday') confirmed by pendant — activating assistant (was ${pipelineState.value}, dictating=$isContinuousDictationActive)")

        // Set state synchronously before BLE stream headers/chunks arrive on subsequent mainHandler posts
        if (!isContinuousDictationActive && pipelineState.value != PipelineState.IDLE) {
            interruptActivePipeline("wearable_wake")
        }

        val usePhoneMic = !isContinuousDictationActive && prefs.getBoolean("use_phone_mic_after_pendant_wake", false)
        if (usePhoneMic) {
            isPendantWakeActive = false
            lastPartialTranscript = ""
            requestAudioFocus(exclusive = false)
            overlayManager?.show()
            transitionToState(
                PipelineState.LISTENING,
                statusMessage = "Listening (Phone Mic)...",
                transcriptText = "Speak near phone..."
            )
            speechToTextHelper.startListening()
            return
        }

        isPendantWakeActive = true
        lastPartialTranscript = ""
        schedulePendantWakeTimeout(9500L)
        if (!isContinuousDictationActive) {
            requestAudioFocus(exclusive = false)
        }
        overlayManager?.show()
        transitionToState(
            PipelineState.LISTENING,
            statusMessage = if (isContinuousDictationActive) "Listening (Say 'stop' to finish)" else "Listening to Pendant...",
            transcriptText = if (isContinuousDictationActive) currentDictationPreview() else "Say command into pendant..."
        )
    }

    private fun onWearableAudioStreamStarted() {
        val prefs = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("assistant_enabled", true)) return
        if (isDataCollectionActive) return

        // Drop rogue or unauthenticated audio streams — overlay only opens for confirmed wake words or dictation
        if (!isPendantWakeActive && !isContinuousDictationActive) {
            com.friday.assistant.core.FridayLogger.w(TAG, "Dropping rogue wearable audio stream — wake word was not activated")
            return
        }

        streamingAudioBuffer.clear()
        lastPartialTranscribeChunk = 0
        lastPartialTranscript = ""
        partialWhisperJob?.cancel()
        if (!isContinuousDictationActive) {
            schedulePendantWakeTimeout(9500L)
        }
    }

    private fun onWearableAudioChunkReceived(chunkIdx: Int, chunkSamples: FloatArray) {
        val activeForWaveform = (isPendantWakeActive || isContinuousDictationActive) && pipelineState.value == PipelineState.LISTENING
        if (!activeForWaveform) return

        // Extend safety timeout periodically while genuine pendant command audio is streaming
        if (isPendantWakeActive && (chunkIdx == 0 || chunkIdx % 40 == 0)) {
            schedulePendantWakeTimeout(9500L)
        }

        // 1. Calculate DC-removed AC RMS energy from real PCM samples to drive glowing waveform
        var mean = 0.0f
        for (s in chunkSamples) mean += s
        mean /= chunkSamples.size.coerceAtLeast(1)
        var sumSq = 0.0f
        for (s in chunkSamples) {
            val ac = s - mean
            sumSq += ac * ac
        }
        val rms = kotlin.math.sqrt(sumSq / chunkSamples.size.coerceAtLeast(1))
        val normalizedAmp = (rms * 14.0f).coerceIn(0.08f, 1.0f)
        overlayManager?.updateAmplitude(normalizedAmp)

        if (isContinuousDictationActive && !isPendantWakeActive) {
            appendToDictationRollingRing(chunkSamples)
            dictationStopDetector?.feedFloatStream(chunkSamples)

            var previewSnapshot: FloatArray? = null
            synchronized(dictationRingLock) {
                dictationPreviewChunks.add(chunkSamples)
                dictationPreviewSamples += chunkSamples.size
                if (dictationPreviewSamples >= 72_000 &&
                    dictationPreviewJob?.isActive != true &&
                    !isDictationStopCheckPending
                ) {
                    val out = FloatArray(dictationPreviewSamples)
                    var pos = 0
                    for (arr in dictationPreviewChunks) {
                        System.arraycopy(arr, 0, out, pos, arr.size)
                        pos += arr.size
                    }
                    dictationPreviewChunks.clear()
                    dictationPreviewSamples = 0
                    previewSnapshot = out
                }
            }

            val toPreview = previewSnapshot
            if (toPreview != null) {
                dictationPreviewJob = serviceScope.launch(Dispatchers.Default) {
                    val utterances = com.friday.assistant.audio.DictationAudioProcessor.segmentSpeechUtterances(toPreview)
                    if (utterances.isEmpty()) return@launch
                    val whisperEngine = ensureWhisperModelLoaded() ?: return@launch
                    val parts = mutableListOf<String>()
                    for (utt in utterances) {
                        if (!isContinuousDictationActive || isDictationStopCheckPending) return@launch
                        if (utt.size < 6400) continue
                        val prepared = preprocessPendantAudio(utt)
                        val raw = whisperEngine.transcribe(prepared, initialPrompt = null, isLongForm = false).trim()
                        val clean = com.friday.assistant.audio.DictationAudioProcessor.cleanDictationSegment(raw)
                        if (clean.isNotBlank()) parts.add(clean)
                    }
                    val snippet = parts.joinToString(" ").trim()
                    if (snippet.isBlank() || !isContinuousDictationActive) return@launch

                    if (com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand(snippet)) {
                        com.friday.assistant.core.FridayLogger.i(TAG, "★ Voice stop command detected in dictation preview: '$snippet'")
                        serviceScope.launch(Dispatchers.Main) {
                            finalizeContinuousDictation(speakConfirmation = true, trimTailSamples = 40_000)
                        }
                    } else {
                        appendDictationSnippet(snippet)
                    }
                }
            }
            return
        }

        streamingAudioBuffer.add(chunkSamples)

        // 2. Real-time partial transcription after >= ~0.8s audio, throttled to every ~35 chunks (~560ms)
        if (chunkIdx >= 50 && chunkIdx - lastPartialTranscribeChunk >= 35 && partialWhisperJob?.isActive != true) {
            lastPartialTranscribeChunk = chunkIdx
            val totalSamples = streamingAudioBuffer.sumOf { it.size }
            if (totalSamples < 12800) return
            val snapshot = FloatArray(totalSamples)
            var offset = 0
            for (arr in streamingAudioBuffer) {
                System.arraycopy(arr, 0, snapshot, offset, arr.size)
                offset += arr.size
            }

            partialWhisperJob = serviceScope.launch(Dispatchers.Default) {
                val whisperEngine = FridayApplication.whisperEngine
                if (!whisperEngine.isModelLoaded()) {
                    val whisperPath = modelManager.getWhisperModelPath()
                    if (java.io.File(whisperPath).exists()) {
                        whisperEngine.loadModel(whisperPath)
                    }
                }
                if (whisperEngine.isModelLoaded()) {
                    val prepared = preprocessPendantAudio(snapshot)
                    val rawPartial = whisperEngine.transcribe(prepared, buildWhisperInitialPrompt()).trim()
                    val cleanPartial = cleanAndValidateTranscript(rawPartial, isPartial = true)
                    if (cleanPartial.isNotBlank() && pipelineState.value == PipelineState.LISTENING && isPendantWakeActive) {
                        lastPartialTranscript = cleanPartial
                        withContext(Dispatchers.Main) {
                            overlayManager?.updateState(
                                PipelineState.LISTENING,
                                "Listening to Pendant...",
                                trans = cleanPartial
                            )
                        }
                    }
                }
            }
        }
    }

    private fun onWearableAudioCommandReceived(audioSamples: FloatArray) {
        if (!isPendantWakeActive || isFinalizingDictation || isDictationProcessing) {
            com.friday.assistant.core.FridayLogger.w(
                TAG,
                "Ignoring wearable audio command — wakeActive=$isPendantWakeActive, dictating=$isContinuousDictationActive, finalizing=$isFinalizingDictation, processing=$isDictationProcessing"
            )
            return
        }
        // Immediately abort any in-flight partial Whisper pass so final transcription never blocks on mutex
        FridayApplication.whisperEngine.abortTranscription()
        partialWhisperJob?.cancel()
        pendantWakeTimeoutJob?.cancel()
        streamingAudioBuffer.clear()

        val partialFallback = lastPartialTranscript
        lastPartialTranscript = ""
        isPendantWakeActive = false

        serviceScope.launch {
            if (audioSamples.isEmpty()) {
                com.friday.assistant.core.FridayLogger.w(TAG, "Received empty pendant audio buffer")
                if (isContinuousDictationActive) {
                    resumeContinuousDictationOnPendant()
                } else {
                    transitionToState(PipelineState.IDLE)
                    overlayManager?.dismiss()
                }
                return@launch
            }

            // Compute DC-removed AC RMS & AC Peak so DC bias never masks chest-worn mic voice energy
            var sum = 0.0
            for (s in audioSamples) sum += s
            val mean = (sum / audioSamples.size).toFloat()
            var sumSq = 0.0
            var maxPeak = 0.0f
            for (s in audioSamples) {
                val ac = s - mean
                val abs = kotlin.math.abs(ac)
                if (abs > maxPeak) maxPeak = abs
                sumSq += (ac * ac)
            }
            val rms = kotlin.math.sqrt(sumSq / audioSamples.size).toFloat()
            com.friday.assistant.core.FridayLogger.i(
                TAG,
                "Received pendant audio: ${audioSamples.size} samples (${audioSamples.size / 16000.0f}s), AC_RMS: $rms, AC_Peak: $maxPeak, partialFallback: '$partialFallback'"
            )

            // Only drop for low energy if partial Whisper has not already recognized valid speech
            if (partialFallback.isBlank() && (rms < 0.0014f || maxPeak < 0.009f)) {
                com.friday.assistant.core.FridayLogger.i(TAG, "Dropping pendant audio due to low energy/silence (AC_RMS: $rms, AC_Peak: $maxPeak)")
                if (isContinuousDictationActive) {
                    resumeContinuousDictationOnPendant()
                } else {
                    transitionToState(PipelineState.IDLE)
                    overlayManager?.dismiss()
                }
                return@launch
            }

            transitionToState(PipelineState.THINKING, statusMessage = "Processing your command...", transcriptText = partialFallback)
            val whisperEngine = FridayApplication.whisperEngine
            if (!whisperEngine.isModelLoaded()) {
                val whisperPath = modelManager.getWhisperModelPath()
                if (java.io.File(whisperPath).exists()) {
                    whisperEngine.loadModel(whisperPath)
                }
            }

            val preparedSamples = preprocessPendantAudio(audioSamples)
            val rawTranscribed = if (whisperEngine.isModelLoaded()) {
                whisperEngine.transcribe(preparedSamples, buildWhisperInitialPrompt()).trim()
            } else {
                ""
            }

            var cleanTranscribed = cleanAndValidateTranscript(rawTranscribed)
            if (cleanTranscribed.isBlank() && partialFallback.isNotBlank()) {
                cleanTranscribed = cleanAndValidateTranscript(partialFallback)
                if (cleanTranscribed.isNotBlank()) {
                    com.friday.assistant.core.FridayLogger.i(TAG, "Using validated partial transcript fallback: '$cleanTranscribed'")
                }
            }
            val correctedTranscribed = if (cleanTranscribed.isNotBlank()) {
                com.friday.assistant.intelligence.ContactHelper.correctTranscript(this@FridayService, cleanTranscribed)
            } else {
                ""
            }

            if (correctedTranscribed.isNotBlank()) {
                com.friday.assistant.core.FridayLogger.i(TAG, "★ Chip speech cleanly transcribed: '$correctedTranscribed' (raw='$cleanTranscribed')")

                // Echo back to chip over BLE so it prints to the chip's Serial Monitor
                bleWearableManager?.sendTextToWearable(correctedTranscribed)

                overlayManager?.updateState(
                    PipelineState.THINKING,
                    "Processing command...",
                    trans = correctedTranscribed,
                    resp = correctedTranscribed
                )
                launchAgentQuery(correctedTranscribed)
            } else {
                com.friday.assistant.core.FridayLogger.w(TAG, "Pendant transcription was invalid or hallucinated: '$rawTranscribed'")
                if (isContinuousDictationActive) {
                    resumeContinuousDictationOnPendant()
                } else {
                    overlayManager?.updateState(
                        PipelineState.IDLE,
                        "Could not understand",
                        trans = "",
                        resp = ""
                    )
                    kotlinx.coroutines.delay(1200L)
                    transitionToState(PipelineState.IDLE)
                    overlayManager?.dismiss()
                }
            }
        }
    }

    private fun onWearableTextCommandReceived(text: String) {
        val clean = cleanAndValidateTranscript(text)
        if (clean.isNotBlank()) {
            overlayManager?.show()
            launchAgentQuery(clean)
        }
    }

    /**
     * Removes DC offset, trims leading/trailing silence (keeping 250ms speech padding),
     * and applies RMS loudness normalization + soft tanh limiter via [DictationAudioProcessor.preprocessAudio].
     */
    private fun preprocessPendantAudio(samples: FloatArray): FloatArray {
        return com.friday.assistant.audio.DictationAudioProcessor.preprocessAudio(samples)
    }

    private fun buildWhisperInitialPrompt(): String {
        val teams = com.friday.assistant.tools.search.SportsPrefs.getAllFollowedTeams(this).joinToString(", ")
        return "Friday, WhatsApp, Spotify, YouTube, cricket score, football score, $teams, flashlight, brightness, volume, WiFi, Bluetooth, alarm, timer, reminder, lock the phone."
    }

    private fun cleanAndValidateTranscript(raw: String, isPartial: Boolean = false): String {
        var text = raw.trim()
        // Strip Whisper bracketed / music tokens e.g. [BLANK_AUDIO], (music), [applause], ♪
        text = text.replace(Regex("\\[.*?\\]"), "")
            .replace(Regex("\\(.*?\\)"), "")
            .replace("♪", "")
            .replace("*", "")
            .trim()
        // Reject strings containing replacement characters (\uFFFD or ï¿½) or control codes like %08
        if (text.contains("\uFFFD") || text.contains("ï¿½") || text.contains("%08") || text.contains("\\x")) return ""
        // Must have at least 2 characters and contain at least one ASCII letter
        if (text.length < 2 || !text.any { it.isLetter() }) return ""

        val lower = text.lowercase()
        val exactHallucinations = listOf(
            "thank you.", "thank you", "you", "bye.", "bye",
            "watching", "subscribe", "music", "applause", "silence"
        )
        val prefixHallucinations = listOf("thanks for watching", "subtitles by", "amara.org")
        if (exactHallucinations.any { lower == it } || prefixHallucinations.any { lower.startsWith(it) }) return ""

        if (!isPartial) {
            // Alphanumeric ratio check (guards against garbled Unicode symbol trains)
            val alphaCount = text.count { it.isLetterOrDigit() || it.isWhitespace() }
            if (alphaCount.toFloat() / text.length < 0.70f) return ""
        }

        return text
    }

    fun showOverlay(startListening: Boolean = true) {
        val enabled = getSharedPreferences("friday_assistant_prefs", Context.MODE_PRIVATE).getBoolean("assistant_enabled", true)
        if (!enabled) {
            com.friday.assistant.core.FridayLogger.d(TAG, "Assistant is disabled by preference; not showing overlay")
            return
        }
        overlayManager?.show()
        if (startListening) {
            serviceScope.launch {
                if (pipelineState.value != PipelineState.IDLE) {
                    interruptActivePipeline("show_overlay")
                }
                transitionToState(PipelineState.LISTENING)
                speechToTextHelper.startListening()
            }
        }
    }

    /** Called by ScreenshotTool before dispatching the capture action. */
    fun hideOverlayForScreenshot() {
        serviceScope.launch { overlayManager?.dismiss() }
    }

    /** Called by ScreenshotTool after the capture has been dispatched. */
    fun restoreOverlayAfterScreenshot() {
        serviceScope.launch { overlayManager?.show() }
    }

    private fun getStatusText(state: PipelineState): String {
        return when (state) {
            PipelineState.IDLE -> "Active"
            PipelineState.LISTENING -> "Listening..."
            PipelineState.PROCESSING -> "Processing..."
            PipelineState.THINKING -> "Thinking..."
            PipelineState.SPEAKING -> "Speaking..."
        }
    }
}
