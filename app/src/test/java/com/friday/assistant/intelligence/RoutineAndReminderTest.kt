package com.friday.assistant.intelligence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineAndReminderTest {

    @Test
    fun `parseRoutineCommand extracts multi-step goodnight macro`() {
        val parsed = RoutineManager.parseRoutineCommand(
            "create routine goodnight that turns off wifi, turns on dnd and locks phone"
        )
        assertNotNull(parsed)
        assertEquals("goodnight", parsed!!.triggerPhrase)
        assertEquals(listOf("turn off wifi", "turn on dnd", "lock phone"), parsed.steps)
    }

    @Test
    fun `parseRoutineCommand supports when i say syntax`() {
        val parsed = RoutineManager.parseRoutineCommand(
            "when i say heading out turn off wifi and play music"
        )
        assertNotNull(parsed)
        assertEquals("heading out", parsed!!.triggerPhrase)
        assertEquals(listOf("turn off wifi", "play music"), parsed.steps)
    }

    @Test
    fun `parseNaturalDateTime handles relative words and half hour`() {
        val now = 1_700_000_000_000L
        val halfHour = ReminderScheduler.parseNaturalDateTime("remind me in half an hour", now)
        assertEquals(now + 30L * 60_000L, halfHour)

        val twoHours = ReminderScheduler.parseNaturalDateTime("in two hours", now)
        assertEquals(now + 2L * 3600_000L, twoHours)

        val aMinute = ReminderScheduler.parseNaturalDateTime("in a minute", now)
        assertEquals(now + 60_000L, aMinute)

        val dotTime = ReminderScheduler.parseNaturalDateTime("tomorrow at 5.30 pm", now)
        assertTrue(dotTime != null && dotTime > now)
    }

    @Test
    fun `reminder keywords rescue misclassified or low-confidence intents`() {
        val addRem = PostClassificationValidator.validateRules(
            intent = "search_google",
            confidence = 0.41f,
            preprocessed = InputPreprocessor.preprocess("add a reminder to buy milk")
        )
        assertEquals("set_reminder", addRem.intent)
        assertEquals(false, addRem.routeToLlm)

        val searchRem = PostClassificationValidator.validateRules(
            intent = "web_search",
            confidence = 0.80f,
            preprocessed = InputPreprocessor.preprocess("remind me to search for flights tomorrow")
        )
        assertEquals("set_reminder", searchRem.intent)
        assertEquals(false, searchRem.routeToLlm)

        val listRem = PostClassificationValidator.validateRules(
            intent = "unknown",
            confidence = 0.20f,
            preprocessed = InputPreprocessor.preprocess("what reminders do i have")
        )
        assertEquals("reminder_list", listRem.intent)
        assertEquals(false, listRem.routeToLlm)
    }

    @Test
    fun `web search is strictly locked to explicit search keyword`() {
        val nonSearch = PostClassificationValidator.validateRules(
            intent = "search_google",
            confidence = 0.91f,
            preprocessed = InputPreprocessor.preprocess("who is the president of france")
        )
        assertEquals("unknown", nonSearch.intent)
        assertEquals(true, nonSearch.routeToLlm)

        val googleOnly = PostClassificationValidator.validateRules(
            intent = "web_search",
            confidence = 0.85f,
            preprocessed = InputPreprocessor.preprocess("google weather today")
        )
        assertEquals("unknown", googleOnly.intent)

        val explicitSearch = PostClassificationValidator.validateRules(
            intent = "unknown",
            confidence = 0.30f,
            preprocessed = InputPreprocessor.preprocess("search for quantum computing")
        )
        assertEquals("search_google", explicitSearch.intent)
        assertEquals(false, explicitSearch.routeToLlm)
    }

    @Test
    fun `command rescues fix volume alarm and screenshot misclassifications`() {
        val vol = PostClassificationValidator.validateRules(
            intent = "pause_media",
            confidence = 0.59f,
            preprocessed = InputPreprocessor.preprocess("turn down the music")
        )
        assertEquals("volume_down", vol.intent)

        val alarm = PostClassificationValidator.validateRules(
            intent = "calendar_add",
            confidence = 0.46f,
            preprocessed = InputPreprocessor.preprocess("set alarm called workout at 5 am")
        )
        assertEquals("set_alarm", alarm.intent)

        val snap = PostClassificationValidator.validateRules(
            intent = "open_camera",
            confidence = 0.43f,
            preprocessed = InputPreprocessor.preprocess("take a snap of the screen")
        )
        assertEquals("take_screenshot", snap.intent)
    }

    @Test
    fun `delete schedule youtube and dictation commands route deterministically`() {
        val remDel = PostClassificationValidator.validateRules(
            intent = "search_google",
            confidence = 0.85f,
            preprocessed = InputPreprocessor.preprocess("friday delete all reminders")
        )
        assertEquals("reminder_delete", remDel.intent)
        assertEquals(false, remDel.routeToLlm)

        val noteDel = PostClassificationValidator.validateRules(
            intent = "notes_create",
            confidence = 0.50f,
            preprocessed = InputPreprocessor.preprocess("delete note 3")
        )
        assertEquals("notes_delete", noteDel.intent)
        assertEquals(false, noteDel.routeToLlm)

        val schedAdd = PostClassificationValidator.validateRules(
            intent = "unknown",
            confidence = 0.25f,
            preprocessed = InputPreprocessor.preprocess("add cooking to my schedule today")
        )
        assertEquals("calendar_add", schedAdd.intent)
        assertEquals(false, schedAdd.routeToLlm)

        val schedList = PostClassificationValidator.validateRules(
            intent = "unknown",
            confidence = 0.30f,
            preprocessed = InputPreprocessor.preprocess("whats on my schedule today")
        )
        assertEquals("calendar_list", schedList.intent)
        assertEquals(false, schedList.routeToLlm)

        val ytSearch = PostClassificationValidator.validateRules(
            intent = "search_google",
            confidence = 0.89f,
            preprocessed = InputPreprocessor.preprocess("search how to bake a cake on youtube")
        )
        assertEquals("play_youtube", ytSearch.intent)
        assertEquals(false, ytSearch.routeToLlm)

        val ytPair = EntityExtractor.extractMediaQuery("search how to bake a cake on youtube")
        assertEquals("how to bake a cake", ytPair.first)
        assertEquals("youtube", ytPair.second)

        val listen = PostClassificationValidator.validateRules(
            intent = "unknown",
            confidence = 0.20f,
            preprocessed = InputPreprocessor.preprocess("listen to this")
        )
        assertEquals("dictation_start", listen.intent)
        assertEquals(false, listen.routeToLlm)

        val listenWithPunct = PostClassificationValidator.validateRules(
            intent = "unknown",
            confidence = 0.20f,
            preprocessed = InputPreprocessor.preprocess("Friday, listen.")
        )
        assertEquals("dictation_start", listenWithPunct.intent)
        assertEquals(false, listenWithPunct.routeToLlm)

        val bareFriday = PostClassificationValidator.validateRules(
            intent = "dictation_start",
            confidence = 0.80f,
            preprocessed = InputPreprocessor.preprocess("Friday.")
        )
        assertEquals("unknown", bareFriday.intent)
        assertEquals(true, bareFriday.routeToLlm)
    }

    @Test
    fun `dictation audio segmentation and stop command cleanup work cleanly`() {
        // 10s buffer: silence (0..3s), utterance 1 (3..5s), silence (5..7.5s), utterance 2 (7.5..9s), silence (9..10s)
        val audio = FloatArray(160_000)
        for (i in 48_000 until 80_000) {
            audio[i] = kotlin.math.sin(i * 0.1f) * 0.05f
        }
        for (i in 120_000 until 144_000) {
            audio[i] = kotlin.math.sin(i * 0.13f) * 0.04f
        }

        val utterances = com.friday.assistant.audio.DictationAudioProcessor.segmentSpeechUtterances(audio)
        assertEquals(2, utterances.size)

        assertEquals("Testing.", com.friday.assistant.audio.DictationAudioProcessor.cleanDictationSegment(". Testing. ."))
        assertEquals("", com.friday.assistant.audio.DictationAudioProcessor.cleanDictationSegment(". . . . . Bye!"))
        assertEquals(true, com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand("Friday, stop."))
        assertEquals(true, com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand("please stop listening"))
        assertEquals(false, com.friday.assistant.audio.DictationAudioProcessor.isDictationStopCommand("on Friday we meet"))
        assertEquals(
            "Testing one two three.",
            com.friday.assistant.audio.DictationAudioProcessor.stripTrailingDictationStop("Testing one two three. Friday, stop.")
        )
    }

    @Test
    fun `payment mode restores saved accessibility services or defaults to Friday service`() {
        val fridayComponent = com.friday.assistant.core.AccessibilityHelper.SERVICE_ID
        assertEquals(
            fridayComponent,
            com.friday.assistant.core.PaymentModeManager.resolveServicesToRestore(null, fridayComponent)
        )
        assertEquals(
            fridayComponent,
            com.friday.assistant.core.PaymentModeManager.resolveServicesToRestore("   ", fridayComponent)
        )
        val combined = "$fridayComponent:com.example/com.example.OtherService"
        assertEquals(
            combined,
            com.friday.assistant.core.PaymentModeManager.resolveServicesToRestore(combined, fridayComponent)
        )
        assertEquals(
            180_000L,
            com.friday.assistant.core.PaymentModeManager.DEFAULT_RESTORE_DELAY_MS
        )
        assertEquals(
            true,
            com.friday.assistant.core.PaymentModeManager.isBankingPackage("com.google.android.apps.nbu.paisa.user")
        )
        assertEquals(
            true,
            com.friday.assistant.core.PaymentModeManager.isBankingPackage("com.phonepe.app")
        )
        assertEquals(
            false,
            com.friday.assistant.core.PaymentModeManager.isBankingPackage("com.spotify.music")
        )
    }

    @Test
    fun `false positive collector writes valid 16kHz mono PCM WAV header`() {
        val header = com.friday.assistant.audio.FalsePositiveCollector.buildWavHeader(pcmDataBytes = 64000)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(header.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals("fmt ", String(header.copyOfRange(12, 16), Charsets.US_ASCII))
        assertEquals("data", String(header.copyOfRange(36, 40), Charsets.US_ASCII))

        val pcmBytes = com.friday.assistant.audio.FalsePositiveCollector.floatSamplesToPcm16Bytes(
            floatArrayOf(0f, 0.5f, -0.5f, 1.5f)
        )
        assertEquals(8, pcmBytes.size)
    }

    @Test
    fun `dictation audio preprocessAudio removes DC bias, trims silence, and boosts quiet speech`() {
        val samples = FloatArray(48_000) { 0.25f } // DC bias +0.25
        for (i in 16_000 until 32_000) {
            samples[i] = 0.25f + kotlin.math.sin(i * 0.1f) * 0.015f
        }
        val out = com.friday.assistant.audio.DictationAudioProcessor.preprocessAudio(samples)
        // Should be trimmed from 48,000 down to ~24,000 (16,000 speech + 2 * 4000 pad)
        assertTrue(out.size in 22_000..26_000)
        var sumSq = 0.0
        for (s in out) {
            assertTrue(kotlin.math.abs(s) <= 1.0f)
            sumSq += s * s
        }
        val outRms = kotlin.math.sqrt(sumSq / out.size)
        // Quiet 0.015f sine wave is boosted significantly toward target RMS (0.09f)
        assertTrue(outRms > 0.05)
    }
}
