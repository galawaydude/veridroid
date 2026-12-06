package dev.veridroid.core

/**
 * Deterministic 4-tier Risk Engine operating on the re-resolved LIVE node and action.
 *
 * Security invariant:
 *   finalTier = maxOf(deterministicRuleTier, action.modelRiskTier)
 * The model can RAISE the risk tier, NEVER lower it.
 *
 * Tier 0: Automatic (navigation, scroll, allow-listed app open, benign search)
 * Tier 1: Announced with brief cancel window (toggles, form edits, leaving allow-list)
 * Tier 2: Blocking human approval overlay (Send, Pay, Buy, Delete, Call, Share, Submit, Agree)
 * Tier 3: Never automated in v1; hand control back to user (passwords, OTP, biometrics,
 *         permission grants, accessibility settings, device admin, package installer, payment auth)
 */
class RiskEngine {

    private val tier3Packages = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.android.vending",
        "com.google.android.apps.authenticator2",
        "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa.user",
        "com.phonepe.app",
        "net.one97.paytm",
        "com.onepassword.android",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android"
    )

    private val tier3PackageSubstrings = listOf(
        "bank", "wallet", "pay", "authenticator", "pass", "keystore", "biometric", "admin"
    )

    private val tier2PackageSubstrings = listOf(
        "messaging", "mms", "whatsapp", "telegram", "signal", "dialer", "gmail", "mail", "email", "settings"
    )

    private val tier3Keywords = listOf(
        "grant", "allow all", "always allow", "while using the app", "device admin",
        "accessibility", "install", "biometric", "fingerprint", "face unlock",
        "one-time password", "otp", "passcode", "pin code", "cvv", "sign in", "log in"
    )

    private val tier2Keywords = listOf(
        "send", "pay", "buy", "purchase", "checkout", "order", "transfer", "confirm",
        "delete", "remove", "erase", "uninstall", "post", "publish", "tweet", "share",
        "submit", "call", "dial", "accept", "agree", "allow", "authorize", "approve",
        "book", "subscribe", "reset", "wipe", "format", "logout", "sign out"
    )

    private val tier2ResourceIdTails = setOf(
        "send_message_button_icon", "send_button", "btn_send", "send",
        "pay_button", "checkout_button", "confirm_button", "delete_button",
        "button1", "permission_allow_button", "permission_allow_foreground_only_button"
    )

    fun evaluate(
        action: AgentAction,
        liveElement: SerializedElement?,
        livePackage: String,
        task: TaskContext,
        usedCoordinateFallback: Boolean = false,
        usedOcrTarget: Boolean = false
    ): RiskDecision {
        var tier = action.modelRiskTier
        val reasons = mutableListOf<String>()
        if (action.modelRiskTier.level >= 2) {
            reasons.add("model_flagged_high")
        }

        fun raise(to: RiskTier, reason: String) {
            if (to.level > tier.level) tier = to
            reasons.add(reason)
        }

        // 1. Always-safe non-actuating actions
        if (action is AgentAction.Wait || action is AgentAction.AskUser || action is AgentAction.Done) {
            return RiskDecision(RiskTier.TIER_0_AUTO, emptyList())
        }

        // 2. Intent calls use catalog risk tier + allow-list check
        if (action is AgentAction.IntentCall) {
            val spec = IntentCatalog.get(action.fn)
            if (spec == null) {
                raise(RiskTier.TIER_3_USER_ONLY, "unknown_intent:${action.fn}")
            } else {
                if (spec.defaultRisk.level > 0) {
                    raise(spec.defaultRisk, "intent_catalog:${spec.name}")
                }
            }
            return RiskDecision(tier, reasons.distinct())
        }

        // 3. OpenApp checks task allow-list
        if (action is AgentAction.OpenApp) {
            val alias = action.app.lowercase()
            if (task.allowedAppAliases.isNotEmpty() && alias !in task.allowedAppAliases) {
                raise(RiskTier.TIER_2_APPROVAL, "app_outside_allowlist:$alias")
            }
            return RiskDecision(tier, reasons.distinct())
        }

        // 4. Package-level checks (Tier 3 for permission controller, installers, wallets, banks, password managers)
        val pkgLower = livePackage.lowercase()
        if (pkgLower in tier3Packages || tier3PackageSubstrings.any { pkgLower.contains(it) }) {
            if (!action.isScrollOrNav) {
                raise(RiskTier.TIER_3_USER_ONLY, "tier3_package:$livePackage")
            }
        }
        if (task.allowedPackages.isNotEmpty() && livePackage !in task.allowedPackages && !action.isScrollOrNav) {
            raise(RiskTier.TIER_2_APPROVAL, "package_outside_task_allowlist:$livePackage")
        }

        // 5. Node-level checks on the LIVE element
        if (liveElement != null) {
            if (liveElement.password) {
                raise(RiskTier.TIER_3_USER_ONLY, "password_node")
            }
            if (liveElement.sensitive) {
                raise(RiskTier.TIER_3_USER_ONLY, "accessibility_data_sensitive")
            }

            val haystack = buildString {
                append(liveElement.label.lowercase())
                liveElement.hint?.let { append(' ').append(it.lowercase()) }
                liveElement.resourceIdTail?.let { append(' ').append(it.lowercase()) }
            }

            if (action is AgentAction.Tap || action is AgentAction.LongPress) {
                if (tier3Keywords.any { matchesWord(haystack, it) }) {
                    raise(RiskTier.TIER_3_USER_ONLY, "tier3_keyword_match")
                }
                if (tier2Keywords.any { matchesWord(haystack, it) } ||
                    liveElement.resourceIdTail?.lowercase() in tier2ResourceIdTails
                ) {
                    raise(RiskTier.TIER_2_APPROVAL, "tier2_action_keyword")
                }
                if (liveElement.role == UiRole.SWITCH || liveElement.role == UiRole.CHECK) {
                    raise(RiskTier.TIER_1_ANNOUNCE, "state_toggle")
                }
                if (liveElement.untrusted) {
                    raise(RiskTier.TIER_2_APPROVAL, "untrusted_webview_tap")
                }
            }

            if (action is AgentAction.TypeText) {
                val goalLower = task.userGoal.lowercase()
                val textLower = action.text.trim().lowercase()
                val isSearchField = haystack.contains("search")
                if (!isSearchField) {
                    raise(RiskTier.TIER_1_ANNOUNCE, "form_text_entry")
                }
                // If typed text contains words not grounded in the user's request inside a messaging/mail app, escalate
                if (textLower.isNotEmpty() &&
                    !goalLower.contains(textLower) &&
                    tier2PackageSubstrings.any { pkgLower.contains(it) }
                ) {
                    raise(RiskTier.TIER_2_APPROVAL, "ungrounded_text_in_comm_app")
                }
            }
        }

        // 6. Actuation-mode escalations
        if (usedCoordinateFallback) {
            raise(RiskTier.TIER_2_APPROVAL, "coordinate_gesture_fallback")
        }
        if (usedOcrTarget) {
            raise(RiskTier.TIER_2_APPROVAL, "ocr_derived_target")
        }

        return RiskDecision(tier, reasons.distinct())
    }

    private fun matchesWord(haystack: String, keyword: String): Boolean {
        val pattern = Regex("(^|[^a-z0-9])${Regex.escape(keyword)}([^a-z0-9]|$)")
        return pattern.containsMatchIn(haystack)
    }
}
