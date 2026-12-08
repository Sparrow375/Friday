# Task List: Seeed Studio XIAO nRF52840 Pendant Integration & Wake-Word Preparation

- [x] 1. Create `architechture.md` documenting the complete Friday Assistant architecture, including the new Seeed XIAO nRF52840 Sense BLE Pendant subsystem <!-- id: 0 -->
- [x] 2. Build Arduino PDM Microphone Test sketch (`firmware/xiao_mic_test/xiao_mic_test.ino`) to verify on-board microphone & audio levels <!-- id: 1 -->
- [x] 3. Build Arduino Audio Streaming sketch (`firmware/xiao_audio_recorder/xiao_audio_recorder.ino`) for PC-synchronized sample collection <!-- id: 2 -->
- [x] 4. Create Python PC dataset recorder script (`scripts/record_pendant_samples.py`) for recording "Friday" wake-word and noise samples directly from the pendant <!-- id: 3 -->
- [x] 5. Build full BLE Pendant Firmware (`firmware/xiao_friday_pendant/xiao_friday_pendant.ino`) with BLE GATT Server, PDM continuous audio capture, IMA-ADPCM compression, and wake-word trigger <!-- id: 4 -->
- [x] 6. Update Android BLE integration (`FridayBleWearableManager.kt`, `FridayService.kt`, `MainActivity.kt`) to support Seeed XIAO pendant discovery, wake-word trigger, and audio reception <!-- id: 5 -->
- [x] 7. Verify Android build compilation via `./gradlew compileDebugKotlin` <!-- id: 6 -->
- [x] 8. Record user voice samples (52 positive 'Friday' samples, 51 negative/noise samples) via Seeed XIAO Sense PDM mic <!-- id: 7 -->
- [x] 9. Build training pipeline (`scripts/train_pendant_wakeword.py`) with data augmentation, Log-Mel spectrogram extraction, and CNN training <!-- id: 8 -->
- [x] 10. Generate zero-dependency C++ inference engine (`firmware/xiao_friday_pendant/wakeword_model.h`) with weights and feature extractor <!-- id: 9 -->
- [x] 11. Wire `predictWakeWord()` into `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` for real-time on-chip wake-word detection <!-- id: 10 -->
- [x] 12. Evaluate model metrics via `scripts/test_pendant_model.py` and test on recorded dataset <!-- id: 11 -->
- [x] 13. Migrate pendant firmware from `ArduinoBLE` to native `Bluefruit52Lib` (zero library downloads required) <!-- id: 12 -->
- [x] 14. Compile and flash production wake-word pendant firmware to XIAO nRF52840 Sense <!-- id: 13 -->
- [x] 15. Diagnose live stream wake-word suppression (Root cause: 91.2% audio frame drop due to ISR buffer overwrite while loop() was executing, decimating contiguous speech into fragmented stutters) <!-- id: 14 -->
- [x] 16. Eliminate frame drops & accelerate TinyML inference:
  - [x] Direct DMA ring-buffer ingestion in `onPDMdata()` (guarantees contiguous 16kHz audio with 0 dropped frames)
  - [x] Precomputed Radix-2 FFT twiddle steps (eliminates 558 runtime `cosf`/`sinf` calls per pass)
  - [x] Bounded Mel filterbank projection (bins 7..127, cutting Mel matrix ops by 95%)
  - [x] Syllable hysteresis expansion to 16 frames (~250ms) to bridge natural pauses in "Friday"
  - [x] Added live FPS meter in Heartbeat telemetry (`~62.5 fps`) <!-- id: 15 -->
- [ ] 17. Upload updated firmware to Seeed XIAO Sense, verify 62.5 fps audio stream and live wake-word triggers (> 0.85) on "Friday" <!-- id: 16 -->
- [x] 18. Upgrade Pendant Firmware for VAD-triggered speech audio streaming (no wake-word required in debug mode) over BLE with flow control <!-- id: 17 -->
- [x] 19. Update Android BLE Manager & FridayService to stream pendant audio into local STT (Whisper) and display real-time transcribed text on phone overlay/screen <!-- id: 18 -->
- [x] 20. Add live wearable debug card / transcript display on MainActivity dashboard for real-time monitoring <!-- id: 19 -->
- [x] 22. Fix Phone Live Speech-to-Text (`SpeechToTextHelper.kt`): Target external SpeechRecognizer engine (Google / Samsung) via ComponentName to avoid binding to Friday's own empty `FridayRecognitionService` stub; auto-start listening on dashboard overlay open <!-- id: 21 -->
- [x] 23. Fix Pendant Live Transcription & Streaming Delivery:
  - Eliminate Whisper model delete/re-copy loop in `ModelManager.kt` and disable AAPT compression for `.bin`/`.onnx` in `build.gradle.kts`
  - Implement real-time partial transcription and real RMS audio metering during BLE chunk streaming
  - Implement stream finalization on `STATE_IDLE` (0x00) and packet silence timeout to prevent UI freezes
  - Request `CONNECTION_PRIORITY_HIGH` on Android BLE connection for maximum throughput <!-- id: 22 -->
- [x] 24. Optimize Pendant Firmware (`firmware/xiao_friday_pendant/xiao_friday_pendant.ino`):
  - Calibrate speech/silence thresholds (`speechFrames >= 4`, `silenceFrames >= 25`) to prevent diluting short voice commands with silence
  - Enhance `0x03` sentinel packet transmission with backpressure yielding <!-- id: 23 -->
- [x] 25. Verify Android build compilation (`assembleDebug`) and pendant firmware compilation <!-- id: 24 -->
- [x] 27. Update Pendant Firmware (`firmware/xiao_friday_pendant/xiao_friday_pendant.ino`): Add manual record commands (`0x05` with duration in seconds, `0x06` for stop), streaming continuous 16kHz audio frames over BLE, and sending `0x03` sentinel on completion <!-- id: 26 -->
- [x] 28. Enhance BLE Manager (`FridayBleWearableManager.kt`): Implement `startManualRecording(durationSec)` and `stopManualRecording()`, state flows for duration countdown/transcribing, and automatic local Whisper transcription upon stream completion <!-- id: 27 -->
- [x] 29. Update `FridayService.kt`: Integrate fast transcription handover without energy-filtering rejections for manual recordings <!-- id: 28 -->
- [x] 30. Upgrade Dashboard UI (`MainActivity.kt`): Add duration selection chips (3s, 5s, 10s), interactive manual record button with countdown, live streaming chunks, and fast transcript result card <!-- id: 29 -->
- [x] 31. Upgrade Assistant Chat UI (`MainActivity.kt`): Add direct Pendant recording button to input bar for hands-free conversational queries <!-- id: 30 -->
- [x] 32. Compile and verify pendant firmware via `scripts/compile_pendant.py` and Android build via `./gradlew assembleDebug` <!-- id: 31 -->
- [x] 33. Update `context.md`, `architechture.md`, commit and push to git <!-- id: 32 -->
- [x] 34. Investigate live streaming vs 5-second test slot architecture & diagnose failure points <!-- id: 33 -->
- [x] 35. Clarify & align with user on wake-word strategy: evaluate Whisper-based phone verification vs PC-synthesized on-chip TinyML <!-- id: 34 -->
- [x] 36. Build synthetic dataset generator (`scripts/generate_synthetic_pendant_dataset.py`) using `edge-tts` & `miniaudio` (generating diverse positive "Friday" and hard negative clips) <!-- id: 35 -->
- [x] 37. Fix `scripts/train_pendant_wakeword.py` (correct Conv2 height bound `ih >= 16`, train CNN on synthetic dataset, and export optimized `wakeword_model.h`) <!-- id: 36 -->
- [x] 38. Update Pendant Firmware (`firmware/xiao_friday_pendant/xiao_friday_pendant.ino`): set `debugVadStreamingMode = false`, fix `globalChunkIndex = 0` on wake detection, and tune silence duration <!-- id: 37 -->
- [x] 39. Compile firmware via `scripts/compile_pendant.py` and provide sketch for user IDE upload to Seeed Studio XIAO nRF52840 Sense <!-- id: 38 -->
- [x] 40. Purge manual recording commands and VAD streaming mode from Pendant Firmware (`firmware/xiao_friday_pendant/xiao_friday_pendant.ino`), raising wake confidence thresholds to strict 0.85 / moderate 0.72 and setting minimum speech floor to 85.0 RMS <!-- id: 39 -->
- [x] 41. Clean BLE Manager (`FridayBleWearableManager.kt`): remove manual recording StateFlows, methods, and duplicate Whisper STT pipeline <!-- id: 40 -->
- [x] 42. Gate assistant overlay in `FridayService.kt`: overlay ONLY pops up on confirmed on-chip wake-word trigger (`onWearableWakeWordTriggered`); rogue or unauthenticated audio streams dropped immediately <!-- id: 41 -->
- [x] 43. Clean up Android UI in `MainActivity.kt`: remove manual recording chips, buttons, test transcript cards, debug switches, and extra pendant mic icons, replacing with a clean autonomous status badge <!-- id: 42 -->
- [x] 44. Verify compilation for both Seeed XIAO firmware (`scripts/compile_pendant.py`) and Android app (`./gradlew assembleDebug`) <!-- id: 43 -->
- [x] 45. Investigate why the pendant was missing "Friday": discovered amplitude scale mismatch between synthetic and real PDM mic audio (15x louder), under-represented user voice (only 4.4% of dataset), and over-restrictive firmware thresholds (`MIN_SPEECH_RMS = 85.0f`, `WAKE_CONFIDENCE_STRICT = 0.85f`) <!-- id: 44 -->
- [x] 46. Retrain TinyWakeWordCnn on RTX 5060 Ti GPU prioritizing user voice: added peak normalization to both Python feature extractor and C++ circular buffer, augmented 52 user "Friday" samples 30x (speed, time, pitch, gain, noise mix) to 1,612 samples (53% of positive data), achieving 98.1% recall on user's real voice with 0.960 average confidence <!-- id: 45 -->
- [x] 47. Export optimized C++ inference engine to `firmware/xiao_friday_pendant/wakeword_model.h` with strided peak normalization <!-- id: 46 -->
- [x] 48. Calibrate firmware thresholds in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino`: lowered `MIN_SPEECH_RMS` to `60.0f` and `VAD_MULTIPLIER` to `1.35f` to capture conversational voice without missing initial "Fr-" fricatives; tuned `WAKE_CONFIDENCE_STRICT` to `0.78f` (instant trigger) and `WAKE_CONFIDENCE_MODERATE` to `0.62f` (2-hit debounce) <!-- id: 47 -->
- [x] 49. Verify firmware compilation cleanly via `python scripts/compile_pendant.py` (0 errors, 0 warnings) <!-- id: 48 -->
- [x] 50. Flash updated firmware `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` to Seeed Studio XIAO nRF52840 Sense via Arduino IDE <!-- id: 49 -->
- [x] 51. Update `context.md`, `architechture.md`, commit and push to git <!-- id: 50 -->
- [x] 52. Diagnose false activations in silence (Root causes: PDM mic noise floor 85-178 RMS exceeded MIN_SPEECH_RMS=60 causing permanent VAD lock + CNN normalized flat noise scoring 0.9997) <!-- id: 51 -->
- [x] 53. Implement boot noise calibration, elevated RMS speech threshold (150.0f), and smooth adaptation in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` <!-- id: 52 -->
- [x] 54. Add hard amplitude silence floor (`maxAbs < 450 -> 0.0f`) in `firmware/xiao_friday_pendant/wakeword_model.h` to instantly eliminate 100% of silence false alarms <!-- id: 53 -->
- [x] 55. Build continuous dataset recorder (`scripts/record_continuous_wakeword.py`) supporting PC mic, XIAO pendant, or external audio files <!-- id: 54 -->
- [x] 56. Build automated gap/utterance slicer (`scripts/slice_wakeword_recording.py`) to auto-crop "Friday" bursts into 1.5s windows and harvest real silence gaps <!-- id: 55 -->
- [x] 57. Retrain wake-word model on RTX 5060 Ti GPU with real silence samples & user recordings, exporting verified weights to `wakeword_model.h` <!-- id: 56 -->
- [x] 58. Benchmark model with `test_pendant_model.py` and verify firmware compilation with `scripts/compile_pendant.py` <!-- id: 57 -->
- [x] 59. Update `context.md`, `architechture.md`, commit and push to git <!-- id: 58 -->
- [x] 60. Fix `ModuleNotFoundError: No module named 'scripts'` in `scripts/record_continuous_wakeword.py` <!-- id: 59 -->
- [x] 61. Calibrate VAD speech threshold in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` (`MIN_SPEECH_RMS = 115.0f`, `speechThreshold = backgroundRms * 1.25f + 15.0f`) and add real-time Serial feedback to ensure conversational speech is never blocked <!-- id: 60 -->
- [x] 62. Tune physical amplitude floor in `firmware/xiao_friday_pendant/wakeword_model.h` (`maxAbs < 320`) with 4-sample stride scan to capture natural speech peaks while rejecting room silence <!-- id: 61 -->
- [x] 63. Incorporate user's fresh continuous recordings from `friday_continuous_20261115_113300.wav`, retrain model on GPU (100% user recall at 0.946 confidence, 97.8% negative rejection), and export weights to `wakeword_model.h` <!-- id: 62 -->
- [x] 64. Update `context.md`, `architechture.md`, commit and push to git <!-- id: 63 -->
- [x] 65. Diagnose physical pendant wake-word failure: integer overflow in `sumSquares`, startup PDM DC transient poisoning `backgroundRms`, narrow VAD hangover (16 frames), and model translation variance <!-- id: 64 -->
- [x] 66. Refactor `scripts/slice_wakeword_recording.py` to extract all clean "Friday" utterances from user continuous recordings into positive dataset <!-- id: 65 -->
- [x] 67. Fix firmware numerical stability & VAD in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` (uint64_t sumSquares, NaN protection, startup DC transient settling delay, 45-frame hangover, calibrated 260 acoustic floor) <!-- id: 66 -->
- [x] 68. Rebuild Android APK (`app/build/outputs/apk/debug/app-debug.apk`) via `./gradlew assembleDebug` with manual record UI removed and overlay strictly gated <!-- id: 67 -->
- [x] 69. Ingest user's fresh continuous recordings (`friday_continuous_20261115_121634.wav`), slicing 60 new utterances to reach 138 total authentic user "Friday" samples <!-- id: 68 -->
- [x] 70. Diagnose room-noise false alarms and vocal boundary distortion: identified log-mel normalization without variance floor amplifying low-amplitude noise ripples, unincluded user `speech_*.wav` negatives, and foreign synthetic positives distorting the decision boundary <!-- id: 69 -->
- [x] 71. Implement hard standard deviation floor (`std >= 0.30f` / `variance >= 0.09f`) in Log-Mel feature extraction across both Python and C++ inference engine <!-- id: 70 -->
- [x] 72. Retrain TinyWakeWordCnn on RTX 5060 Ti GPU exclusively grounded on user's authentic voice (138 real user "Friday" samples, 0 synthetic positives), 10 user room noise clips (100x), 41 user negative speech clips (25x), and 1,000 synthetic negative words <!-- id: 71 -->
- [x] 73. Benchmark pure user-grounded model: achieves 93.4% average confidence, 94.2% recall on user's voice, 0% false alarms on room noise (16.9% avg score), 0% false alarms on negative speech (6.7% avg score), and 0% false alarms on synthetic English words (0.026% avg score) <!-- id: 72 -->
- [x] 74. Export verified C++ weights & feature extractor to `firmware/xiao_friday_pendant/wakeword_model.h` and verify Arduino sketch compilation (`python scripts/compile_pendant.py`) with 0 errors <!-- id: 73 -->
- [x] 75. Update `context.md`, commit and push to git, and deliver flashing & APK installation instructions <!-- id: 74 -->
- [x] 76. Update silence harvesting logic in `scripts/slice_wakeword_recording.py` (50% overlapping 1.5s windows for 2x density, auto-detection of pure silence recordings) and tune firmware thresholds in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` (`MIN_SPEECH_RMS = 135.0f`, `WAKE_CONFIDENCE_STRICT = 0.85f`, 3-hit debounce for moderate, and `backgroundRms` adaptation up to 350.0f) <!-- id: 75 -->
- [x] 77. User records room silence via `python scripts/record_continuous_wakeword.py --silence-only`, harvest authentic room silence clips, and retrain model on GPU <!-- id: 76 -->
- [x] 78. Ingest 111 authentic room silence clips (`silence_continuous_20261115_125057.wav`), expanding negative set to 121 real silence recordings <!-- id: 77 -->
- [x] 79. Retrain TinyWakeWordCnn on RTX 5060 Ti GPU (10,445 samples): achieves 96.3% confidence on user's "Friday", 96.4% recall at 0.70 threshold, and 98.2% zero-activation rejection across all 111 authentic room silence clips <!-- id: 78 -->
- [x] 80. Export verified C++ model to `firmware/xiao_friday_pendant/wakeword_model.h`, compile cleanly via `scripts/compile_pendant.py`, commit and push to git <!-- id: 79 -->
- [x] 81. Diagnose root causes of persistent live silence triggers: spatial ReLU bias in CNN activating on flat noise, room noise floor (~395 RMS) exceeding artificial 350.0f `backgroundRms` clamp, and sparse static silence training slices <!-- id: 80 -->
- [x] 82. Eliminate silence false alarms: harvest 820 dense real room silence windows from continuous recording, inject 1,500 random Gaussian noise matrices into training, add `variance < 0.052f` spectral pre-filter in C++, tune VAD thresholds (`backgroundRms` up to 500.0, strict 0.92, moderate 0.75 with 3-hit debounce), and verify 0% false alarms across full 84-second room silence stream with 95% user "Friday" recall <!-- id: 81 -->
- [x] 83. Resolve sound level memorization and temporal blindness: replace global time pooling with 8-step temporal phoneme sequence pooling (`TemporalWakeWordCnn` with 128 sequential features), inject 500 narrowband tones (200-3500 Hz), achieve 0.0000 score on pure tones (was 1.000), 98.8% average confidence on user "Friday", 0% silence false alarms, export C++ engine to `wakeword_model.h`, and compile cleanly via `scripts/compile_pendant.py` <!-- id: 82 -->
- [x] 84. Diagnose continuous speech false alarms: benchmarked JFK speech showing 22/118 (18.6%) false alarms due to linear classifier summing vowel activations and lack of continuous speech negative training <!-- id: 83 -->
- [x] 85. Expand negative dataset with continuous conversational speech: synthesize 500+ multi-word English conversational sentences, phrases, and days of the week across multiple neural voices via `edge-tts`, and slice continuous speech audio <!-- id: 84 -->
- [x] 86. Upgrade architecture to `PhoneticWakeWordNet`: 32 Mel filterbank channels (2x formant resolution), Depthwise-Separable convolutions with folded BatchNorm, 8-step temporal resolution, and a 2-layer non-linear MLP classifier (`Linear -> ReLU -> Linear`) for non-linear phoneme gating <!-- id: 85 -->
- [x] 87. Retrain on RTX 5060 Ti GPU, benchmark on JFK continuous speech (target 0 false alarms) and user "Friday" (target > 98% recall), export zero-dependency C++ engine to `wakeword_model.h`, and compile firmware cleanly <!-- id: 86 -->
- [x] 88. Update `architechture.md`, `context.md`, commit and push to git <!-- id: 87 -->
- [x] 89. Ingest 110s TV & cough ambiance recording (`silence_continuous_20261115_135706.wav`), harvesting dense sliding windows into negative training set <!-- id: 88 -->
- [x] 90. Update `train_pendant_wakeword.py` with multi-stream validation (testing against JFK speech, 84s silence, and 110s TV/cough stream) and retrain PhoneticWakeWordNet on RTX 5060 Ti GPU <!-- id: 89 -->
- [x] 91. Update `test_pendant_model.py` and benchmark model to verify 0 false alarms across TV speech, coughing, and room transients with 100% user "Friday" recall <!-- id: 90 -->
- [x] 92. Export zero-dependency C++ inference engine to `firmware/xiao_friday_pendant/wakeword_model.h` and verify clean Arduino firmware compilation via `scripts/compile_pendant.py` <!-- id: 91 -->
- [x] 93. Update `context.md`, `architechture.md`, commit and push to git <!-- id: 92 -->
- [x] 94. Eliminate train/val data leakage: build strict group-based hold-out split (unseen 46s loud music, unseen TV/cough, unseen JFK tail, unseen TTS voices, unseen user "Friday" utterances) in `train_pendant_wakeword.py` and `test_pendant_model.py` <!-- id: 93 -->
- [x] 95. Upgrade audio pipeline for DC removal & wide dynamic range: strip per-window DC offset in Python + C++ (`wakeword_model.h` & `xiao_friday_pendant.ino`), add SNR-calibrated loud music/noise positive mixing + mixed speech-on-music hard negatives + SpecAugment + label smoothing <!-- id: 94 -->
- [x] 96. Upgrade model to translation-invariant `PhoneticWakeWordNetV2` (32 Mel -> DS-Conv blocks -> Temporal Motif 1D Conv + Global Max/Avg Pool -> MLP) and train on RTX 5060 Ti GPU <!-- id: 95 -->
- [x] 97. Upgrade firmware trigger & VAD logic in `xiao_friday_pendant.ino` (DC-removed AC RMS, multi-frame consecutive confirmation replacing single-hit `0.92` spike trigger, music-resilient VAD baseline) <!-- id: 96 -->
- [x] 98. Benchmark strictly on held-out unseen streams, compile firmware (`compile_pendant.py`), update `context.md` & `architechture.md`, commit and push to git <!-- id: 97 -->
- [x] 99. Inspect V1 hardware bench kit (`XIAO nRF52840 Plus/Sense Plus`, `PL432224 3.87V 1.08Wh` LiPo, 3-pin SPDT switch) and create complete wiring, RF/mic orientation, and cardboard necklace assembly blueprint (`hardware/pendant_v1_blueprint.md`) <!-- id: 98 -->
- [x] 100. Apply low-power & stealth LED firmware optimization (`delay(2)` idle yield + disable continuous connected Blue LED) before tomorrow's all-day college test <!-- id: 99 -->
- [x] 101. Add BLE wearable battery level sensing (`VBAT_ENABLE` / `PIN_VBAT` -> `0x04` GATT telemetry) and display percentage + low-battery indicator on Android Dashboard & Settings <!-- id: 100 -->

## Latency Optimization, Sports Scores, Speak Interrupt & Biometric Screen Lock

- [x] 99. Optimize BLE & Pendant Firmware (`xiao_friday_pendant.ino`, `FridayBleWearableManager.kt`): 7.5ms connection interval + 2M PHY request, 416ms end-of-speech hangover, `0x10` barge-in cooldown clear, stateful `StreamImaAdpcmDecoder` (zero re-decoding / zero per-byte allocs)
- [x] 100. Optimize JNI & STT Pipeline (`friday_jni.cpp`, `WhisperEngine.kt`, `LlamaEngine.kt`, `FridayService.kt`, `SpeechToTextHelper.kt`): dynamic performance+prime core affinity, atomic Whisper/Llama abort callbacks, BLE Whisper pre-warming, PCM DC/silence-trim/peak normalization, `initial_prompt`, `ContactHelper` BLE correction, and `onEarlyCommit` wiring
- [x] 101. Eliminate NLU/Execution IPC Bottlenecks (`InstalledAppsCache.kt`, `PostClassificationValidator.kt`, `AppLauncherTool.kt`, `NluIntentClassifier.kt`): 5-min cached installed-app index, ORT session tuning, tensor lifecycle cleanup
- [x] 102. Implement Live Sports Scores (`SportsScoreTool.kt`, `ToolRegistrar.kt`, `AgentCore.kt`, `PostClassificationValidator.kt`, `MainActivity.kt`): ESPNcricinfo RSS + ESPN soccer JSON APIs, default followed teams (`India`, `Real Madrid`), concise TTS formatter, voice/UI team management
- [x] 103. Implement Speak Interrupt / Barge-In (`FridayService.kt`, `WakeWordDetector.kt`, `xiao_friday_pendant.ino`): `interruptActivePipeline()` with query generation guard + TTS/LLM/Whisper abort, remove BLE wake-word `THINKING`/`SPEAKING` blocker, and enable `SPEAKING`-only phone-mic `WakeWordDetector` with AEC
- [x] 104. Implement Biometric-Friendly Screen Lock (`FridayAccessibilityService.kt`, `AutomationBridge.kt`, `SystemControlsTool.kt`, `QueryResult.kt`, `FridayService.kt`): `GLOBAL_ACTION_LOCK_SCREEN` primary path (refuse `DevicePolicyManager.lockNow()` so biometrics stay enabled) + immediate overlay dismiss
- [x] 105. Add unit tests, compile Android APK (`./gradlew testDebugUnitTest assembleDebug`) and pendant firmware (`scripts/compile_pendant.py`), update `context.md` & `architechture.md`, commit and push to git
- [x] 106. Fix post-task false re-trigger bug: upgraded phone-side `WakeWordDetector.kt` from legacy `wakeword.onnx` (which scored 0.9999 on loud noise/TTS) to native C++ `PhoneticWakeWordNetV2` (`wakeword_model.h` via `friday_jni.cpp`) with 2-frame/3-of-4 confirmation, and gated phone/BLE barge-in arming (`0x10`) strictly to substantial responses (`>= 45` chars or LLM stream)

## UI Revamp, Branding, Theme Studio, Backend Fixes & NLU v2 Upgrade

- [x] 107. Prune dead assets & dependencies (`friday_onnx_models.zip`, `friday_onnx_models/`, `wakeword.onnx`, `speaker_verification.onnx`, `DailyBriefScreen.kt`, `SetupWizard.kt`, `SemanticIntentRouter.kt`, unused `mediapipe` entry in `libs.versions.toml`) and clean `ModelManager.kt`
- [x] 108. Migrate Room DB to v3 (`Entities.kt`, `Dao.kt`, `FridayDatabase.kt`) with `ReminderEntity` (`reminders` table) and `NoteEntity.isPinned` via `MIGRATION_2_3`; refactor `ReminderScheduler.kt` + `ReminderReceiver.kt` (no `startForegroundService` crash, `canScheduleExactAlarms()` guard, natural-time parsing)
- [x] 109. Fix Manifest/Calendar/Notifications/RSS & JNI KV prefix caching (`AndroidManifest.xml`, `CalendarTool.kt`, `NotificationService.kt`, `BriefScheduler.kt`, `BriefWorker.kt`, `ProactiveDigestWorker.kt`, `friday_jni.cpp`)
- [x] 110. Implement branding & reactive Theme Studio (`ic_launcher_foreground.xml`, `ic_launcher_background.xml`, `themes.xml`, `strings.xml`, `ThemeStore.kt`, `FridayTheme.kt`, `ThemeStudioScreen.kt`, `FridayOverlayContent.kt`, `AudioWaveformComposable.kt`)
- [x] 111. Build 3-tab Navigation3 UI (`FridayViewModel.kt`, `FridayBrandComponents.kt`, `HomeDashboardScreen.kt`, `AssistantChatScreen.kt`, `VaultScreen.kt`, `SettingsScreen.kt`, slim `MainActivity.kt`)
- [x] 112. Train 12-layer Joint NLU v2 (`BAAI/bge-small-en-v1.5`, 56 intents, INT8 ONNX) on RTX 5060 Ti (`scripts/train_joint_nlu_v2.py`, `scripts/eval_nlu_benchmark.py`) and export assets
- [x] 113. Upgrade NLU runtime, Routines & AgentCore (`WordpieceTokenizer.kt`, `NluIntentClassifier.kt`, `PostClassificationValidator.kt`, `RoutineManager.kt`, `AgentCore.kt`, `FridayService.kt`)
- [x] 114. Add unit tests, run `testDebugUnitTest assembleDebug`, verify net APK size & all features, update `context.md`, `architechture.md`, `walkthrough.md`, and push to `origin/main`

## Pendant Post-Wake Command Capture & RMS Gate Fix

- [x] 115. Diagnose post-wake premature idle & unexecuted partial commands (`"open whatsapp"` shown on overlay then dropped): chest-mic audio (`RMS ~100` ADC = `0.003f`) failed `FridayService` pre-DC raw gate (`rms < 0.012f || maxPeak < 0.040f`), while XIAO `STATE_RECORDING_VOICE` closed stream after `1.4s` initial silence / `416ms` pause
- [x] 116. Relax XIAO command capture VAD & timing in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino` (2.56s initial grace window, 640ms speech hangover, 6.4s max command window, gentler command VAD multiplier, and clean `0x02`/`0x01` BLE packet ordering)
- [x] 117. Fix `FridayService.kt` & `FridayBleWearableManager.kt` pendant audio gating & race conditions (synchronous `isPendantWakeActive`, DC-removed AC RMS gate calibrated for chest mic, `preprocessPendantAudio` boost up to 12x, partial-transcript fallback protection, wake timeout extension on chunks, and non-destructive `0x02` stream state handling)
- [x] 118. Verify firmware compilation (`python scripts/compile_pendant.py`) and Android unit tests + debug APK (`.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon`)
- [x] 119. Update `context.md` (and `architechture.md` if protocol timings changed), commit, and push to `origin main`

## Wake-Word Threshold Hardening, Web Search Lock & Smart NLU Routing

- [x] 120. Benchmark sliding-window wake-word score distributions across all 179 user `'Friday'` recordings and negative streams (`STRICT_A`: `2 consec >= 0.90 avg >= 0.92` OR `3 consec >= 0.82 cur >= 0.85` preserves `179/179 (100.0%)` true recall)
- [x] 121. Raise wake-word acceptance bar across firmware (`xiao_friday_pendant.ino`, `wakeword_model.h`), phone barge-in (`WakeWordDetector.kt`), and benchmark scripts (`train_pendant_wakeword.py`, `test_pendant_model.py`) with `300.0f` AC peak gate and `110.0f` AC RMS floor
- [x] 122. Lock web search strictly to explicit `\bsearch\b` queries in `PostClassificationValidator.kt` and `AgentCore.kt`, preventing accidental fallback web scraping & gibberish TTS
- [x] 123. Unblock deterministic domain routing in `AgentCore.kt` (execute handlers before LLM/search even on low NLU confidence), rescue all `remind`/`reminder`/`alarm`/`timer`/`volume`/`brightness`/`torch`/`screenshot` phrasings, and avoid `open <app>` / `whatsapp` collisions
- [x] 124. Add routing & validation unit tests, run `test_pendant_model.py`, `compile_pendant.py`, `testDebugUnitTest assembleDebug`, update docs, commit, and push to `origin main`

## Smart NLU v3, Delete/Schedule/YouTube Routing, Continuous Dictation & Latency Fix

- [x] 125. Fix Main-Thread `CountDownLatch` deadlock & latency in `FridayService.kt` (`Dispatchers.Default` query execution), `AutomationBridge.kt` (direct main-thread fast path), `ScreenshotTool.kt` (non-blocking `delay`, `<350ms` turnaround), `MediaControlTool.kt` (instant `search_youtube` without 5s scrape), and `xiao_friday_pendant.ino` (`416ms` end-of-speech hangover)
- [x] 126. Implement delete commands for notes & reminders (`Dao.kt`, `NotesTool.kt`, `ReminderScheduler.kt`, `AgentCore.kt`), `schedule` calendar phrasing (`CalendarTool.kt`, `AgentCore.kt`), and `search ... on youtube` routing (`EntityExtractor.kt`, `PostClassificationValidator.kt`, `MediaControlTool.kt`)
- [x] 127. Implement hands-free Continuous Listen / Dictation Mode (`"Friday, listen"` / `"listen to this"` -> `0x11`/`0x12`/`STATE_CONTINUOUS_LISTEN` continuous ADPCM streaming -> incremental Whisper chunking -> saves full transcript to Notes on `"Friday, stop"` or UI stop) across `xiao_friday_pendant.ino`, `FridayBleWearableManager.kt`, and `FridayService.kt`
- [x] 128. Audit & upgrade `scripts/train_joint_nlu_v2.py` and `scripts/manual_commands_dataset.json` (59 intents adding `reminder_delete`, `dictation_start`, `dictation_stop`; rich reminder/schedule/YouTube/delete/unknown data), retrain `JointTransformerNluV2` on RTX 5060 Ti GPU, export INT8 `joint_nlu_model.onnx`, update `labels.txt` & `NluIntentClassifier.kt`
- [x] 129. Add unit tests for new routing rules, run `eval_nlu_benchmark.py`, `compile_pendant.py`, `testDebugUnitTest assembleDebug`, update `context.md` & `architechture.md`, commit, and push to `origin main`

## Continuous Dictation Full Audio Overhaul & Battery Level Telemetry Stabilization

- [x] 130. Stabilize wearable battery level sensing & telemetry in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino`:
  - 10ms RC settling time for high-impedance (2.02M) `VBAT_ENABLE` divider, 2 warmup discards, 16-sample trimmed median
  - Persistent Exponential Moving Average (EMA) on `cachedBatteryMv` (`alpha = 0.15`)
  - Calibrated 11-point piecewise LiPo lookup matching 3.7V/3.87V discharge
  - Monotonic/rate clamping (max ±1% per 30s interval unless charging) to prevent jumping between 33% and 40s
- [x] 131. Overhaul `STATE_CONTINUOUS_LISTEN` in `firmware/xiao_friday_pendant/xiao_friday_pendant.ino`:
  - Uncap BLE notification draining while `commandCharacteristic.notify()` succeeds (eliminates `batchLimit = 6` buffer overwrite)
  - Prevent premature termination from conversational phoneme matches: continuous listen streams all audio without interruption until phone sends `0x12` stop
  - Multi-retry `0x03` end packet delivery
- [x] 132. Upgrade Whisper JNI & Engine (`friday_jni.cpp`, `WhisperEngine.kt`):
  - Add `isLongForm` boolean flag to `transcribeWhisper`
  - Remove 48-token cap (`max_tokens = 0`) and allow multi-segment decoding (`single_segment = false`) when `isLongForm = true`
- [x] 133. Overhaul BLE audio accumulation & phone battery stabilization in `FridayBleWearableManager.kt`:
  - Preserve and continuously accumulate ALL decoded float PCM samples in `continuousAudioAccumulator` without clearing every 4.5s
  - Phone-side battery hysteresis/stabilizer for rock-solid single percentage across Dashboard and Settings
  - Provide `finalizeContinuousDictationAudio(): FloatArray`
- [x] 134. Overhaul `FridayService.kt` Continuous Dictation:
  - Eliminate lossy 4.5s real-time Whisper chunking
  - In `finalizeContinuousDictation()`, retrieve complete session audio, transcribe in full via long-form Whisper pass, and save complete interview text into `NoteEntity`
  - Speak confirmation with total word count
- [x] 135. Enhance Overlay UI in `FridayOverlayContent.kt`:
  - Add visual "Stop & Save Note" button in `FridayOverlayContent.kt` during continuous dictation
- [x] 136. Verify firmware compilation (`python scripts/compile_pendant.py`) and Android unit tests + APK (`.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon`)
- [x] 137. Update `context.md`, `architechture.md`, commit, and push to `origin main`

## Dictation Race Fix, Two-Stage Hybrid Wake Verification & Digest Dedup

- [x] 138. Fix dictation `"No speech was captured"` race in `FridayBleWearableManager.kt` & `FridayService.kt` (`finalizeAudioStream(dispatchCallback = false)` so `onWearableAudioCommandReceived` no longer fires `abortTranscription()` on running dictation; fixed `cleanAndValidateTranscript` rejecting `"You..."` sentences; lowered quiet chest-mic peak floor)
- [x] 139. Reverted Two-Stage Hybrid Wake-Word Verification (`xiao_friday_pendant.ino`, `FridayService.kt`, `architechture.md`) per user feedback to restore immediate wake-word recognition
- [x] 140. Fix repeating OpenAI news in `ProactiveDigestWorker.kt`: track notified article URLs (`notified_news_urls`), enforce 48h freshness window, and mark surfaced articles `"notified"` in Room DB
- [x] 141. Fix silent BLE `0x11` control byte drop causing `"No speech was captured"` in `FridayBleWearableManager.kt` (`WRITE_TYPE_NO_RESPONSE` -> `WRITE_TYPE_DEFAULT` matching `CHR_PROPS_WRITE`), added `CHR_PROPS_WRITE_WO_RESP` in `xiao_friday_pendant.ino`, and restored phone-mic restart fallback in `resumeContinuousDictationOnPendant()`
- [x] 142. Verify firmware (`compile_pendant.py`) & Android (`testDebugUnitTest assembleDebug`), update docs, commit & push
- [x] 143. Fix missing Nearby Devices / Bluetooth runtime permission prompt (`AndroidManifest.xml` `neverForLocation` flag + `maxSdkVersion="30"` on legacy BT, `FridayViewModel.kt` `hasBluetooth` + `onBluetoothPermissionsUpdated`, `SettingsScreen.kt` `"Nearby Devices (Bluetooth)"` row + toggle/rescan launcher, `MainActivity.kt` startup request)

## Real-World Wake-Word False-Positive Stress Test & Hardening Retrain

- [x] 144. Build real-world false-positive stress test (`scripts/test_realworld_false_positives.py`) across 19 unseen categories (`120.9 min`: DEMAND chatter/crowds/chaos, MUSAN noise, ESC-50, GTZAN music, LibriSpeech speech, multi-speaker babble, speech-on-music) and confirm hypothesis (**14** un-gated / **16** firmware-sim false triggers)
- [x] 145. Collect `1,902` strictly disjoint real-world negative clips (`scripts/collect_realworld_negatives.py` -> `rw_chatter_*`, `rw_chaos_*`, `rw_music_*`, `rw_speech_*`) into `dataset/pendant_wakeword/negative/` with zero eval overlap
- [x] 146. Update `scripts/train_pendant_wakeword.py` (preserve `#ifdef ARDUINO`/`300.0f`/`0.85f` in `wakeword_model.h`, positive SNR mixing over chatter/chaos/music, `5,500` babble/music-speech mixes, Pass 2 hard-negative mining) and retrain `PhoneticWakeWordNetV2` on RTX 5060 Ti GPU
- [x] 147. Re-benchmark (`14 -> 2` un-gated, `16 -> 3` sim triggers across `120.9 min`; `179/179` user recall), verify `compile_pendant.py` (`0` errors) and `./gradlew testDebugUnitTest assembleDebug` (`BUILD SUCCESSFUL`), update `context.md`/`tasks.md`, commit & push

## Continuous Dictation ("Friday, listen" / "Friday, stop") Fix & Live ADB Verification

- [x] 148. Fix `friday_jni.cpp` long-form Whisper params (`no_context = true`, `no_timestamps = true`, `temperature_inc = 0.2f`, `max_tokens = 256`) to stop `". . . . Bye!"` dot-repetition hallucinations
- [x] 149. Guard `dictation_start` & `dictation_stop` in `PostClassificationValidator.kt` so bare `"Friday."` never falsely triggers continuous dictation
- [x] 150. Fix `FridayService.kt`, `WakeWordDetector.kt`, `DictationAudioProcessor.kt`, and `FridayBleWearableManager.kt` dictation bugs: sequential GATT write queue (`onCharacteristicWrite`), `beginManualDictationStop()` preserving buffered audio across `0x03`, `try/finally` `isFinalizingDictation` guard, VAD-based utterance segmentation, live overlay previews, and phone-side `PhoneticWakeWordNetV2` + Whisper `"Friday, stop"` detection on the incoming BLE audio stream
- [x] 151. Fix `FridayService.kt` phone-mic continuous dictation auto-restart on `SpeechToTextHelper` silence/no-match errors and add unit tests in `RoutineAndReminderTest.kt`
- [x] 152. Run `./gradlew testDebugUnitTest assembleDebug`, install APK onto connected Galaxy S24 via `adb install -r`, verify `"Friday, listen"` + `"Friday, stop"` live via `adb logcat` (`71` words transcribed & saved cleanly), update `context.md` & `tasks.md`, commit and push to `origin/main`
- [x] 153. Silence unmatched voice command fallback (`shouldDismissOverlay = true` in `AgentCore.kt`) so false-positive triggers quietly dismiss without speaking `"I couldn't match a device command..."`

## Payment Mode Quick Settings Tile & `WRITE_SECURE_SETTINGS` Manager

- [x] 154. Declare `WRITE_SECURE_SETTINGS`, register `PaymentModeTileService` and `PaymentModeRestoreReceiver` in `AndroidManifest.xml`, and add `ic_qs_payment_mode.xml` vector icon
- [x] 155. Implement `PaymentModeManager.kt` (snapshots & clears `ENABLED_ACCESSIBILITY_SERVICES`, `ACCESSIBILITY_ENABLED`, and `DEVELOPMENT_SETTINGS_ENABLED`, then auto-restores after 60s via `AlarmManager` + `Handler` backup)
- [x] 156. Implement `PaymentModeTileService.kt` (Quick Settings Tile with active/inactive state, live countdown subtitle, and instant tap-to-restore) and `PaymentModeRestoreReceiver.kt`
- [x] 157. Add `hasWriteSecureSettings`, Payment Mode status, ADB command copy helper, and toggle button to `FridayViewModel.kt` and `SettingsScreen.kt`
- [x] 158. Add unit tests, verify `./gradlew testDebugUnitTest assembleDebug --no-daemon`, update `context.md` & `architechture.md`, commit and push to `origin/main`

## Option B False-Positive Collection, Whisper Accuracy Upgrade & 3-Min Payment Automation

- [x] 159. Expand Payment Mode (`PaymentModeManager.kt`, `PaymentModeTileService.kt`, `FridayAccessibilityService.kt`, `FridayViewModel.kt`, `SettingsScreen.kt`): 3-minute (`180_000L`) auto-restore fallback, automatic foreground banking/UPI app detection (`20` apps, `10s` debounce), `disableSelf()` fallback without ADB grant, and live ADB grant on `RZCX521P60R`
- [x] 160. Implement Option B College False-Positive Data Collection (`FalsePositiveCollector.kt`, `WakeWordDetector.kt`, `FridayBleWearableManager.kt`, `FridayService.kt`, `SettingsScreen.kt`): continuous `0x11` BLE audio stream (bypassing in-memory dictation accumulator + auto-resuming on reconnect), silent `PhoneticWakeWordNetV2` detection writing `fp_trigger_*.wav` (2.0s) and `bg_*.wav` (15s) to `files/false_positives`, plus UI counters/clear controls
- [x] 161. Add `scripts/ingest_false_positives.py` to pull & slice captured `fp_trigger_*.wav` and `bg_*.wav` files into `dataset/pendant_wakeword/negative/` and `dataset/raw_recordings/`
- [x] 162. Upgrade Whisper STT (`app/build.gradle.kts`, `ModelManager.kt`, `DictationAudioProcessor.kt`, `FridayService.kt`, `FridayViewModel.kt`, `SettingsScreen.kt`, `xiao_friday_pendant.ino`): switch bundled model to `ggml-base.en-q5_1.bin` (~57 MB), add optional downloadable `ggml-small.en-q5_1.bin` (~182 MB) tier selector, RMS loudness normalization + tanh soft limiter (`preprocessAudio`), optional phone-mic-after-wake toggle, and pendant firmware 240ms pre-roll (`3840` samples) + `36`-frame (576ms) hangover
- [x] 163. Verify `py -3.14 scripts\compile_pendant.py`, `py -3.14 scripts\ingest_false_positives.py --help`, `.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon` (20/20 unit tests passing), ADB install + `pm grant com.friday.assistant android.permission.WRITE_SECURE_SETTINGS`, docs, walkthrough, commit & push
- [x] 164. Pull Dec 04 college run (`72` `bg_*.wav` clips + `2` `fp_trigger_*.wav` clips), diagnose `0x11` reconnect race in logs (`characteristicsReady` vs `connectionState`), add `characteristicsReady` gate + `2.5s` `0x11` ack retry in `FridayBleWearableManager.kt` / `DataCollectionCoordinator.kt`, ingest `222` slices + `72` college recordings into `train_pendant_wakeword.py`, retrain `wakeword_model.h`, verify `compile_pendant.py` & `test_pendant_model.py` (`179/179` recall), rebuild & install APK on `RZCX521P60R`, commit & push
- [x] 165. Diagnose live `"Friday"` non-trigger regression (`6` midnight `00:35` test `"Friday"` slices had poisoned `negative/`), remove `fp_college_fp_trigger_20261204_0035*`, guard `resetStreamTimeout()` with `!dataCollectionMode` in `FridayBleWearableManager.kt`, retrain cleanly (`179/179 Mean=0.9707`, live tonight `0.9468`), rebuild & install APK on `RZCX521P60R`, commit & push
- [x] 166. Rebalance Dec 04 college dataset in `train_pendant_wakeword.py` (cap ambient slices at `400` 1x, add `4` Dec-04 cardboard-box positive `"Friday"` slices from `23:37` / `23:46:44`), verify `RW_FA@0.65 = 0/905` and **14 consecutive `0.94–0.97` hits** on unseen live `23:46:59`, `183/183` recall, rebuild & install APK on `RZCX521P60R`, commit & push
- [x] 167. Pull Dec 05 run (`1,441` `bg_*.wav` = `6.00h` + `73` `fp_trigger_*.wav`), run `faster-whisper` blindspot audit (`0` `"Friday"` mentions, `12.17/hr`), separate into `dataset/college_capture_dec05/` & `dataset/dec05_processed/` (`59` train / `14` holdout triggers; `1,150` train / `289` holdout ambient), archive external HuggingFace `rw_*` & purge Dec-04 slices, retrain `PhoneticWakeWordNetV2` (`holdout_fp`: `5->1` triggers, `holdout_bg` `1.2h`: `11->4` triggers, `179/179` recall), rebuild/install APK on `RZCX521P60R`, update docs, commit & push
- [x] 168. Add GPU-vectorized exhaustive `80ms` Pass 2 hard-negative miner (`extract_log_mel_batch_gpu` scanning all `181,662` active `80ms` college windows across `4.8h` `train_bg` + `59` `train_fp`), retrain (`holdout_bg` `1.20h`: `48 -> 4` single frames / `11 -> 1` confirmed trigger `-91%` = `0.8/hr`; `holdout_fp`: `12 -> 1` frame; `179/179` recall), rebuild/install APK on `RZCX521P60R`, commit & push
- [x] 169. Pull `9` Dec 07 `fp_trigger_*.wav` clips (`dataset/college_capture_dec07/`, zero ambient clips) into `dataset/dec07_processed/train_fp/` (`27` slices), verify `0` `"Friday"` mentions via `faster-whisper`, retrain (`holdout_fp`: **`0/14`** triggers, `holdout_bg` `1.20h`: **`3` single / `1` trigger**, Dec 07: **`0/9`**, `UserNeg`: **`0/13` `Max=0.4657`**, `179/179` recall), rebuild/install APK on `RZCX521P60R`, commit & push
