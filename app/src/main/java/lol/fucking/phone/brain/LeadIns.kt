package lol.fucking.phone.brain

/**
 * What the app says when a lookup tool is still running a moment after it starts, so the user
 * hears something right away instead of silence (Gemini talks within a second). Only lookups get
 * one: actions (texting, calling, timers, music) stay quiet and report when done, like Gemini.
 */
internal object LeadIns {
    /** How long a tool may run before the lead-in is spoken. Fast tools finish first and stay silent. */
    const val AFTER_MS = 400L

    private val phrases = mapOf(
        "read_texts" to "Checking your texts.",
        "list_texts" to "Checking your texts.",
        "read_notifications" to "Checking your notifications.",
        "get_events" to "Checking your calendar.",
        "list_reminders" to "Checking your reminders.",
        "recent_calls" to "Checking your calls.",
        "list_notes" to "Checking your notes.",
        "search_notes" to "Checking your notes.",
        "weather" to "Checking the weather.",
        "search_web" to "Looking that up.",
        "where_am_i" to "Finding where you are.",
        "find_photos" to "Looking through your photos.",
        "look_at_photo" to "Taking a look.",
        "look_at_text_photo" to "Taking a look.",
        "look_at_screen" to "Taking a look.",
        "look_through_camera" to "Taking a look.",
    )

    /**
     * The lead-in for a tool call, or null. A confirmed send gets "Sending." so a yes isn't met with
     * seconds of silence while the text goes out; drafts are instant and stay quiet.
     */
    fun phraseFor(toolName: String, inputJson: String = "{}"): String? {
        if (toolName == "send_text" || toolName == "send_photo" || toolName == "reply_to_notification") {
            val confirmed = runCatching { org.json.JSONObject(inputJson).optBoolean("confirmed", false) }.getOrDefault(false)
            return if (confirmed) "Sending." else null
        }
        return phrases[toolName]
    }
}
