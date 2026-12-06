package dev.veridroid.core

/**
 * Strict, dependency-free parser for the single-line VeriDroid action JSON schema.
 * Rejects unknown actions, malformed JSON, out-of-range fields, and non-catalog intents.
 */
object ActionParser {

    sealed class ParseResult {
        data class Ok(val action: AgentAction) : ParseResult()
        data class Error(val message: String) : ParseResult()
    }

    fun parse(raw: String): ParseResult {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return ParseResult.Error("Output is not a JSON object")
        }
        val obj = try {
            MiniJsonParser(trimmed).parseRootObject()
        } catch (e: IllegalArgumentException) {
            return ParseResult.Error("Malformed JSON: ${e.message}")
        }

        val thought = (obj["t"] as? String)?.take(120)
            ?: return ParseResult.Error("Missing string field 't'")
        val actionType = obj["a"] as? String
            ?: return ParseResult.Error("Missing string field 'a'")
        val risk = obj["risk"] as? String
            ?: return ParseResult.Error("Missing string field 'risk'")
        if (risk != "low" && risk != "high") {
            return ParseResult.Error("Invalid risk value: $risk")
        }

        return when (actionType) {
            "tap" -> {
                val id = asInt(obj["id"]) ?: return ParseResult.Error("tap requires int 'id'")
                ParseResult.Ok(AgentAction.Tap(thought, id, risk))
            }
            "long_press" -> {
                val id = asInt(obj["id"]) ?: return ParseResult.Error("long_press requires int 'id'")
                ParseResult.Ok(AgentAction.LongPress(thought, id, risk))
            }
            "type" -> {
                val id = asInt(obj["id"]) ?: return ParseResult.Error("type requires int 'id'")
                val text = obj["text"] as? String ?: return ParseResult.Error("type requires string 'text'")
                val enter = obj["enter"] as? Boolean ?: false
                ParseResult.Ok(AgentAction.TypeText(thought, id, text, enter, risk))
            }
            "scroll" -> {
                val id = asInt(obj["id"]) ?: return ParseResult.Error("scroll requires int 'id'")
                val dir = obj["dir"] as? String ?: return ParseResult.Error("scroll requires string 'dir'")
                if (dir != "up" && dir != "down") return ParseResult.Error("scroll dir must be up|down")
                ParseResult.Ok(AgentAction.Scroll(thought, id, dir, risk))
            }
            "intent" -> {
                val fn = obj["fn"] as? String ?: return ParseResult.Error("intent requires string 'fn'")
                val spec = IntentCatalog.get(fn) ?: return ParseResult.Error("Unknown intent fn: $fn")
                @Suppress("UNCHECKED_CAST")
                val args = obj["args"] as? Map<String, Any> ?: emptyMap()
                for (req in spec.args.filter { it.required }) {
                    if (!args.containsKey(req.name)) {
                        return ParseResult.Error("intent '$fn' missing required arg '${req.name}'")
                    }
                }
                ParseResult.Ok(AgentAction.IntentCall(thought, fn, args, risk))
            }
            "open_app" -> {
                val app = obj["app"] as? String ?: return ParseResult.Error("open_app requires string 'app'")
                ParseResult.Ok(AgentAction.OpenApp(thought, app, risk))
            }
            "wait" -> {
                val ms = asInt(obj["ms"]) ?: return ParseResult.Error("wait requires int 'ms'")
                if (ms !in 100..5000) return ParseResult.Error("wait ms out of range: $ms")
                ParseResult.Ok(AgentAction.Wait(thought, ms, risk))
            }
            "back" -> ParseResult.Ok(AgentAction.Back(thought, risk))
            "home" -> ParseResult.Ok(AgentAction.Home(thought, risk))
            "ask" -> {
                val q = obj["q"] as? String ?: return ParseResult.Error("ask requires string 'q'")
                ParseResult.Ok(AgentAction.AskUser(thought, q, risk))
            }
            "done" -> {
                val ok = obj["ok"] as? Boolean ?: return ParseResult.Error("done requires bool 'ok'")
                val msg = obj["msg"] as? String ?: return ParseResult.Error("done requires string 'msg'")
                ParseResult.Ok(AgentAction.Done(thought, ok, msg, risk))
            }
            else -> ParseResult.Error("Unknown action type: $actionType")
        }
    }

    private fun asInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.toInt()
        else -> null
    }

    /** Minimal recursive-descent JSON parser for flat/nested action objects. */
    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any> {
            val obj = parseObject()
            skipWs()
            if (pos != s.length) throw IllegalArgumentException("Trailing characters at $pos")
            return obj
        }

        fun parseObject(): Map<String, Any> {
            skipWs()
            expect('{')
            val map = LinkedHashMap<String, Any>()
            skipWs()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                skipWs()
                val value = parseValue()
                map[key] = value
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        break
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
            return map
        }

        private fun parseValue(): Any {
            skipWs()
            return when (val c = peek()) {
                '"' -> parseString()
                '{' -> parseObject()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '$c' at $pos")
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Bad unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Int {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && s[pos].isDigit()) pos++
            val token = s.substring(start, pos)
            return token.toIntOrNull() ?: throw IllegalArgumentException("Invalid int '$token'")
        }

        private fun expect(ch: Char) {
            if (pos >= s.length || s[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at $pos")
            }
            pos++
        }

        private fun expectLiteral(lit: String) {
            if (!s.startsWith(lit, pos)) {
                throw IllegalArgumentException("Expected '$lit' at $pos")
            }
            pos += lit.length
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
