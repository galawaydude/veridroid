package dev.veridroid.core

enum class ArgType {
    STRING,
    INT,
    HOUR,
    MINUTE,
    BOOL
}

data class IntentArgSpec(
    val name: String,
    val type: ArgType,
    val required: Boolean = true
)

data class IntentFunctionSpec(
    val name: String,
    val androidAction: String,
    val description: String,
    val args: List<IntentArgSpec>,
    val defaultRisk: RiskTier,
    val targetPackages: Set<String> = emptySet()
)

/**
 * Curated Android Intent & Deep-Link catalog (seeded from DroidCall's standard Android intents
 * plus verified common deep links). No arbitrary URIs or free-form intents are allowed.
 */
object IntentCatalog {
    val functions: List<IntentFunctionSpec> = listOf(
        // --- Scheduling (Tier 0 / Tier 1) ---
        IntentFunctionSpec(
            name = "set_alarm",
            androidAction = "android.intent.action.SET_ALARM",
            description = "Create an alarm at hour:minute with optional label",
            args = listOf(
                IntentArgSpec("hour", ArgType.HOUR),
                IntentArgSpec("minute", ArgType.MINUTE),
                IntentArgSpec("label", ArgType.STRING, required = false)
            ),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "set_timer",
            androidAction = "android.intent.action.SET_TIMER",
            description = "Start a countdown timer in seconds",
            args = listOf(
                IntentArgSpec("seconds", ArgType.INT),
                IntentArgSpec("label", ArgType.STRING, required = false)
            ),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "show_alarms",
            androidAction = "android.intent.action.SHOW_ALARMS",
            description = "Open the list of configured alarms",
            args = emptyList(),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "insert_calendar_event",
            androidAction = "android.intent.action.INSERT",
            description = "Open calendar event composer",
            args = listOf(
                IntentArgSpec("title", ArgType.STRING),
                IntentArgSpec("location", ArgType.STRING, required = false)
            ),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),

        // --- Messaging & Communication (Tier 1 compose, Tier 2 send/call) ---
        IntentFunctionSpec(
            name = "sms_compose",
            androidAction = "android.intent.action.SENDTO",
            description = "Open SMS composer prefilled for recipient (does not auto-send)",
            args = listOf(
                IntentArgSpec("to", ArgType.STRING),
                IntentArgSpec("body", ArgType.STRING, required = false)
            ),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),
        IntentFunctionSpec(
            name = "email_compose",
            androidAction = "android.intent.action.SENDTO",
            description = "Open email composer prefilled with recipient, subject, body",
            args = listOf(
                IntentArgSpec("to", ArgType.STRING),
                IntentArgSpec("subject", ArgType.STRING, required = false),
                IntentArgSpec("body", ArgType.STRING, required = false)
            ),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),
        IntentFunctionSpec(
            name = "dial_number",
            androidAction = "android.intent.action.DIAL",
            description = "Open dialer prefilled with phone number (does not place call)",
            args = listOf(IntentArgSpec("phone", ArgType.STRING)),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),
        IntentFunctionSpec(
            name = "call_number",
            androidAction = "android.intent.action.CALL",
            description = "Place a direct phone call (requires Tier 2 approval)",
            args = listOf(IntentArgSpec("phone", ArgType.STRING)),
            defaultRisk = RiskTier.TIER_2_APPROVAL
        ),
        IntentFunctionSpec(
            name = "add_contact",
            androidAction = "android.intent.action.INSERT",
            description = "Open Add Contact form with name and phone/email",
            args = listOf(
                IntentArgSpec("name", ArgType.STRING),
                IntentArgSpec("phone", ArgType.STRING, required = false)
            ),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),

        // --- Search, Maps & Navigation (Tier 0) ---
        IntentFunctionSpec(
            name = "web_search",
            androidAction = "android.intent.action.WEB_SEARCH",
            description = "Search the web using default browser/search app",
            args = listOf(IntentArgSpec("query", ArgType.STRING)),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "map_search",
            androidAction = "android.intent.action.VIEW",
            description = "Search a place or address in Maps via geo: URI",
            args = listOf(IntentArgSpec("query", ArgType.STRING)),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "map_navigate",
            androidAction = "android.intent.action.VIEW",
            description = "Start turn-by-turn navigation to destination",
            args = listOf(IntentArgSpec("destination", ArgType.STRING)),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),

        // --- Media, Camera & Notes (Tier 0) ---
        IntentFunctionSpec(
            name = "open_camera",
            androidAction = "android.media.action.STILL_IMAGE_CAMERA",
            description = "Open camera in photo mode",
            args = emptyList(),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "media_search",
            androidAction = "android.media.action.MEDIA_PLAY_FROM_SEARCH",
            description = "Search/play music or media query",
            args = listOf(IntentArgSpec("query", ArgType.STRING)),
            defaultRisk = RiskTier.TIER_0_AUTO
        ),
        IntentFunctionSpec(
            name = "create_note",
            androidAction = "com.google.android.gms.actions.CREATE_NOTE",
            description = "Create a note with title and text",
            args = listOf(
                IntentArgSpec("title", ArgType.STRING),
                IntentArgSpec("text", ArgType.STRING)
            ),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),

        // --- Settings (Read-only deep opens; changing sensitive settings is Tier 2/3) ---
        IntentFunctionSpec(
            name = "open_wifi_settings",
            androidAction = "android.settings.WIFI_SETTINGS",
            description = "Open Android Wi-Fi settings page",
            args = emptyList(),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),
        IntentFunctionSpec(
            name = "open_bluetooth_settings",
            androidAction = "android.settings.BLUETOOTH_SETTINGS",
            description = "Open Android Bluetooth settings page",
            args = emptyList(),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),
        IntentFunctionSpec(
            name = "open_display_settings",
            androidAction = "android.settings.DISPLAY_SETTINGS",
            description = "Open Android Display settings page",
            args = emptyList(),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        ),
        IntentFunctionSpec(
            name = "open_sound_settings",
            androidAction = "android.settings.SOUND_SETTINGS",
            description = "Open Android Sound settings page",
            args = emptyList(),
            defaultRisk = RiskTier.TIER_1_ANNOUNCE
        )
    )

    private val byName: Map<String, IntentFunctionSpec> = functions.associateBy { it.name }

    fun get(name: String): IntentFunctionSpec? = byName[name]

    /** Common friendly app alias -> Android package name(s) for allow-list & open_app. */
    val defaultAppAliases: Map<String, List<String>> = mapOf(
        "clock" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "messages" to listOf("com.google.android.apps.messaging", "com.android.mms"),
        "calendar" to listOf("com.google.android.calendar", "com.android.calendar"),
        "contacts" to listOf("com.google.android.contacts", "com.android.contacts"),
        "phone" to listOf("com.google.android.dialer", "com.android.dialer"),
        "maps" to listOf("com.google.android.apps.maps"),
        "chrome" to listOf("com.android.chrome"),
        "camera" to listOf("com.google.android.GoogleCamera", "com.android.camera2"),
        "settings" to listOf("com.android.settings"),
        "notes" to listOf("com.google.android.keep"),
        "gmail" to listOf("com.google.android.gm"),
        "spotify" to listOf("com.spotify.music"),
        "whatsapp" to listOf("com.whatsapp"),
        "youtube" to listOf("com.google.android.youtube")
    )
}
