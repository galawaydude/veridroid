package dev.veridroid.core

/**
 * Deterministic <5ms fast-path router for unambiguous, low-risk Android Intents.
 * Avoids waking the local 2B LLM for clear 1-shot commands (alarms, timers, settings,
 * maps navigation, web search, camera). Anything ambiguous, conversational, sensitive,
 * or multi-step returns `null` and falls straight through to the local LLM + GBNF loop.
 */
object FastPathIntentRouter {

    private val ALARM_RE = Regex(
        """^(?:please\s+)?(?:set|create|add)\s+(?:an?\s+)?alarm\s+(?:for|at)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)?(?:\s+(?:labeled|called|named|for)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )

    private val TIMER_RE = Regex(
        """^(?:please\s+)?(?:set|start)\s+(?:a\s+)?(\d{1,4})\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)\s+timer(?:\s+(?:for|labeled|called)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )

    private val TIMER_ALT_RE = Regex(
        """^(?:please\s+)?(?:set|start)\s+(?:a\s+)?timer\s+(?:for\s+)?(\d{1,4})\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)(?:\s+(?:for|labeled|called)\s+(.+))?$""",
        RegexOption.IGNORE_CASE
    )

    private val NAV_RE = Regex(
        """^(?:please\s+)?(?:navigate|directions|take me)\s+to\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val MAP_SEARCH_RE = Regex(
        """^(?:please\s+)?(?:search\s+(?:google\s+)?maps\s+for|find\s+on\s+maps)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val WEB_SEARCH_RE = Regex(
        """^(?:please\s+)?(?:search(?:\s+the\s+web|\s+google)?\s+for|google)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns a pair of (IntentCall, isTerminalOneShot) if the user goal unambiguously maps
     * to a standard catalog intent, or null to delegate to the on-device LLM.
     */
    fun tryMatch(userGoal: String): Pair<AgentAction.IntentCall, Boolean>? {
        val g = userGoal.trim().trimEnd('.', '!', '?')
        if (g.isEmpty()) return null
        val lower = g.lowercase()

        // 1. Alarms
        ALARM_RE.matchEntire(g)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3].lowercase()
            val label = m.groupValues[4].trim()
            val hour = normalizeHour(rawHour, ampm) ?: return null
            if (minute !in 0..59) return null
            val args = LinkedHashMap<String, Any>()
            args["hour"] = hour
            args["minute"] = minute
            if (label.isNotEmpty()) args["label"] = label.take(60)
            return AgentAction.IntentCall("fast-path set_alarm", "set_alarm", args, "low") to true
        }

        if (lower in setOf("show alarms", "show my alarms", "open alarms")) {
            return AgentAction.IntentCall("fast-path show_alarms", "show_alarms", emptyMap(), "low") to true
        }

        // 2. Timers
        (TIMER_RE.matchEntire(g) ?: TIMER_ALT_RE.matchEntire(g))?.let { m ->
            val amount = m.groupValues[1].toIntOrNull() ?: return null
            val unit = m.groupValues[2].lowercase()
            val label = m.groupValues[3].trim()
            val seconds = when {
                unit.startsWith("h") -> amount * 3600
                unit.startsWith("m") -> amount * 60
                else -> amount
            }
            if (seconds !in 1..86400) return null
            val args = LinkedHashMap<String, Any>()
            args["seconds"] = seconds
            if (label.isNotEmpty()) args["label"] = label.take(60)
            return AgentAction.IntentCall("fast-path set_timer", "set_timer", args, "low") to true
        }

        // 3. Settings shortcuts
        when (lower) {
            "open wifi settings", "open wi-fi settings", "wifi settings", "wi-fi settings" ->
                return AgentAction.IntentCall("fast-path wifi settings", "open_wifi_settings", emptyMap(), "low") to true
            "open bluetooth settings", "bluetooth settings" ->
                return AgentAction.IntentCall("fast-path bluetooth settings", "open_bluetooth_settings", emptyMap(), "low") to true
            "open display settings", "display settings" ->
                return AgentAction.IntentCall("fast-path display settings", "open_display_settings", emptyMap(), "low") to true
            "open sound settings", "sound settings" ->
                return AgentAction.IntentCall("fast-path sound settings", "open_sound_settings", emptyMap(), "low") to true
            "open camera", "take a photo", "open the camera" ->
                return AgentAction.IntentCall("fast-path camera", "open_camera", emptyMap(), "low") to true
        }

        // 4. Maps & Web search
        NAV_RE.matchEntire(g)?.let { m ->
            val dest = m.groupValues[1].trim()
            if (dest.isNotEmpty()) {
                return AgentAction.IntentCall("fast-path map_navigate", "map_navigate", mapOf("destination" to dest.take(100)), "low") to true
            }
        }
        MAP_SEARCH_RE.matchEntire(g)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotEmpty()) {
                return AgentAction.IntentCall("fast-path map_search", "map_search", mapOf("query" to q.take(100)), "low") to true
            }
        }
        WEB_SEARCH_RE.matchEntire(g)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotEmpty()) {
                return AgentAction.IntentCall("fast-path web_search", "web_search", mapOf("query" to q.take(100)), "low") to true
            }
        }

        return null
    }

    private fun normalizeHour(raw: Int, ampm: String): Int? = when (ampm) {
        "am" -> if (raw in 1..12) (if (raw == 12) 0 else raw) else null
        "pm" -> if (raw in 1..12) (if (raw == 12) 12 else raw + 12) else null
        "" -> if (raw in 0..23) raw else null
        else -> null
    }
}
