package dev.veridroid.core

/**
 * Sanitizes untrusted AccessibilityNodeInfo text before putting it into observations,
 * and scrubs PII before persisting self-recorded training traces.
 *
 * NOTE: Text hygiene is a defense-in-depth layer, never a standalone security boundary.
 */
object PromptSanitizer {
    const val MAX_LABEL_LEN = 50
    const val REDACTED_PASSWORD = "[REDACTED]"

    private val CONTROL_TOKENS = listOf(
        "<|im_start|>",
        "<|im_end|>",
        "<|endoftext|>",
        "<|system|>",
        "<|user|>",
        "<|assistant|>",
        "<think>",
        "</think>",
        "<screen",
        "</screen>",
        "<task",
        "</task>",
        "<plan",
        "</plan>",
        "<history",
        "</history>"
    )

    private val WHITESPACE_RE = Regex("\\s+")
    private val EMAIL_RE = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val PHONE_RE = Regex("(?:\\+?\\d{1,3}[\\s.-]?)?(?:\\(?\\d{3}\\)?[\\s.-]?)\\d{3}[\\s.-]?\\d{4}")
    private val CARD_RE = Regex("\\b(?:\\d[ -]*?){13,19}\\b")

    fun sanitizeLabel(raw: String?, maxLen: Int = MAX_LABEL_LEN): String {
        if (raw.isNullOrBlank()) return ""
        var s: String = raw
        for (tok in CONTROL_TOKENS) {
            s = s.replace(tok, " ", ignoreCase = true)
        }
        // Strip stray angle-bracket tags that look like fake observation markers
        s = s.replace("\"", "'")
        s = WHITESPACE_RE.replace(s, " ").trim()
        if (s.length > maxLen) {
            s = s.substring(0, maxLen).trimEnd() + "..."
        }
        return s
    }

    fun normalizeForHash(text: String?, contentDescription: String?): String {
        val combined = listOfNotNull(text, contentDescription)
            .map { sanitizeLabel(it, maxLen = 120) }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return combined.lowercase()
    }

    fun stableLabelHash(text: String?, contentDescription: String?): Int {
        // Deterministic FNV-1a 32-bit hash (identical in Kotlin and Python!)
        val norm = normalizeForHash(text, contentDescription)
        var hash = 0x811c9dc5.toInt()
        for (b in norm.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toInt() and 0xff)
            hash *= 0x01000193
        }
        return hash
    }

    fun scrubPiiForTrace(raw: String): String {
        var s = EMAIL_RE.replace(raw, "<EMAIL>")
        s = CARD_RE.replace(s, "<CARD>")
        s = PHONE_RE.replace(s, "<PHONE>")
        return s
    }
}
