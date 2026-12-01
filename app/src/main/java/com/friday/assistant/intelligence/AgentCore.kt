package com.friday.assistant.intelligence

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import com.friday.assistant.core.FridayApplication
import com.friday.assistant.core.native.LlamaEngine
import com.friday.assistant.intelligence.nlu.JointNluResult
import com.friday.assistant.intelligence.nlu.NluIntentClassifier
import com.friday.assistant.tools.ToolRegistry
import com.friday.assistant.ui.FridayService
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

class AgentCore(
    private val context: Context,
    private val memoryManager: MemoryManager
) {
    companion object {
        private const val TAG = "AgentCore"
        private const val MAX_TOOL_LOOPS = 4

        // Pre-compiled regex patterns
        private val CALL_STRIP_REGEX = Regex("(?i)(call|phone|dial|ring)\\s+")
        private val CLIPBOARD_WRITE_REGEX = Regex("(?i)(?:copy|write)\\s+(.+)\\s+(?:to clipboard|to the clipboard)")
        private val PCT_REGEX = Regex("(\\d+)\\s*(?:%|percent)")
        private val VOL_NUM_REGEX = Regex("volume\\s+(?:to\\s+)?(\\d+)")
        private val BRIGHT_NUM_REGEX = Regex("brightness\\s+(?:to\\s+)?(\\d+)")
        private val TORCH_DIGIT_REGEX = Regex("\\d+")
        private val TORCH_NUM_REGEX = Regex("(\\d+)")
        private val NOTIFY_LIST_REGEX = Regex("(?:check|list|show|any|get)\\s+(?:my\\s+)?(?:messages|notifications|mail)")
        private val NOTIFY_REPLY_REGEX = Regex("(?i)reply\\s+to\\s+(.+?)\\s+(?:saying|with)?\\s*(.+)")
        private val REDDIT_REGEX = Regex("(?i)(?:search|look up)?(.+?)(?: on reddit| reddit)")
        private val GOOGLE_STRIP_REGEX = Regex("(?i)^(google|search google for|search for|search)\\s+")
        private val MUSIC_PLAY_REGEX = Regex("play\\s+(.+)")
        private val MUSIC_LISTEN_REGEX = Regex("listen\\s+to\\s+(.+)")
        private val NAV_NAVIGATE_REGEX = Regex("navigate\\s+to\\s+(.+)")
        private val NAV_DIRECTIONS_REGEX = Regex("directions\\s+to\\s+(.+)")
        private val ALARM_FOR_REGEX = Regex("alarm\\s+for")
        private val ALARM_WAKE_REGEX = Regex("wake\\s+me\\s+up\\s+at")
        private val ALARM_LABEL_REGEX = Regex("called\\s+([a-zA-Z0-9 ]+)")
        private val ALARM_TIME_REGEX = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?")
        private val TIMER_FOR_REGEX = Regex("timer\\s+for")
        private val TIMER_COUNTDOWN_REGEX = Regex("countdown\\s+for")
        private val TIMER_LABEL_REGEX = Regex("(?:named|called|label)\\s+([a-zA-Z0-9 ]+)")
        private val TIMER_DURATION_REGEX = Regex("(\\d+)\\s*(month|week|day|hour|hr|minute|min|second|sec)s?", RegexOption.IGNORE_CASE)
        private val NOTES_ID_REGEX = Regex("(\\d+)")
        private val NOTES_STRIP_REGEX = Regex("(?i)(note|jot|write|save|store|remember)\\s+(that\\s+)?")
        private val NOTES_REMIND_REGEX = Regex("(?i)(?:remind me)\\s+(?:to\\s+)?(.+)")
        private val NOTES_PLAIN_REGEX = Regex("(?i)note:\\s*(.+)")
        private val TOOL_CALL_REGEX = Regex("\"tool\"\\s*:\\s*\"([^\"]+)\"")
        private val TOOL_ARG_REGEX = Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]+)\"")
        private val EMOJI_REGEX = Regex("[\\p{So}\\p{Cn}]")
        private val WHATSAPP_PATTERNS = listOf(
            Regex("(?i)(?:send a message to|send message to|message|text)\\s+(.+?)\\s+on\\s+whatsapp\\s+(?:saying|text|message)?\\s*(.+)"),
            Regex("(?i)(?:send a message to|send message to|message|text)\\s+(.+?)\\s+(?:saying|text|message)?\\s*(.+)\\s+on\\s+whatsapp"),
            Regex("(?i)(?:send a message to|send message to|message|text)\\s+(.+?)\\s+(?:saying|that|with|message)\\s*(.+)"),
            Regex("(?i)whatsapp\\s+(.+?)\\s+(?:saying|text|message)?\\s*(.+)"),
            Regex("(?i)(?:send a message to|send message to|message|text)\\s+(.+)")
        )
        private val EMAIL_PATTERNS = listOf(
            Regex("(?i)(?:send email|send mail|email|mail)\\s+to\\s+(.+?)\\s+subject\\s+(.+?)\\s+body\\s+(.+)"),
            Regex("(?i)(?:send email|send mail|email|mail)\\s+to\\s+(.+?)\\s+(?:saying|message)?\\s*(.+)")
        )
        private val NAV_PATTERNS = listOf(
            Regex("(?i)navigate\\s+to\\s+(.+)"),
            Regex("(?i)directions\\s+to\\s+(.+)"),
            Regex("(?i)go\\s+to\\s+(.+)"),
            Regex("(?i)routes\\s+to\\s+(.+)")
        )
    }

    private val llamaEngine = FridayApplication.llamaEngine
    private val promptBuilder = PromptBuilder(memoryManager)
    private val nluClassifier = NluIntentClassifier(context)
    private val modelManager = com.friday.assistant.core.ModelManager(context)

    // Flow to emit streaming output/status events for the UI overlay to show in real time
    private val _agentStatusFlow = MutableSharedFlow<String>(extraBufferCapacity = 10)
    val agentStatusFlow: SharedFlow<String> = _agentStatusFlow.asSharedFlow()

    suspend fun processQuery(
        userInput: String,
        routineDepth: Int = 0,
        onToken: (String) -> Unit = {}
    ): QueryResult {
        com.friday.assistant.core.FridayLogger.i(TAG, "AgentCore processing query: '$userInput'")

        // 0. Resolve anaphoric follow-ups ("turn it off" after "turn on torch")
        val resolvedInput = DialogueStateTracker.resolveFollowUp(userInput)
        if (resolvedInput != userInput) {
            com.friday.assistant.core.FridayLogger.i(TAG, "Follow-up resolved: '$userInput' -> '$resolvedInput'")
        }

        // 1. Run Input Preprocessor
        val preprocessed = InputPreprocessor.preprocess(resolvedInput)
        val cleanQuery = preprocessed.cleanedText.trim().lowercase()

        // 1b. Check User Voice Routines first (when not already inside a routine execution)
        if (routineDepth == 0) {
            handleRoutines(cleanQuery, preprocessed.originalText)?.let { return it }
        }

        // 2. Core Intent Classification & Neural Slot Extraction (Joint NLU v2)
        val nluResult = withContext(Dispatchers.Default) {
            if (nluClassifier.isModelLoaded()) {
                nluClassifier.classifyJoint(preprocessed.cleanedText)
            } else {
                JointNluResult("unknown", 0f, emptyMap())
            }
        }

        val nluIntent = nluResult.intent
        val nluConfidence = nluResult.confidence
        val nluSlots = nluResult.slots

        // 3. Post-Classification Validation
        val validation = PostClassificationValidator.validate(context, nluIntent, nluConfidence, preprocessed)
        val matchedIntent = validation.intent
        val confidence = validation.confidence
        val routeToLlm = validation.routeToLlm

        com.friday.assistant.core.FridayLogger.i(
            TAG,
            "Joint NLU result: matchedIntent=$matchedIntent, confidence=$confidence, slots=$nluSlots, routeToLlm=$routeToLlm"
        )

        // 4. Always evaluate deterministic/validated command handlers FIRST, even when NLU confidence is borderline.
        //    Individual handlers gate pure-NLU matches on confidence while letting explicit keyword commands succeed.
        //    Web search is strictly locked to explicit queries containing the word 'search'.
        if (matchedIntent == "dictation_start" ||
            Regex("\\b(listen to this|start listening|start dictation|dictate this|transcribe this|take dictation)\\b").containsMatchIn(cleanQuery) ||
            Regex("^(?:friday[,\\s]+)?listen(?:\\s+please)?[.!?]*$").matches(cleanQuery)
        ) {
            return QueryResult("Listening continuously...", isFastTool = false, shouldStartDictation = true)
        }
        val hasExplicitSearchKeyword = Regex("\\bsearch\\b").containsMatchIn(cleanQuery)
        val isSportsQuery = matchedIntent == "sports_score" || isSportsScoreQuery(cleanQuery)
        if (isSportsQuery) {
            handleSportsScores(preprocessed.originalText)?.let { return it }
        }
        handleBriefingAndAlarms(cleanQuery, matchedIntent, preprocessed, nluSlots, confidence)?.let { return it }
        handleMessagingAndCalls(cleanQuery, matchedIntent, preprocessed, nluSlots)?.let { return it }
        handleSystemControls(cleanQuery, matchedIntent, preprocessed, nluSlots, confidence)?.let { return it }
        handleMedia(cleanQuery, matchedIntent, preprocessed, nluSlots)?.let { return it }
        handleNotesAndPreferences(cleanQuery, matchedIntent, preprocessed, nluSlots, confidence)?.let { return it }
        handleAppsAndNavigation(cleanQuery, matchedIntent, preprocessed, nluSlots, confidence)?.let { return it }

        // 5. Fallback: LLM Chat Brain (Free of Tool Calling Loop)
        val sharedPrefs = context.getSharedPreferences("friday_model_prefs", Context.MODE_PRIVATE)
        val useLlm = sharedPrefs.getBoolean("use_llm", true)

        if (useLlm && modelManager.isLlmLoaded()) {
            val path = modelManager.getLlmModelPath()
            var loadedOk = llamaEngine.isModelLoaded() && llamaEngine.getLoadedModelPath() == path
            if (!loadedOk) {
                _agentStatusFlow.emit("Loading brain...")
                com.friday.assistant.core.FridayLogger.i(TAG, "Loading LLM GGUF model from: $path")
                loadedOk = llamaEngine.loadModel(path)
                com.friday.assistant.core.FridayLogger.i(TAG, "LLM GGUF model load success: $loadedOk")
            }
            if (loadedOk) {
                _agentStatusFlow.emit("Thinking...")
                val currentPrompt = promptBuilder.buildMinimalPrompt(resolvedInput)
                val response = llamaEngine.generateStream(currentPrompt, maxTokens = 128, temp = 0.7f, callback = object : LlamaEngine.TokenCallback {
                    override fun onToken(token: String) {
                        onToken(token)
                    }
                }).trim()
                val finalResponse = sanitizeResponse(response)
                if (finalResponse.isNotBlank()) {
                    memoryManager.saveConversationTurn(resolvedInput, finalResponse)
                    PreferenceExtractor.extractAndSavePreferences(resolvedInput, finalResponse, memoryManager)
                    return QueryResult(finalResponse, false)
                }
            }
        }

        // 6. Locked Web Search Fallback: ONLY run web_search when the user explicitly said 'search'
        if (hasExplicitSearchKeyword) {
            _agentStatusFlow.emit("Searching the web...")
            val searchTool = ToolRegistry.get("web_search")
            if (searchTool != null) {
                val cleanSearch = cleanQuery
                    .replace(Regex("(?i)^(?:google|search on google for|search on google|search google for|search google|search for|search)\\s+"), "")
                    .replace(Regex("(?i)\\s+on\\s+google$"), "")
                    .replace(Regex("(?i)\\s+google$"), "")
                    .trim()
                val q = if (cleanSearch.isNotEmpty()) cleanSearch else resolvedInput
                val result = searchTool.execute(JsonObject().apply {
                    addProperty("query", q)
                })
                if (result.success && result.data.isNotBlank()) {
                    return fast(result.data)
                }
            }
        }

        return QueryResult(
            if (useLlm && !modelManager.isLlmLoaded()) {
                "I couldn't match a device command for that. Say 'search ...' to search the web, or download the local AI brain in Settings."
            } else {
                "I didn't recognize that command. Say 'search ...' if you want me to search the web."
            },
            isFastTool = false,
            shouldDismissOverlay = true
        )
    }

    private suspend fun handleBriefingAndAlarms(
        cleanQuery: String,
        matchedIntent: String,
        preprocessed: PreprocessedInput,
        nluSlots: Map<String, String>,
        confidence: Float
    ): QueryResult? {
        val isReadBriefing = cleanQuery.contains("read briefing") ||
            cleanQuery.contains("read my briefing") ||
            cleanQuery.contains("read daily brief") ||
            cleanQuery.contains("read my daily brief") ||
            cleanQuery.contains("what is in the news") ||
            cleanQuery.contains("what's in the news") ||
            cleanQuery.contains("give me a news update") ||
            cleanQuery.contains("give me a cricket update") ||
            cleanQuery.contains("cricket update") ||
            matchedIntent == "read_news_briefing"
        
        if (isReadBriefing) {
            _agentStatusFlow.emit("Reading daily briefing...")
            val db = FridayApplication.database
            val dao = db.dao()
            val items = withContext(Dispatchers.IO) { dao.getNewBriefItems(3) }
            if (items.isEmpty()) {
                return fast("You have no new briefing items. You can trigger a sync or add topics in the app.")
            }
            val sb = StringBuilder("Here is your daily briefing:\n\n")
            for (item in items) {
                sb.append("From ${item.sourceName}: ${item.summary}\nSource link: ${item.url}\n\n")
            }
            return fast(sb.toString().trim())
        }

        val isShowBriefing = cleanQuery.contains("show briefing") ||
            cleanQuery.contains("open briefing") ||
            cleanQuery.contains("show my briefing") ||
            cleanQuery.contains("daily briefing") ||
            cleanQuery.contains("morning digest") ||
            cleanQuery.contains("evening summary") ||
            cleanQuery.contains("catch me up") ||
            cleanQuery.contains("brief me on today") ||
            cleanQuery.contains("show daily brief") ||
            matchedIntent == "digest_summary" ||
            matchedIntent == "show_news_briefing"

        if (isShowBriefing) {
            _agentStatusFlow.emit("Preparing your digest...")
            val dao = FridayApplication.database.dao()
            val reminders = withContext(Dispatchers.IO) { dao.getActiveRemindersSync() }
            val events = withContext(Dispatchers.IO) {
                com.friday.assistant.tools.calendar.CalendarTool.getUpcomingEvents(context, limit = 3, onlyToday = true)
            }
            val news = withContext(Dispatchers.IO) { dao.getNewBriefItems(3) }

            val parts = mutableListOf<String>()
            if (reminders.isNotEmpty()) {
                parts.add("You have ${reminders.size} upcoming reminder${if (reminders.size > 1) "s" else ""}, starting with ${reminders.first().message}.")
            }
            if (events.isNotEmpty()) {
                parts.add("Today's next calendar event is ${events.first().title}.")
            }
            if (news.isNotEmpty()) {
                parts.add("Top headline from ${news.first().sourceName}: ${news.first().title}.")
            }
            val msg = if (parts.isEmpty()) {
                "Your schedule is clear and no new headlines are cached right now."
            } else {
                parts.joinToString(" ")
            }
            return fast(msg)
        }

        val isReminderDelete = (matchedIntent == "reminder_delete" && confidence > 0.6f) ||
            Regex("\\b(delete|clear|remove|cancel)\\b.*\\breminders?\\b").containsMatchIn(cleanQuery) ||
            Regex("\\breminders?\\b.*\\b(delete|clear|remove|cancel)\\b").containsMatchIn(cleanQuery)
        if (isReminderDelete) {
            _agentStatusFlow.emit("Deleting reminders...")
            if (cleanQuery.contains("all") || cleanQuery.contains("every")) {
                val count = withContext(Dispatchers.IO) { ReminderScheduler.cancelAllReminders(context) }
                return fast(if (count > 0) "Deleted all $count reminders." else "You don't have any reminders to delete.")
            } else {
                val target = cleanQuery
                    .replace(Regex("(?i)^(?:please|can you|could you|friday)\\s+"), "")
                    .replace(Regex("(?i)\\b(?:delete|clear|remove|cancel)\\s+(?:my\\s+|the\\s+)?reminders?\\s*(?:to|for|about|called|number)?\\s*"), "")
                    .replace(Regex("[.!?]$"), "")
                    .trim()
                val count = withContext(Dispatchers.IO) {
                    ReminderScheduler.cancelMatchingReminders(context, target.ifEmpty { "last" })
                }
                return fast(
                    if (count > 0) "Deleted $count matching reminder${if (count > 1) "s" else ""}."
                    else "Could not find a matching reminder to delete."
                )
            }
        }

        val isReminderList = (matchedIntent == "reminder_list" && confidence > 0.6f) ||
            Regex("\\b(list|show|what|check|any|pending)\\b.*\\breminders?\\b").containsMatchIn(cleanQuery) ||
            cleanQuery.contains("list my reminders") ||
            cleanQuery.contains("list reminders") ||
            cleanQuery.contains("show my reminders") ||
            cleanQuery.contains("what reminders do i have") ||
            cleanQuery.contains("pending reminders")
        if (isReminderList) {
            _agentStatusFlow.emit("Checking reminders...")
            val dao = FridayApplication.database.dao()
            val active = withContext(Dispatchers.IO) { dao.getActiveRemindersSync() }
            if (active.isEmpty()) {
                return fast("You have no pending reminders right now.")
            }
            val fmt = java.text.SimpleDateFormat("EEE h:mm a", java.util.Locale.getDefault())
            val summary = active.take(4).joinToString("; ") { rem ->
                "${rem.message} at ${fmt.format(java.util.Date(rem.triggerAtMs))}"
            }
            return fast("Upcoming reminders: $summary.")
        }

        val isCalendarAdd = (matchedIntent == "calendar_add" && confidence > 0.6f) ||
            cleanQuery.contains("to my calendar") ||
            cleanQuery.contains("to my schedule") ||
            cleanQuery.contains("on my schedule") ||
            cleanQuery.contains("schedule calendar event") ||
            cleanQuery.contains("create calendar event") ||
            Regex("\\b(?:add|put|create|schedule)\\b.+\\b(?:to|on)\\s+(?:my\\s+)?(?:calendar|schedule)\\b").containsMatchIn(cleanQuery)
        val isCalendarList = !isCalendarAdd && (
            (matchedIntent == "calendar_list" && confidence > 0.6f) ||
            cleanQuery.contains("on my calendar") ||
            cleanQuery.contains("calendar events") ||
            cleanQuery.contains("todays events") ||
            cleanQuery.contains("today's events") ||
            cleanQuery.contains("my schedule") ||
            Regex("\\b(?:what'?s|whats|what is|show|list|check|any)\\b.*\\bschedule\\b").containsMatchIn(cleanQuery)
        )
        if (isCalendarList) {
            val calTool = ToolRegistry.get("calendar_control")
            if (calTool != null) {
                _agentStatusFlow.emit("Checking schedule...")
                val onlyToday = cleanQuery.contains("today") || cleanQuery.contains("todays") || cleanQuery.contains("today's")
                val res = calTool.execute(JsonObject().apply {
                    addProperty("action", "list_events")
                    addProperty("only_today", onlyToday)
                })
                return toolResult(res)
            }
        }

        if (isCalendarAdd) {
            val calTool = ToolRegistry.get("calendar_control")
            if (calTool != null) {
                val timeMs = ReminderScheduler.parseNaturalDateTime(preprocessed.originalText)
                    ?: (System.currentTimeMillis() + 3600_000L)
                val title = nluSlots["NOTE_CONTENT"] ?: preprocessed.originalText
                    .replace(Regex("(?i)^(?:add|schedule|create|put)\\s+(?:a\\s+)?(?:calendar\\s+event|meeting|event)?\\s*"), "")
                    .replace(Regex("(?i)\\s+(?:to|on)\\s+(?:my\\s+)?(?:calendar|schedule).*$"), "")
                    .replace(Regex("(?i)\\s+(?:tomorrow|today|tonight|at|on|in)\\s+.*$"), "")
                    .trim()
                    .ifEmpty { "Scheduled Event" }
                val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
                    .format(java.util.Date(timeMs))
                _agentStatusFlow.emit("Adding to schedule...")
                val res = calTool.execute(JsonObject().apply {
                    addProperty("action", "add_event")
                    addProperty("title", title)
                    addProperty("start_time", iso)
                    addProperty("duration", 60)
                })
                return toolResult(res)
            }
        }

        if (cleanQuery.contains("battery") || matchedIntent == "get_battery") {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            return fast("Battery is at $level percent.")
        }
        if (cleanQuery.contains("what time") || cleanQuery.contains("current time") || matchedIntent == "get_time") {
            val fmt = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
            return fast("It's ${fmt.format(java.util.Date())}.")
        }

        val isSetAlarm = (matchedIntent == "set_alarm" && confidence > 0.7f) ||
                Regex("\\b(alarm|wake me up)\\b").containsMatchIn(cleanQuery) ||
                ALARM_FOR_REGEX.containsMatchIn(cleanQuery) ||
                ALARM_WAKE_REGEX.containsMatchIn(cleanQuery)
        if (isSetAlarm) {
            var hour = 7
            var minute = 0
            var label = "Friday Alarm"
            val labelMatch = ALARM_LABEL_REGEX.find(preprocessed.originalText)
            if (labelMatch != null) label = labelMatch.groupValues[1].trim()
            
            val timeText = nluSlots["TIME"] ?: preprocessed.originalText
            val timeMatch = ALARM_TIME_REGEX.find(timeText)
            if (timeMatch != null) {
                var h = timeMatch.groupValues[1].toInt()
                val m = if (timeMatch.groupValues[2].isNotEmpty()) timeMatch.groupValues[2].toInt() else 0
                val ampm = timeMatch.groupValues[3].lowercase()
                if (ampm == "pm" && h < 12) h += 12 else if (ampm == "am" && h == 12) h = 0
                hour = h.coerceIn(0, 23)
                minute = m.coerceIn(0, 59)
            } else if (cleanQuery.contains("noon")) {
                hour = 12; minute = 0
            } else if (cleanQuery.contains("midnight")) {
                hour = 0; minute = 0
            }
            
            _agentStatusFlow.emit("Setting alarm...")
            val calendarTool = ToolRegistry.get("calendar_control")
            if (calendarTool != null) {
                val result = calendarTool.execute(JsonObject().apply {
                    addProperty("action", "set_alarm")
                    addProperty("hour", hour)
                    addProperty("minute", minute)
                    addProperty("title", label)
                })
                return toolResult(result)
            }
        }

        val isSetTimer = (matchedIntent == "set_timer" && confidence > 0.7f) ||
                Regex("\\b(timer|countdown)\\b").containsMatchIn(cleanQuery) ||
                TIMER_FOR_REGEX.containsMatchIn(cleanQuery) ||
                TIMER_COUNTDOWN_REGEX.containsMatchIn(cleanQuery)
        if (isSetTimer) {
            var durationSeconds = 300
            var label = "Friday Timer"
            val labelMatch = TIMER_LABEL_REGEX.find(preprocessed.originalText)
            if (labelMatch != null) label = labelMatch.groupValues[1].trim()
            
            val durText = nluSlots["TIME"] ?: preprocessed.originalText
            val durationMatch = TIMER_DURATION_REGEX.find(durText)
            if (durationMatch != null) {
                val value = durationMatch.groupValues[1].toInt()
                val unit = durationMatch.groupValues[2].lowercase()
                durationSeconds = when {
                    unit.startsWith("month") -> value * 30 * 86400
                    unit.startsWith("week") -> value * 7 * 86400
                    unit.startsWith("day") -> value * 86400
                    unit.startsWith("hour") || unit.startsWith("hr") -> value * 3600
                    unit.startsWith("minute") || unit.startsWith("min") -> value * 60
                    else -> value
                }
            }
            
            _agentStatusFlow.emit("Setting timer...")
            val calendarTool = ToolRegistry.get("calendar_control")
            if (calendarTool != null) {
                val result = calendarTool.execute(JsonObject().apply {
                    addProperty("action", "set_timer")
                    addProperty("duration", durationSeconds)
                    addProperty("title", label)
                })
                return toolResult(result)
            }
        }

        // Timed Spoken Reminders (catches any 'remind'/'reminder' phrasing deterministically)
        val isReminderQuery = (matchedIntent == "set_reminder" && confidence > 0.6f) ||
            Regex("\\b(remind|reminder|reminders)\\b").containsMatchIn(cleanQuery) ||
            cleanQuery.contains("don't let me forget") ||
            cleanQuery.contains("dont let me forget")
        if (isReminderQuery) {
            val rawTime = nluSlots["TIME"]?.trim()
            val timeText = if (!rawTime.isNullOrBlank() && rawTime.length > 1 && !rawTime.matches(Regex("^[.,!?:;\"'\\-_/\\\\]+$"))) {
                rawTime
            } else {
                val durM = TIMER_DURATION_REGEX.find(preprocessed.originalText)
                if (durM != null) {
                    val m = Regex("(?i)\\b(?:in|after|for)\\s+\\d+\\s*(?:months?|weeks?|days?|hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b").find(preprocessed.originalText)
                    m?.value ?: durM.value
                } else {
                    val dayClockRegex = Regex("(?i)\\b(?:tomorrow(?:\\s+at\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?)?|today(?:\\s+at\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?)?|tonight(?:\\s+at\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?)?|at\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?|\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.))\\b")
                    dayClockRegex.find(preprocessed.originalText)?.value ?: ""
                }
            }

            fun extractFallbackNote(text: String): String {
                return text
                    .replace(Regex("(?i)^(?:friday|hey friday)[,\\s]*"), "")
                    .replace(Regex("(?i)\\b(?:please|can you|could you)\\b"), "")
                    .replace(Regex("(?i)(?:set|add|create|make|schedule|put)\\s+(?:a|an)?\\s*reminders?\\s*(?:to|of|about|for)?\\s*"), "")
                    .replace(Regex("(?i)(?:don'?t let me forget)\\s*(?:to|about)?\\s*"), "")
                    .replace(Regex("(?i)remind me (?:to|of|about)?\\s*"), "")
                    .replace(Regex("(?i)\\breminders?\\s*(?:to|of|about|for)?\\s*"), "")
                    .replace(Regex("(?i)\\bremind\\s+(?:to|of|about)?\\s*"), "")
                    .replace(Regex("(?i)\\bin\\s+\\d+\\s*(?:months?|weeks?|days?|hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b"), "")
                    .replace(Regex("(?i)\\bfor\\s+\\d+\\s*(?:months?|weeks?|days?|hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b"), "")
                    .replace(Regex("(?i)\\bafter\\s+\\d+\\s*(?:months?|weeks?|days?|hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b"), "")
                    .replace(Regex("(?i)\\b(?:tomorrow|today|tonight)(?:\\s+at\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?)?\\b"), "")
                    .replace(Regex("(?i)\\bat\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?\\b"), "")
                    .replace(Regex("(?i)\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)\\b"), "")
                    .trim()
            }

            val rawNote = nluSlots["NOTE_CONTENT"]?.trim()
            var reminderMsg = if (!rawNote.isNullOrBlank() && rawNote.length > 1 && !rawNote.matches(Regex("^[.,!?:;\"'\\-_/\\\\]+$"))) {
                rawNote
            } else {
                extractFallbackNote(preprocessed.originalText)
            }
            if (reminderMsg.isEmpty() || reminderMsg.matches(Regex("^[.,!?:;\"'\\-_/\\\\]+$"))) {
                reminderMsg = "check your reminder"
            }

            var triggerAtMs = if (timeText.isNotBlank()) {
                ReminderScheduler.parseNaturalDateTime(timeText)
            } else null

            if (triggerAtMs == null) {
                triggerAtMs = ReminderScheduler.parseNaturalDateTime(preprocessed.originalText)
            }

            if (triggerAtMs != null) {
                _agentStatusFlow.emit("Setting reminder...")
                val scheduled = ReminderScheduler.scheduleAt(context, triggerAtMs, reminderMsg)
                if (scheduled) {
                    val fmt = java.text.SimpleDateFormat("EEE, MMM d 'at' h:mm a", java.util.Locale.getDefault())
                    val diffSec = (triggerAtMs - System.currentTimeMillis()) / 1000L
                    val timeDescription = if (diffSec < 86400L && java.util.Calendar.getInstance().apply { timeInMillis = triggerAtMs }.get(java.util.Calendar.DAY_OF_YEAR) == java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_YEAR)) {
                        val timeFmt = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                        "today at ${timeFmt.format(java.util.Date(triggerAtMs))}"
                    } else if (diffSec in 86400L..172800L) {
                        val timeFmt = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                        "tomorrow at ${timeFmt.format(java.util.Date(triggerAtMs))}"
                    } else {
                        fmt.format(java.util.Date(triggerAtMs))
                    }
                    return fast("I've set a reminder to $reminderMsg for $timeDescription.")
                }
            } else {
                val defaultMs = System.currentTimeMillis() + 86400000L
                _agentStatusFlow.emit("Setting reminder...")
                val scheduled = ReminderScheduler.scheduleAt(context, defaultMs, reminderMsg)
                if (scheduled) {
                    return fast("I will remind you to $reminderMsg tomorrow morning.")
                }
            }
        }

        return null
    }

    private suspend fun handleMessagingAndCalls(
        cleanQuery: String,
        matchedIntent: String,
        preprocessed: PreprocessedInput,
        nluSlots: Map<String, String>
    ): QueryResult? {
        val hasExplicitCallVerb = cleanQuery.contains(Regex("\\b(call|dial)\\b")) &&
            !cleanQuery.contains("call log") &&
            !cleanQuery.contains("recent calls") &&
            !cleanQuery.contains("missed calls")
        val hasMsgVerb = cleanQuery.contains(Regex("\\b(message|text|sms|saying|send)\\b"))

        // 1. WhatsApp & Messaging FIRST (skip plain "open whatsapp" / "launch whatsapp" without message verb)
        val isOpenCommand = cleanQuery.startsWith("open ") || cleanQuery.startsWith("launch ") || cleanQuery.startsWith("start ")
        val isWhatsAppQuery = (matchedIntent == "send_whatsapp" && !isOpenCommand) || hasMsgVerb ||
            (cleanQuery.contains("whatsapp") && !isOpenCommand) ||
            cleanQuery.startsWith("send message") || cleanQuery.startsWith("text ")
        if (isWhatsAppQuery && !hasExplicitCallVerb) {
            var recipient = (nluSlots["CONTACT"] ?: preprocessed.extractedEntities["[CONTACT]"] ?: "")
                .replace(Regex("[\\[\\]]"), "").trim()
            if (recipient.lowercase().startsWith("to ")) recipient = recipient.substring(3).trim()
            var msgText = (nluSlots["MESSAGE"] ?: preprocessed.extractedEntities["[QUOTE]"] ?: "")
                .replace(Regex("[\\[\\]]"), "").trim()

            if (recipient.isEmpty() || msgText.isEmpty()) {
                for (pattern in WHATSAPP_PATTERNS) {
                    val match = pattern.find(preprocessed.originalText)
                    if (match != null) {
                        if (recipient.isEmpty()) {
                            var r = match.groupValues[1].trim()
                            if (r.lowercase().startsWith("to ")) r = r.substring(3).trim()
                            recipient = r
                        }
                        if (msgText.isEmpty() && match.groupValues.size > 2) {
                            msgText = match.groupValues[2].removePrefix("\"").removeSuffix("\"").trim()
                        }
                        break
                    }
                }
            }

            // Resolve contact through actual device contacts using ContactHelper
            val matchedContact = ContactHelper.findBestMatchingContact(context, recipient)
            if (matchedContact != null) {
                recipient = matchedContact
            }

            if (recipient.isNotEmpty()) {
                if (msgText.isEmpty()) msgText = "Hello" // Default message if not specified
                _agentStatusFlow.emit("Messaging $recipient on WhatsApp...")
                val whatsappTool = ToolRegistry.get("whatsapp_send")
                if (whatsappTool != null) {
                    val result = whatsappTool.execute(JsonObject().apply {
                        addProperty("recipient", recipient)
                        addProperty("message", msgText)
                    })
                    return fast(result.data)
                }
            }
        }

        // 2. Phone Calls (ABSOLUTE RULE: ONLY when explicit 'call' or 'dial' verb was spoken)
        val isCallQuery = !hasMsgVerb && hasExplicitCallVerb
        if (isCallQuery) {
            var rawName = (nluSlots["CONTACT"] 
                ?: preprocessed.extractedEntities["[CONTACT]"] 
                ?: EntityExtractor.extractCallContact(preprocessed.originalText)
                ?: preprocessed.originalText.replace(CALL_STRIP_REGEX, ""))
                .replace(Regex("[\\[\\]]"), "").trim()
            if (rawName.lowercase().startsWith("to ")) rawName = rawName.substring(3).trim()

            val name = ContactHelper.findBestMatchingContact(context, rawName) ?: rawName
            if (name.isNotEmpty() && name != "]" && name != "[" && name.length >= 2) {
                // Additional safety guard: If matched name is "fire" or emergency service, ensure user explicitly spoke that word
                if (name.equals("fire", ignoreCase = true) && !cleanQuery.contains("fire")) {
                    com.friday.assistant.core.FridayLogger.w(TAG, "BLOCKED ACCIDENTAL CALL TO FIRE: user said '$cleanQuery'")
                    return fast("Call canceled. For safety, Friday will not call emergency services unless explicitly named.")
                }

                _agentStatusFlow.emit("Calling $name...")
                val tool = ToolRegistry.get("phone_control")
                if (tool != null) {
                    val result = tool.execute(JsonObject().apply {
                        addProperty("action", "call")
                        addProperty("contact_name", name)
                    })
                    return toolResult(result)
                }
            }
        }

        if (cleanQuery.contains("call log") || cleanQuery.contains("recent calls") || matchedIntent == "read_call_log") {
            _agentStatusFlow.emit("Reading call log...")
            val tool = ToolRegistry.get("phone_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "read_call_log") })
                return toolResult(result)
            }
        }

        if (cleanQuery.contains("email") || cleanQuery.contains("mail") || cleanQuery.contains("gmail")) {
            for (pattern in EMAIL_PATTERNS) {
                val match = pattern.find(preprocessed.originalText)
                if (match != null) {
                    val to = match.groupValues[1].trim()
                    val subject = if (match.groupValues.size == 4) match.groupValues[2].trim() else "Message from Friday"
                    val body = if (match.groupValues.size == 4) match.groupValues[3].trim() else match.groupValues[2].trim()
                    _agentStatusFlow.emit("Composing email to $to...")
                    val emailTool = ToolRegistry.get("gmail_send")
                    if (emailTool != null) {
                        val result = emailTool.execute(JsonObject().apply {
                            addProperty("to", to)
                            addProperty("subject", subject)
                            addProperty("body", body)
                        })
                        return fast(result.data)
                    }
                }
            }
        }

        val isListNotifications = NOTIFY_LIST_REGEX.containsMatchIn(cleanQuery) ||
                cleanQuery.contains("notification") || cleanQuery.contains("notifications") ||
                matchedIntent == "read_notifications"
        if (isListNotifications) {
            _agentStatusFlow.emit("Checking notifications...")
            val tool = ToolRegistry.get("notification_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "list") })
                return toolResult(result)
            }
        }

        if (cleanQuery.contains("reply") && cleanQuery.contains("notification")) {
            val match = NOTIFY_REPLY_REGEX.find(preprocessed.originalText)
            if (match != null) {
                val key = match.groupValues[1].trim()
                val text = match.groupValues[2].trim()
                _agentStatusFlow.emit("Replying to notification...")
                val tool = ToolRegistry.get("notification_control")
                if (tool != null) {
                    val result = tool.execute(JsonObject().apply {
                        addProperty("action", "reply")
                        addProperty("notification_key", key)
                        addProperty("reply_text", text)
                    })
                    return toolResult(result)
                }
            }
        }

        return null
    }

    private suspend fun handleSystemControls(
        cleanQuery: String,
        matchedIntent: String,
        preprocessed: PreprocessedInput,
        nluSlots: Map<String, String>,
        confidence: Float
    ): QueryResult? {
        if (EntityExtractor.isScreenshotQuery(cleanQuery) || matchedIntent == "take_screenshot") {
            _agentStatusFlow.emit("Taking screenshot...")
            val tool = ToolRegistry.get("screenshot")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "capture") })
                return toolResult(result)
            }
        }

        if (cleanQuery.contains("clipboard") || matchedIntent == "clipboard_read" || matchedIntent == "clipboard_write") {
            val tool = ToolRegistry.get("clipboard_control")
            if (tool != null) {
                if (cleanQuery.contains("copy") || cleanQuery.contains("write") || matchedIntent == "clipboard_write") {
                    val textMatch = CLIPBOARD_WRITE_REGEX.find(preprocessed.originalText)
                    val text = textMatch?.groupValues?.get(1)?.trim() ?: preprocessed.extractedEntities["[QUOTE]"]
                    if (!text.isNullOrEmpty()) {
                        _agentStatusFlow.emit("Copying to clipboard...")
                        val result = tool.execute(JsonObject().apply {
                            addProperty("action", "write")
                            addProperty("text", text)
                        })
                        return toolResult(result)
                    }
                } else {
                    _agentStatusFlow.emit("Reading clipboard...")
                    val result = tool.execute(JsonObject().apply { addProperty("action", "read") })
                    return toolResult(result)
                }
            }
        }

        val isVolumeQuery = cleanQuery.contains("volume") || cleanQuery.contains("sound") || cleanQuery.contains("audio") ||
            cleanQuery.contains("mute") || cleanQuery.contains("unmute") ||
            cleanQuery.contains("louder") || cleanQuery.contains("quieter") ||
            Regex("\\bturn\\s+(?:the\\s+)?(?:music|volume|sound|audio)\\s+(?:up|down)\\b").containsMatchIn(cleanQuery) ||
            Regex("\\bturn\\s+(?:up|down)\\s+(?:the\\s+)?(?:music|volume|sound|audio)\\b").containsMatchIn(cleanQuery) ||
            (matchedIntent == "volume_up" && confidence > 0.6f) ||
            (matchedIntent == "volume_down" && confidence > 0.6f)
        if (isVolumeQuery) {
            val actionVal = nluSlots["VALUE"] ?: when {
                cleanQuery.contains("unmute") -> "50%"
                cleanQuery.contains("mute") || cleanQuery.contains("silent") || cleanQuery.contains("silence") -> "mute"
                cleanQuery.contains("max") || cleanQuery.contains("full") || cleanQuery.contains("maximum") || cleanQuery.contains("100%") -> "100%"
                cleanQuery.contains("low") || cleanQuery.contains("minimum") || cleanQuery.contains("10%") -> "10%"
                cleanQuery.contains("medium") || cleanQuery.contains("half") || cleanQuery.contains("50%") -> "50%"
                else -> {
                    val pctMatch = PCT_REGEX.find(cleanQuery) ?: VOL_NUM_REGEX.find(cleanQuery)
                    if (pctMatch != null) "${pctMatch.groupValues[1]}%"
                    else if (cleanQuery.contains("down") || cleanQuery.contains("decrease") || cleanQuery.contains("lower") || matchedIntent == "volume_down") "down"
                    else "up"
                }
            }
            _agentStatusFlow.emit("Adjusting volume...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "set_volume")
                    addProperty("value", actionVal)
                })
                return if (result.success) fast(result.data, "volume", actionVal) else QueryResult("Failed to adjust volume.", true)
            }
        }

        // Check Torch / Flashlight BEFORE screen brightness so "flashlight brightness" routes to torch strength!
        val isTorchQuery = cleanQuery.contains("flashlight") || cleanQuery.contains("torch") || matchedIntent == "torch_toggle" || matchedIntent == "torch_strength"
        if (isTorchQuery) {
            val isOff = cleanQuery.contains("off") || cleanQuery.contains("disable") || cleanQuery.contains("stop") || cleanQuery.contains("deactivate")
            val isOn = cleanQuery.contains("on") || cleanQuery.contains("enable") || cleanQuery.contains("start") || cleanQuery.contains("activate")
            val hasStrengthWord = cleanQuery.contains("strength") || cleanQuery.contains("level") || cleanQuery.contains("intensity") || cleanQuery.contains("brightness") || cleanQuery.contains("max") || cleanQuery.contains("full") || cleanQuery.contains("medium") || cleanQuery.contains("half") || cleanQuery.contains("low") || TORCH_DIGIT_REGEX.containsMatchIn(cleanQuery) || nluSlots.containsKey("VALUE")

            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                if (isOff && !isOn) {
                    _agentStatusFlow.emit("Turning flashlight off...")
                    val result = tool.execute(JsonObject().apply {
                        addProperty("action", "toggle_torch")
                        addProperty("value", "off")
                    })
                    return if (result.success) fast(result.data, "torch", "off") else QueryResult("Failed to toggle flashlight.", true)
                } else if (hasStrengthWord || matchedIntent == "torch_strength") {
                    val pctVal = nluSlots["VALUE"] ?: when {
                        cleanQuery.contains("max") || cleanQuery.contains("full") || cleanQuery.contains("maximum") || cleanQuery.contains("100%") || cleanQuery.contains("high") -> "100%"
                        cleanQuery.contains("low") || cleanQuery.contains("minimum") || cleanQuery.contains("lowest") || cleanQuery.contains("darkest") || cleanQuery.contains("20%") -> "20%"
                        cleanQuery.contains("medium") || cleanQuery.contains("half") || cleanQuery.contains("50%") -> "50%"
                        else -> {
                            val numMatch = TORCH_NUM_REGEX.find(cleanQuery)
                            if (numMatch != null) {
                                val num = numMatch.groupValues[1].toInt()
                                if (num <= 5) "${num * 20}%" else "$num%"
                            } else "50%"
                        }
                    }
                    _agentStatusFlow.emit("Setting torch strength to $pctVal...")
                    val result = tool.execute(JsonObject().apply {
                        addProperty("action", "set_torch_strength")
                        addProperty("value", pctVal)
                    })
                    return if (result.success) fast(result.data, "torch", pctVal) else QueryResult("Failed to adjust torch strength.", true)
                } else {
                    _agentStatusFlow.emit("Turning flashlight on...")
                    val result = tool.execute(JsonObject().apply {
                        addProperty("action", "toggle_torch")
                        addProperty("value", "on")
                    })
                    return if (result.success) fast(result.data, "torch", "on") else QueryResult("Failed to toggle flashlight.", true)
                }
            }
        }

        val isBrightnessQuery = cleanQuery.contains("brightness") || cleanQuery.contains("dim") ||
            cleanQuery.contains("brighter") || cleanQuery.contains("dimmer") ||
            matchedIntent == "brightness_up" || matchedIntent == "brightness_down"
        if (isBrightnessQuery) {
            val actionVal = nluSlots["VALUE"] ?: when {
                cleanQuery.contains("max") || cleanQuery.contains("full") || cleanQuery.contains("maximum") || cleanQuery.contains("100%") || cleanQuery.contains("brightest") || cleanQuery.contains("highest") -> "100%"
                cleanQuery.contains("low") || cleanQuery.contains("minimum") || cleanQuery.contains("lowest") || cleanQuery.contains("darkest") || cleanQuery.contains("0%") || cleanQuery.contains("10%") -> "10%"
                cleanQuery.contains("medium") || cleanQuery.contains("half") || cleanQuery.contains("50%") -> "50%"
                else -> {
                    val pctMatch = PCT_REGEX.find(cleanQuery) ?: BRIGHT_NUM_REGEX.find(cleanQuery)
                    if (pctMatch != null) "${pctMatch.groupValues[1]}%"
                    else if (cleanQuery.contains("down") || cleanQuery.contains("decrease") || cleanQuery.contains("lower") || cleanQuery.contains("dimmer") || cleanQuery.contains("less") || matchedIntent == "brightness_down") "down"
                    else "up"
                }
            }
            _agentStatusFlow.emit("Adjusting brightness...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "set_brightness")
                    addProperty("value", actionVal)
                })
                return if (result.success) fast(result.data, "brightness", actionVal) else QueryResult("Failed to adjust brightness.", true)
            }
        }

        val isWifiQuery = cleanQuery.contains("wifi") || cleanQuery.contains("wi-fi") || matchedIntent == "wifi_toggle"
        if (isWifiQuery) {
            val isOff = cleanQuery.contains("off") || cleanQuery.contains("disable") || cleanQuery.contains("stop") || cleanQuery.contains("deactivate") || cleanQuery.contains("turnoff")
            val isOn = cleanQuery.contains("on") || cleanQuery.contains("enable") || cleanQuery.contains("start") || cleanQuery.contains("activate") || cleanQuery.contains("turnon")
            val state = if (isOff && !isOn) "off" else "on"
            _agentStatusFlow.emit(if (state == "on") "Turning WiFi on..." else "Turning WiFi off...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "toggle_wifi")
                    addProperty("value", state)
                })
                return if (result.success) fast(result.data, "wifi", state) else QueryResult("Failed to toggle WiFi.", true)
            }
        }

        val isBluetoothQuery = cleanQuery.contains("bluetooth") || cleanQuery.contains("blue tooth") || matchedIntent == "bluetooth_toggle"
        if (isBluetoothQuery) {
            val isOff = cleanQuery.contains("off") || cleanQuery.contains("disable") || cleanQuery.contains("stop") || cleanQuery.contains("deactivate") || cleanQuery.contains("turnoff")
            val isOn = cleanQuery.contains("on") || cleanQuery.contains("enable") || cleanQuery.contains("start") || cleanQuery.contains("activate") || cleanQuery.contains("turnon")
            val state = if (isOff && !isOn) "off" else "on"
            _agentStatusFlow.emit(if (state == "on") "Turning Bluetooth on..." else "Turning Bluetooth off...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "toggle_bluetooth")
                    addProperty("value", state)
                })
                return if (result.success) fast(result.data, "bluetooth", state) else QueryResult("Failed to toggle Bluetooth.", true)
            }
        }

        if (cleanQuery.contains("hotspot") || cleanQuery.contains("hot spot") || cleanQuery.contains("tethering") || cleanQuery.contains("tether") || matchedIntent == "hotspot_toggle") {
            _agentStatusFlow.emit("Toggling Hotspot...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "toggle_hotspot") })
                return if (result.success) fast(result.data, "hotspot", null) else QueryResult("Failed to toggle Hotspot.", true)
            }
        }

        if (cleanQuery.contains("do not disturb") || cleanQuery.contains("dnd") || matchedIntent == "dnd_toggle") {
            val isOff = cleanQuery.contains("off") || cleanQuery.contains("disable") || cleanQuery.contains("stop") || cleanQuery.contains("deactivate")
            val isOn = cleanQuery.contains("on") || cleanQuery.contains("enable") || cleanQuery.contains("start") || cleanQuery.contains("activate")
            val state = if (isOff && !isOn) "off" else "on"
            _agentStatusFlow.emit(if (state == "on") "Activating DND..." else "Deactivating DND...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "toggle_dnd")
                    addProperty("value", state)
                })
                return if (result.success) fast(result.data, "dnd", state) else QueryResult("Failed to toggle DND.", true)
            }
        }

        val isLockQuery = matchedIntent == "lock_phone" ||
                cleanQuery.contains("lock screen") ||
                cleanQuery.contains("lock phone") ||
                (cleanQuery.contains("lock") && (cleanQuery.contains("phone") || cleanQuery.contains("screen") || cleanQuery.contains("device"))) ||
                cleanQuery.contains("turn off screen") ||
                cleanQuery.contains("turn off the screen")
        if (isLockQuery) {
            _agentStatusFlow.emit("Locking screen...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "lock_phone") })
                return if (result.success) {
                    QueryResult(result.data, isFastTool = true, shouldDismissOverlay = true)
                } else {
                    QueryResult(result.data, isFastTool = true)
                }
            }
        }

        if (matchedIntent == "screencast_toggle" && confidence > 0.7f ||
                cleanQuery.contains("screen cast") || cleanQuery.contains("screencast") || cleanQuery.contains("smart view") || cleanQuery.contains("mirror screen") || cleanQuery.contains("screen mirroring")) {
            _agentStatusFlow.emit("Opening screen mirroring...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "toggle_screencast") })
                return if (result.success) fast(result.data, "screencast", null) else QueryResult("Failed to open screen cast settings.", true)
            }
        }

        if (matchedIntent == "power_saver_toggle" && confidence > 0.7f ||
                cleanQuery.contains("power saver") || cleanQuery.contains("battery saver") || cleanQuery.contains("low power mode")) {
            _agentStatusFlow.emit("Opening battery saver...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "toggle_power_saver") })
                return if (result.success) fast(result.data, "power_saver", null) else QueryResult("Failed to open battery saver settings.", true)
            }
        }

        if (matchedIntent == "airplane_mode_toggle" || cleanQuery.contains("airplane mode") || cleanQuery.contains("flight mode") || cleanQuery.contains("aeroplane mode")) {
            val isOff = cleanQuery.contains("off") || cleanQuery.contains("disable") || cleanQuery.contains("deactivate") || cleanQuery.contains("turn off")
            val isOn = cleanQuery.contains("on") || cleanQuery.contains("enable") || cleanQuery.contains("activate") || cleanQuery.contains("turn on")
            val state = if (isOff && !isOn) "off" else "on"
            _agentStatusFlow.emit(if (state == "on") "Enabling airplane mode..." else "Disabling airplane mode...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "toggle_airplane_mode")
                    addProperty("value", state)
                })
                return if (result.success) fast(result.data, "airplane_mode", state) else QueryResult("Failed to toggle airplane mode.", true)
            }
        }

        if (matchedIntent == "mobile_data_toggle" || cleanQuery.contains("mobile data") || cleanQuery.contains("cellular data") || cleanQuery.contains("data connection")) {
            val isOff = cleanQuery.contains("off") || cleanQuery.contains("disable") || cleanQuery.contains("deactivate") || cleanQuery.contains("turn off")
            val isOn = cleanQuery.contains("on") || cleanQuery.contains("enable") || cleanQuery.contains("activate") || cleanQuery.contains("turn on")
            val state = if (isOff && !isOn) "off" else "on"
            _agentStatusFlow.emit(if (state == "on") "Enabling mobile data..." else "Disabling mobile data...")
            val tool = ToolRegistry.get("system_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply {
                    addProperty("action", "toggle_mobile_data")
                    addProperty("value", state)
                })
                return if (result.success) fast(result.data, "mobile_data", state) else QueryResult("Failed to toggle mobile data.", true)
            }
        }

        val isCameraQuery = matchedIntent == "open_camera" ||
            (cleanQuery.contains("camera") && !cleanQuery.contains("screenshot")) ||
            cleanQuery.contains("take a photo") || cleanQuery.contains("take a picture") ||
            cleanQuery.contains("open camera") || cleanQuery.contains("launch camera") ||
            cleanQuery.contains("capture photo") || cleanQuery.contains("snap a photo")
        if (isCameraQuery && !EntityExtractor.isScreenshotQuery(cleanQuery)) {
            val isCapture = cleanQuery.contains("take") || cleanQuery.contains("capture") ||
                cleanQuery.contains("snap") || cleanQuery.contains("photo") || cleanQuery.contains("picture")
            val cameraAction = if (isCapture) "capture_photo" else "open_camera"
            _agentStatusFlow.emit("Opening camera...")
            val tool = ToolRegistry.get("camera_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", cameraAction) })
                return toolResult(result)
            }
        }

        return null
    }

    private suspend fun handleMedia(
        cleanQuery: String,
        matchedIntent: String,
        preprocessed: PreprocessedInput,
        nluSlots: Map<String, String>
    ): QueryResult? {
        if (cleanQuery.contains("pause") && (cleanQuery.contains("music") || cleanQuery.contains("media") || cleanQuery.contains("playback")) ||
            matchedIntent == "pause_media" || cleanQuery == "pause" || cleanQuery == "pause it") {
            _agentStatusFlow.emit("Pausing media...")
            val tool = ToolRegistry.get("media_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "pause") })
                DialogueStateTracker.record("media", "off")
                return toolResult(result)
            }
        }
        if (cleanQuery.contains("next track") || cleanQuery.contains("next song") || cleanQuery.contains("skip") || matchedIntent == "next_track") {
            val tool = ToolRegistry.get("media_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "next") })
                return toolResult(result)
            }
        }
        if (cleanQuery.contains("previous track") || cleanQuery.contains("previous song") || cleanQuery.contains("last song") || (cleanQuery.contains("go back") && cleanQuery.contains("song")) || matchedIntent == "previous_track") {
            val tool = ToolRegistry.get("media_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "previous") })
                return toolResult(result)
            }
        }
        if (cleanQuery.contains("resume") && cleanQuery.contains("music") || cleanQuery == "resume" || cleanQuery == "resume it") {
            val tool = ToolRegistry.get("media_control")
            if (tool != null) {
                val result = tool.execute(JsonObject().apply { addProperty("action", "play") })
                DialogueStateTracker.record("media", "on")
                return toolResult(result)
            }
        }

        val isOpenYouTubeApp = cleanQuery.startsWith("open youtube") || cleanQuery.startsWith("launch youtube")
        val isPlayMedia = matchedIntent == "play_media" || matchedIntent == "play_spotify" ||
            matchedIntent == "play_youtube" ||
            (!isOpenYouTubeApp && (cleanQuery.contains(" on youtube") || cleanQuery.startsWith("search youtube"))) ||
            MUSIC_PLAY_REGEX.containsMatchIn(cleanQuery) ||
            MUSIC_LISTEN_REGEX.containsMatchIn(cleanQuery)
        if (isPlayMedia && !EntityExtractor.isScreenshotQuery(cleanQuery)) {
            val (regexQuery, targetApp) = EntityExtractor.extractMediaQuery(preprocessed.originalText)
            val cleanedSlotQuery = nluSlots["QUERY"]
                ?.replace(Regex("(?i)\\s+(?:on|in)\\s+(?:youtube music|youtube|spotify|google).*$"), "")
                ?.trim()
            val mediaQuery = (if (!cleanedSlotQuery.isNullOrBlank()) cleanedSlotQuery else regexQuery).trim()
            val isExplicitYouTube = matchedIntent == "play_youtube" ||
                targetApp == "youtube" ||
                (cleanQuery.contains("youtube") && !cleanQuery.contains("youtube music"))
            val isSearchAction = Regex("\\bsearch\\b").containsMatchIn(cleanQuery) &&
                !cleanQuery.contains("play ") && !cleanQuery.contains("watch ")
            if (mediaQuery.isNotEmpty()) {
                val mediaTool = ToolRegistry.get("media_control")
                if (mediaTool != null) {
                    if (isExplicitYouTube && isSearchAction) {
                        _agentStatusFlow.emit("Searching YouTube for $mediaQuery...")
                        val result = mediaTool.execute(JsonObject().apply {
                            addProperty("action", "search_youtube")
                            addProperty("query", mediaQuery)
                        })
                        DialogueStateTracker.record("media", "on")
                        return toolResult(result)
                    } else {
                        val app = if (isExplicitYouTube) "youtube" else "youtube music"
                        _agentStatusFlow.emit("Playing $mediaQuery on ${if (app == "youtube") "YouTube" else "YouTube Music"}...")
                        val result = mediaTool.execute(JsonObject().apply {
                            addProperty("action", "play_search")
                            addProperty("query", mediaQuery)
                            addProperty("app", app)
                        })
                        DialogueStateTracker.record("media", "on")
                        return toolResult(result)
                    }
                }
            }
        }

        return null
    }

    private suspend fun handleNotesAndPreferences(
        cleanQuery: String,
        matchedIntent: String,
        preprocessed: PreprocessedInput,
        nluSlots: Map<String, String>,
        confidence: Float
    ): QueryResult? {
        val isNoteDelete = (matchedIntent == "notes_delete" && confidence > 0.6f) ||
                Regex("\\b(delete|clear|remove)\\b.*\\bnotes?\\b").containsMatchIn(cleanQuery) ||
                cleanQuery.contains("delete note") ||
                cleanQuery.contains("remove note") ||
                cleanQuery.contains("delete my note") ||
                cleanQuery.contains("clear note")
        if (isNoteDelete) {
            val notesTool = ToolRegistry.get("notes_control")
            if (notesTool != null) {
                when {
                    cleanQuery.contains("all") || cleanQuery.contains("every") -> {
                        _agentStatusFlow.emit("Deleting all notes...")
                        val result = notesTool.execute(JsonObject().apply { addProperty("action", "delete_all") })
                        return toolResult(result)
                    }
                    cleanQuery.contains("last note") || cleanQuery.contains("latest note") -> {
                        _agentStatusFlow.emit("Deleting latest note...")
                        val result = notesTool.execute(JsonObject().apply { addProperty("action", "delete_last") })
                        return toolResult(result)
                    }
                    else -> {
                        val idMatch = NOTES_ID_REGEX.find(cleanQuery)
                        if (idMatch != null) {
                            val id = idMatch.groupValues[1].toLong()
                            _agentStatusFlow.emit("Deleting note $id...")
                            val result = notesTool.execute(JsonObject().apply {
                                addProperty("action", "delete")
                                addProperty("note_id", id)
                            })
                            return toolResult(result)
                        }
                        val keyword = cleanQuery
                            .replace(Regex("(?i)^(?:please|can you|could you|friday)\\s+"), "")
                            .replace(Regex("(?i)\\b(?:delete|clear|remove)\\s+(?:my\\s+|the\\s+)?notes?\\s*(?:about|for|on|with)?\\s*"), "")
                            .replace(Regex("[.!?]$"), "")
                            .trim()
                        if (keyword.isNotEmpty()) {
                            _agentStatusFlow.emit("Deleting note matching '$keyword'...")
                            val result = notesTool.execute(JsonObject().apply {
                                addProperty("action", "delete")
                                addProperty("query", keyword)
                            })
                            return toolResult(result)
                        }
                    }
                }
            }
        }

        val isNoteCreate = (matchedIntent == "notes_create" && confidence > 0.7f ||
                cleanQuery.startsWith("note ") ||
                cleanQuery.contains("save note") || cleanQuery.contains("note down") ||
                cleanQuery.startsWith("take a note")) &&
                !cleanQuery.contains("remind") &&
                !isNoteDelete &&
                matchedIntent != "set_reminder" &&
                matchedIntent != "notes_delete"
        if (isNoteCreate) {
            val content = nluSlots["NOTE_CONTENT"] ?: preprocessed.originalText
                .replace(Regex("(?i)^(?:note down|save note that|take a note that|take a note|note my|note that)\\s+"), "")
                .trim()
            if (content.isNotEmpty()) {
                _agentStatusFlow.emit("Saving note...")
                val notesTool = ToolRegistry.get("notes_control")
                if (notesTool != null) {
                    val result = notesTool.execute(JsonObject().apply {
                        addProperty("action", "create")
                        addProperty("content", content)
                    })
                    return toolResult(result)
                }
            }
        }

        val isNoteUpdate = matchedIntent == "notes_update" ||
                cleanQuery.contains("update note") ||
                cleanQuery.contains("edit note") ||
                cleanQuery.contains("change note") ||
                cleanQuery.contains("modify note")
        if (isNoteUpdate) {
            val idMatch = NOTES_ID_REGEX.find(cleanQuery)
            if (idMatch != null) {
                val id = idMatch.groupValues[1].toLong()
                val newContent = preprocessed.originalText
                    .replace(Regex("(?i)^(?:update|edit|change|modify)\\s+note\\s+\\d+\\s*(?:to say|to|with|content)?\\s*"), "")
                    .trim()
                if (newContent.isNotEmpty()) {
                    _agentStatusFlow.emit("Updating note $id...")
                    val notesTool = ToolRegistry.get("notes_control")
                    if (notesTool != null) {
                        val result = notesTool.execute(JsonObject().apply {
                            addProperty("action", "update")
                            addProperty("note_id", id)
                            addProperty("content", newContent)
                        })
                        return toolResult(result)
                    }
                }
            }
        }

        val isNoteList = matchedIntent == "notes_list" && confidence > 0.7f ||
                cleanQuery.contains("my notes") || cleanQuery.contains("list notes") ||
                cleanQuery.contains("show notes") || cleanQuery.contains("tell my notes")
        if (isNoteList) {
            _agentStatusFlow.emit("Listing notes...")
            val notesTool = ToolRegistry.get("notes_control")
            if (notesTool != null) {
                val result = notesTool.execute(JsonObject().apply {
                    addProperty("action", "list")
                })
                return toolResult(result)
            }
        }

        val isNoteSearch = !isNoteDelete && (
                matchedIntent == "notes_search" && confidence > 0.6f ||
                cleanQuery.contains("search note") || cleanQuery.contains("find note") ||
                cleanQuery.contains("check note") || cleanQuery.contains("in my notes") ||
                cleanQuery.contains("from my notes")
            )
        if (isNoteSearch) {
            val searchQuery = (nluSlots["QUERY"] ?: cleanQuery
                .replace(Regex("(?i)^(?:search|find|check|look up|get)\\s+(?:notes?|my notes?)\\s*(?:for)?\\s*"), "")
                .replace(Regex("(?i)\\s+in my notes?$"), "")
                .trim()).takeIf { it.isNotEmpty() } ?: cleanQuery
            _agentStatusFlow.emit("Searching notes for '$searchQuery'...")
            val notesTool = ToolRegistry.get("notes_control")
            if (notesTool != null) {
                val result = notesTool.execute(JsonObject().apply {
                    addProperty("action", "search")
                    addProperty("query", searchQuery)
                })
                return toolResult(result)
            }
        }

        val isFollowTeam = matchedIntent == "sports_follow" ||
            Regex("(?i)(?:remember(?: that)? )?(?:i follow|follow|track|my favorite (?:cricket |football |soccer )?team is)\\s+(.+)").containsMatchIn(preprocessed.originalText)
        if (isFollowTeam) {
            val unfollowMatch = Regex("(?i)(?:unfollow|stop following)\\s+(.+)").find(preprocessed.originalText)
            if (unfollowMatch != null) {
                val teamName = unfollowMatch.groupValues[1].replace(Regex("[.!?]$"), "").trim()
                if (teamName.isNotEmpty()) {
                    com.friday.assistant.tools.search.SportsPrefs.removeTeam(context, teamName)
                    return fast("Stopped following $teamName.")
                }
            }
            val followMatch = Regex("(?i)(?:remember(?: that)? )?(?:i follow|my favorite (?:cricket |football |soccer )?team is|follow|track)\\s+(.+)").find(preprocessed.originalText)
            val rawTeam = nluSlots["QUERY"] ?: followMatch?.groupValues?.get(1)
            val teamName = rawTeam
                ?.replace(Regex("(?i)\\s+(?:scores?|to my followed teams)$"), "")
                ?.replace(Regex("[.!?]$"), "")
                ?.trim()
                .orEmpty()
            if (teamName.isNotEmpty() && !cleanQuery.contains("follow up")) {
                val isFoot = cleanQuery.contains("football") || cleanQuery.contains("soccer")
                val isCric = cleanQuery.contains("cricket")
                val hint = when {
                    isFoot -> true
                    isCric -> false
                    else -> null
                }
                val (added, sport) = com.friday.assistant.tools.search.SportsPrefs.addTeam(context, teamName, hint)
                if (added.isNotEmpty()) {
                    return fast("Got it. I've added $added to your followed $sport teams.")
                }
            }
        }

        val isRemember = matchedIntent == "remember_preference" && confidence > 0.7f ||
                cleanQuery.startsWith("remember that") || cleanQuery.startsWith("store the fact") ||
                cleanQuery.startsWith("keep in mind") || cleanQuery.contains("note that i prefer")
        if (isRemember) {
            val rememberTool = ToolRegistry.get("remember_preference") ?: ToolRegistry.get("remember")
            if (rememberTool != null) {
                val fact = nluSlots["FACT"] ?: run {
                    val factMatch = Regex("(?i)(?:remember that|store the fact that|keep in mind that|note that)\\s+(.+)").find(preprocessed.originalText)
                    factMatch?.groupValues?.get(1)?.trim() ?: preprocessed.originalText
                }
                val semanticKey = derivePreferenceKey(fact)
                _agentStatusFlow.emit("Saving preference...")
                val result = rememberTool.execute(JsonObject().apply {
                    addProperty("key", semanticKey)
                    addProperty("value", fact)
                    addProperty("text", fact)
                })
                return toolResult(result)
            }
        }

        val isProfileQuery = cleanQuery == "who am i" ||
            cleanQuery.contains("tell me about myself") ||
            cleanQuery.contains("what do you remember about me") ||
            cleanQuery.contains("what have i told you") ||
            cleanQuery.contains("my saved preferences") ||
            cleanQuery.contains("recall what you know")
        if (isProfileQuery) {
            _agentStatusFlow.emit("Recalling your profile...")
            val summary = memoryManager.getPreferencesSummary()
            return if (summary.startsWith("No user preferences")) {
                fast("I don't have any saved personal preferences yet. Tell me something to remember.")
            } else {
                fast(summary)
            }
        }

        val isRecall = matchedIntent == "recall_preference" && confidence > 0.6f ||
                cleanQuery.startsWith("what is my ") || cleanQuery.startsWith("whats my ") ||
                cleanQuery.startsWith("tell me my ") ||
                cleanQuery.startsWith("what is ") || cleanQuery.startsWith("whats ")
        if (isRecall) {
            val recallTool = ToolRegistry.get("recall_preference") ?: ToolRegistry.get("recall")
            val key = (nluSlots["QUERY"] ?: cleanQuery
                .replace(Regex("(?i)^what(?:'s|s| is)?\\s+(?:my\\s+)?"), "")
                .replace("?", "")
                .trim()).takeIf { it.isNotEmpty() } ?: "profile"

            _agentStatusFlow.emit("Recalling...")
            if (recallTool != null) {
                val result = recallTool.execute(JsonObject().apply {
                    addProperty("key", key)
                })
                if (result.success && !result.data.contains("do not have any memory")) {
                    return toolResult(result)
                }
            }

            // Cross-search notes (e.g. for "what is metro balance")
            val notesTool = ToolRegistry.get("notes_control")
            if (notesTool != null) {
                val noteRes = notesTool.execute(JsonObject().apply {
                    addProperty("action", "search")
                    addProperty("query", key)
                })
                if (noteRes.success && !noteRes.data.startsWith("No notes found") && !noteRes.data.startsWith("You do not have")) {
                    return toolResult(noteRes)
                }
            }
        }

        return null
    }

    private suspend fun handleAppsAndNavigation(
        cleanQuery: String,
        matchedIntent: String,
        preprocessed: PreprocessedInput,
        nluSlots: Map<String, String>,
        confidence: Float
    ): QueryResult? {
        val isNavigateTo = matchedIntent == "navigate_to" && confidence > 0.7f ||
                NAV_NAVIGATE_REGEX.containsMatchIn(cleanQuery) ||
                NAV_DIRECTIONS_REGEX.containsMatchIn(cleanQuery)
        if (isNavigateTo) {
            var destination = nluSlots["DESTINATION"] ?: ""
            if (destination.isEmpty()) {
                for (p in NAV_PATTERNS) {
                    val match = p.find(preprocessed.originalText)
                    if (match != null) {
                        destination = match.groupValues[1].trim()
                        break
                    }
                }
            }
            if (destination.isEmpty()) {
                destination = cleanQuery.replace("navigate", "").replace("to", "").replace("directions", "").replace("show", "").trim()
            }
            
            if (destination.isNotEmpty()) {
                _agentStatusFlow.emit("Navigating to $destination...")
                val locationTool = ToolRegistry.get("location_control")
                if (locationTool != null) {
                    val result = locationTool.execute(JsonObject().apply {
                        addProperty("action", "navigate")
                        addProperty("destination", destination)
                    })
                    return toolResult(result)
                }
            }
        }

        val isOpenFiles = matchedIntent == "open_files" ||
                cleanQuery.contains("open my files") || cleanQuery.contains("open file manager") ||
                cleanQuery.contains("show downloads") || cleanQuery.contains("browse documents") ||
                cleanQuery.contains("show my photos") || cleanQuery.contains("browse my files")
        if (isOpenFiles) {
            _agentStatusFlow.emit("Opening file manager...")
            return try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    type = "resource/folder"
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                fast("Opening file manager.")
            } catch (e: Exception) {
                val tool = ToolRegistry.get("app_launcher")
                if (tool != null) {
                    val result = tool.execute(JsonObject().apply { addProperty("app_name", "files") })
                    if (result.success) return fast(result.data)
                }
                QueryResult("Could not open file manager.", true)
            }
        }

        val isLaunchApp = (matchedIntent == "open_app" && confidence > 0.7f ||
                cleanQuery.contains("open ") || cleanQuery.contains("launch ") ||
                cleanQuery.contains("go to ") || cleanQuery.contains("open up ")) &&
            !cleanQuery.contains("play ") && !cleanQuery.contains("listen to") &&
            !Regex("\\bsearch\\b").containsMatchIn(cleanQuery) &&
            matchedIntent != "play_media" && matchedIntent != "play_spotify" && matchedIntent != "play_youtube"
        if (isLaunchApp) {
            var appName = nluSlots["APP"] ?: EntityExtractor.extractLaunchAppName(preprocessed.originalText)
            if (appName.isEmpty() && matchedIntent == "open_app" && confidence > 0.7f) {
                appName = cleanQuery.replace("please", "").replace("can you", "").replace("could you", "").trim()
            }
            if (appName.startsWith("the ")) appName = appName.substring(4).trim()
            if (appName.isNotEmpty()) {
                _agentStatusFlow.emit("Opening $appName...")
                val tool = ToolRegistry.get("app_launcher")
                if (tool != null) {
                    val result = tool.execute(JsonObject().apply {
                        addProperty("app_name", appName)
                    })
                    if (result.success || cleanQuery.startsWith("open ") || cleanQuery.startsWith("launch ") || matchedIntent == "open_app") {
                        return fast(result.data)
                    }
                }
            }
        }

        val hasSearchKeyword = Regex("\\bsearch\\b").containsMatchIn(cleanQuery)
        val isSearchReddit = (hasSearchKeyword && cleanQuery.contains("reddit")) ||
                cleanQuery.contains("on reddit") || cleanQuery.contains("reddit search")
        if (isSearchReddit) {
            var searchPhrase = nluSlots["QUERY"]
            if (searchPhrase.isNullOrBlank()) {
                val match = REDDIT_REGEX.matchEntire(cleanQuery)
                searchPhrase = match?.groupValues?.get(1)?.replace("search", "")?.replace("for", "")?.trim()
            }
            if (searchPhrase.isNullOrBlank()) searchPhrase = preprocessed.originalText

            _agentStatusFlow.emit("Searching on Reddit...")
            return try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    data = Uri.parse("https://www.reddit.com/search/?q=" + java.net.URLEncoder.encode(searchPhrase, "UTF-8"))
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                fast("Searching for '$searchPhrase' on Reddit.")
            } catch (e: Exception) {
                QueryResult("Failed to open Reddit search.", true)
            }
        }

        // Strict Search Lock: ONLY trigger web/Google search when explicit 'search' keyword was spoken
        val isSearchGoogle = hasSearchKeyword && (
                matchedIntent == "search_google" || matchedIntent == "web_search" ||
                cleanQuery.contains("search google") || cleanQuery.contains("search on google") ||
                cleanQuery.contains("search the web") || cleanQuery.contains("search for ") ||
                cleanQuery.startsWith("search ") || Regex("\\bsearch\\b").containsMatchIn(cleanQuery)
            )
        if (isSearchGoogle) {
            var searchPhrase = nluSlots["QUERY"]
            if (searchPhrase.isNullOrBlank()) {
                searchPhrase = cleanQuery
                    .replace(Regex("(?i)^(?:google|search on google for|search on google|search google for|search google|search the web for|search for|search)\\s+"), "")
                    .replace(Regex("(?i)\\s+on\\s+google$"), "")
                    .replace(Regex("(?i)\\s+google$"), "")
                    .trim()
            }
            if (searchPhrase.isEmpty()) searchPhrase = preprocessed.originalText
            _agentStatusFlow.emit("Searching Google...")
            return try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    data = Uri.parse("https://www.google.com/search?q=" + java.net.URLEncoder.encode(searchPhrase, "UTF-8"))
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                fast("Searching Google for '$searchPhrase'.")
            } catch (e: Exception) {
                QueryResult("Failed to open Google search.", true)
            }
        }

        return null
    }

    private suspend fun handleRoutines(cleanQuery: String, originalQuery: String): QueryResult? {
        val parsedCreate = RoutineManager.parseRoutineCommand(originalQuery)
        if (parsedCreate != null) {
            val dao = FridayApplication.database.dao()
            val json = RoutineManager.serializeSteps(parsedCreate.steps)
            withContext(Dispatchers.IO) {
                dao.insertRoutine(
                    com.friday.assistant.core.db.RoutineEntity(
                        triggerPhrase = parsedCreate.triggerPhrase,
                        actionSequenceJson = json
                    )
                )
            }
            return fast("Saved routine '${parsedCreate.triggerPhrase}' with ${parsedCreate.steps.size} steps.")
        }

        val dao = FridayApplication.database.dao()
        val matched = withContext(Dispatchers.IO) { RoutineManager.findMatchingRoutine(cleanQuery, dao) }
            ?: return null
        val steps = RoutineManager.parseStepList(matched.actionSequenceJson)
        if (steps.isEmpty()) return null

        _agentStatusFlow.emit("Running ${matched.triggerPhrase} routine...")
        val results = mutableListOf<String>()
        var shouldDismiss = false
        for (step in steps) {
            val res = processQuery(step, routineDepth = 1)
            results.add(res.message)
            if (res.shouldDismissOverlay) shouldDismiss = true
        }
        withContext(Dispatchers.IO) { dao.recordRoutineUsage(matched.id) }
        return QueryResult(results.joinToString(" "), isFastTool = true, shouldDismissOverlay = shouldDismiss)
    }

    internal fun derivePreferenceKey(fact: String): String {
        val lower = fact.lowercase()
        val beforeIs = Regex("(?i)^(?:my\\s+)?([a-z0-9' ]{2,28})\\s+(?:is|are)\\s+").find(lower)
        if (beforeIs != null) {
            val slug = beforeIs.groupValues[1].trim().replace(Regex("[^a-z0-9]+"), "_").trim('_')
            if (slug.isNotEmpty()) return slug
        }
        val words = lower.replace(Regex("[^a-z0-9 ]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length > 2 && it !in setOf("the", "that", "prefer", "like", "love", "remember", "fact") }
            .take(3)
        return if (words.isNotEmpty()) words.joinToString("_") else "preference_${fact.hashCode().toUInt()}"
    }

    internal fun isSportsScoreQuery(cleanQuery: String): Boolean {
        val followedTeams = com.friday.assistant.tools.search.SportsPrefs.getAllFollowedTeams(context)
        val mentionsFollowedTeam = followedTeams.any { team ->
            Regex("\\b${Regex.escape(team.lowercase())}\\b").containsMatchIn(cleanQuery)
        }
        val hasScoreWord = cleanQuery.contains("score") || cleanQuery.contains("scores") ||
            cleanQuery.contains("match") || cleanQuery.contains("winning") ||
            cleanQuery.contains("did ") && cleanQuery.contains(" win") ||
            cleanQuery.contains("cricket update") || cleanQuery.contains("live cricket")
        val hasSportKeyword = cleanQuery.contains("cricket") || cleanQuery.contains("football") ||
            cleanQuery.contains("soccer") || cleanQuery.contains("ipl") ||
            cleanQuery.contains("la liga") || cleanQuery.contains("champions league") ||
            cleanQuery.contains("premier league") || cleanQuery.contains("real madrid") ||
            cleanQuery.contains("barcelona") || cleanQuery.contains("india")

        if (cleanQuery.contains("read briefing") || cleanQuery.contains("open briefing")) return false
        return (hasScoreWord && (hasSportKeyword || mentionsFollowedTeam || cleanQuery == "what is the score" || cleanQuery == "whats the score" || cleanQuery == "what's the score")) ||
            cleanQuery.contains("cricket score") || cleanQuery.contains("football score") ||
            cleanQuery.contains("real madrid score") || cleanQuery.contains("india score")
    }

    private suspend fun handleSportsScores(originalQuery: String): QueryResult? {
        _agentStatusFlow.emit("Checking live scores...")
        val tool = ToolRegistry.get("sports_score") ?: return null
        val result = tool.execute(JsonObject().apply {
            addProperty("query", originalQuery)
        })
        return if (result.success) fast(result.data) else QueryResult(result.data, true)
    }

    private fun fast(msg: String, domain: String? = null, action: String? = null): QueryResult {
        if (domain != null) DialogueStateTracker.record(domain, action)
        return QueryResult(msg, true)
    }

    private fun toolResult(result: com.friday.assistant.tools.ToolResult, domain: String? = null, action: String? = null): QueryResult {
        if (result.success && domain != null) DialogueStateTracker.record(domain, action)
        return QueryResult(result.data, true)
    }

    private fun sanitizeResponse(raw: String): String {
        var clean = raw
            .replace("<|im_end|>", "")
            .replace("<|im_start|>", "")
            .trim()

        if (clean.startsWith("```") && clean.endsWith("```")) {
            clean = clean.substringAfter("\n").substringBeforeLast("```").trim()
        }
        
        return removeEmojis(clean)
    }

    private fun removeEmojis(text: String): String {
        return text.replace(EMOJI_REGEX, "").trim()
    }

    fun clearMemory() {
        memoryManager.clearWorkingMemory()
        DialogueStateTracker.clear()
    }
}
