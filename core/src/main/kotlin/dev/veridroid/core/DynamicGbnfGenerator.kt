package dev.veridroid.core

/**
 * Generates a per-step llama.cpp GBNF grammar by direct string templating
 * (never via json_schema, which silently drops unsupported schema constraints).
 *
 * Security invariants:
 * - Screen text is NEVER interpolated into grammar rules.
 * - Element IDs are partitioned by role: `type` only accepts editable IDs, `scroll` only scrollable IDs.
 * - Actions whose target sets are empty are omitted from the grammar.
 * - All string fields are length-bounded (`{0,120}`) to avoid grammar stalls and prompt runaway.
 */
object DynamicGbnfGenerator {

    fun generate(
        screen: SerializedScreen,
        allowedApps: Set<String>,
        allowedIntents: List<IntentFunctionSpec> = IntentCatalog.functions
    ): String {
        val clickIds = screen.clickableIds
        val editIds = screen.editableIds
        val scrollIds = screen.scrollableIds
        val safeApps = allowedApps
            .map { it.lowercase().replace(Regex("[^a-z0-9._-]"), "") }
            .filter { it.isNotEmpty() }
            .sorted()

        val alternatives = mutableListOf<String>()
        if (clickIds.isNotEmpty()) {
            alternatives.add("tap")
            alternatives.add("lpress")
        }
        if (editIds.isNotEmpty()) {
            alternatives.add("type")
        }
        if (scrollIds.isNotEmpty()) {
            alternatives.add("scroll")
        }
        if (allowedIntents.isNotEmpty()) {
            alternatives.add("intent")
        }
        if (safeApps.isNotEmpty()) {
            alternatives.add("open")
        }
        alternatives.add("wait")
        alternatives.add("nav")
        alternatives.add("ask")
        alternatives.add("done")

        val sb = StringBuilder()
        sb.appendLine("""root     ::= "{\"t\":\"" txt "\",\"a\":" action ",\"risk\":" risk "}" """)
        sb.appendLine("action   ::= ${alternatives.joinToString(" | ")}")

        if (clickIds.isNotEmpty()) {
            sb.appendLine("""tap      ::= "\"tap\",\"id\":" clickid""")
            sb.appendLine("""lpress   ::= "\"long_press\",\"id\":" clickid""")
        }
        if (editIds.isNotEmpty()) {
            sb.appendLine("""type     ::= "\"type\",\"id\":" editid ",\"text\":\"" txt "\",\"enter\":" bool""")
        }
        if (scrollIds.isNotEmpty()) {
            sb.appendLine("""scroll   ::= "\"scroll\",\"id\":" scrollid ",\"dir\":" ("\"up\"" | "\"down\"")""")
        }
        if (safeApps.isNotEmpty()) {
            sb.appendLine("""open     ::= "\"open_app\",\"app\":" app""")
        }

        sb.appendLine("""wait     ::= "\"wait\",\"ms\":" ("500" | "1000" | "2000")""")
        sb.appendLine("""nav      ::= "\"back\"" | "\"home\"" """)
        sb.appendLine("""ask      ::= "\"ask\",\"q\":\"" txt "\"" """)
        sb.appendLine("""done     ::= "\"done\",\"ok\":" bool ",\"msg\":\"" txt "\"" """)

        if (allowedIntents.isNotEmpty()) {
            val ruleNames = allowedIntents.map { "fn-${it.name.replace("_", "-")}" }
            sb.appendLine("""intent   ::= "\"intent\",\"fn\":" (${ruleNames.joinToString(" | ")})""")
            for (fn in allowedIntents) {
                val rName = "fn-${fn.name.replace("_", "-")}"
                val argsRule = buildIntentArgsGrammar(fn)
                sb.appendLine("""$rName ::= "\"${fn.name}\",\"args\":{" $argsRule "}" """)
            }
        }

        if (clickIds.isNotEmpty()) {
            sb.appendLine("clickid  ::= ${clickIds.joinToString(" | ") { "\"$it\"" }}")
        }
        if (editIds.isNotEmpty()) {
            sb.appendLine("editid   ::= ${editIds.joinToString(" | ") { "\"$it\"" }}")
        }
        if (scrollIds.isNotEmpty()) {
            sb.appendLine("scrollid ::= ${scrollIds.joinToString(" | ") { "\"$it\"" }}")
        }
        if (safeApps.isNotEmpty()) {
            sb.appendLine("app      ::= ${safeApps.joinToString(" | ") { "\"\\\"$it\\\"\"" }}")
        }

        sb.appendLine("""hour     ::= [0-9] | "1" [0-9] | "2" [0-3]""")
        sb.appendLine("""minute   ::= [0-9] | [1-5] [0-9]""")
        sb.appendLine("""intval   ::= [0-9]{1,6}""")
        sb.appendLine("""risk     ::= "\"low\"" | "\"high\"" """)
        sb.appendLine("""bool     ::= "true" | "false" """)
        sb.appendLine("""txt      ::= [^"\\\n\r]{0,120}""")
        return sb.toString().trimEnd()
    }

    private fun buildIntentArgsGrammar(fn: IntentFunctionSpec): String {
        if (fn.args.isEmpty()) return "\"\""
        val parts = mutableListOf<String>()
        for ((idx, arg) in fn.args.withIndex()) {
            val valRule = when (arg.type) {
                ArgType.STRING -> """"\"" txt "\"" """.trim()
                ArgType.INT -> "intval"
                ArgType.HOUR -> "hour"
                ArgType.MINUTE -> "minute"
                ArgType.BOOL -> "bool"
            }
            val fieldExpr = """"\"${arg.name}\":" $valRule"""
            if (idx == 0) {
                if (arg.required) parts.add(fieldExpr) else parts.add("($fieldExpr)?")
            } else {
                if (arg.required) parts.add(""""," $fieldExpr""") else parts.add("""("," $fieldExpr)?""")
            }
        }
        return parts.joinToString(" ")
    }
}
