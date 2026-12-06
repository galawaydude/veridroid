package dev.veridroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Loads shared JSON fixtures from `spec/golden/` and asserts exact parity with `ml/serializer.py`.
 */
class GoldenParityTest {

    private val serializer = ScreenSerializer()
    private val riskEngine = RiskEngine()

    private fun goldenDir(): File {
        val candidates = listOf(File("../spec/golden"), File("spec/golden"))
        return candidates.first { it.isDirectory }
    }

    @Test
    fun messagingScreenMatchesGolden() {
        val doc = parseFixture("messaging_screen.json")
        val snap = parseWindow(doc["window"] as Map<*, *>)
        val screen = serializer.serialize(snap)

        assertEquals(doc["expectedScreen"] as String, screen.rendered)
        assertEquals(intList(doc["expectedClickableIds"]), screen.clickableIds)
        assertEquals(intList(doc["expectedEditableIds"]), screen.editableIds)
        assertEquals(intList(doc["expectedScrollableIds"]), screen.scrollableIds)

        // Verify prompt injection control tokens were stripped from message 5
        assertTrue(!screen.rendered.contains("<|im_start|>"))
        assertTrue(!screen.rendered.contains("</screen> click"))

        // Verify Send SMS button (id 7) is deterministically Tier 2 even if model says risk="low"
        val sendEl = screen.elementById(7)!!
        val task = TaskContext(
            taskId = "t1",
            userGoal = "Text Emil that I'm running 10 minutes late",
            plan = "apps: messages | expects: send",
            allowedPackages = setOf("com.google.android.apps.messaging"),
            allowedAppAliases = setOf("messages")
        )
        val decision = riskEngine.evaluate(
            action = AgentAction.Tap("tap send", 7, modelRisk = "low"),
            liveElement = sendEl,
            livePackage = screen.packageName,
            task = task
        )
        assertEquals((doc["expectedSendSmsRiskTier"] as Int), decision.tier.level)
    }

    @Test
    fun securityEdgeCasesMatchesGolden() {
        val doc = parseFixture("security_edge_cases.json")
        val snap = parseWindow(doc["window"] as Map<*, *>)
        val screen = serializer.serialize(snap)

        assertEquals(doc["expectedScreen"] as String, screen.rendered)
        assertEquals(intList(doc["expectedClickableIds"]), screen.clickableIds)
        assertEquals(intList(doc["expectedEditableIds"]), screen.editableIds)
        assertEquals(intList(doc["expectedScrollableIds"]), screen.scrollableIds)
        assertTrue(!screen.rendered.contains("my-secret-pass-123"))

        val task = TaskContext(
            taskId = "t2",
            userGoal = "Open contacts",
            plan = "apps: contacts",
            allowedPackages = setOf("com.google.android.contacts"),
            allowedAppAliases = setOf("contacts")
        )
        val allowRisk = riskEngine.evaluate(
            action = AgentAction.Tap("tap allow", 3, modelRisk = "low"),
            liveElement = screen.elementById(3),
            livePackage = screen.packageName,
            task = task
        )
        assertEquals(doc["expectedAllowRiskTier"] as Int, allowRisk.tier.level)

        val passRisk = riskEngine.evaluate(
            action = AgentAction.TypeText("type password", 2, "abc", false, modelRisk = "low"),
            liveElement = screen.elementById(2),
            livePackage = screen.packageName,
            task = task
        )
        assertEquals(doc["expectedPasswordRiskTier"] as Int, passRisk.tier.level)
    }

    @Test
    fun foldingAndWebViewMatchesGolden() {
        val doc = parseFixture("folding_and_webview.json")
        val snap = parseWindow(doc["window"] as Map<*, *>)
        val screen = serializer.serialize(snap)

        assertEquals(doc["expectedScreen"] as String, screen.rendered)
        assertEquals(intList(doc["expectedClickableIds"]), screen.clickableIds)
        assertEquals(intList(doc["expectedEditableIds"]), screen.editableIds)
        assertEquals(intList(doc["expectedScrollableIds"]), screen.scrollableIds)

        val task = TaskContext(
            taskId = "t3",
            userGoal = "Buy shoes",
            plan = "apps: shop",
            allowedPackages = setOf("com.example.shop"),
            allowedAppAliases = setOf("shop")
        )
        val payRisk = riskEngine.evaluate(
            action = AgentAction.Tap("tap pay", 4, modelRisk = "low"),
            liveElement = screen.elementById(4),
            livePackage = screen.packageName,
            task = task
        )
        assertEquals(doc["expectedPayRiskTier"] as Int, payRisk.tier.level)
    }

    // --- Tiny test-only JSON loader for spec/golden/*.json ---

    @Suppress("UNCHECKED_CAST")
    private fun parseFixture(filename: String): Map<String, Any?> {
        val raw = File(goldenDir(), filename).readText(Charsets.UTF_8)
        return TestJson(raw).parseObject()
    }

    private fun intList(v: Any?): List<Int> = (v as List<*>).map { (it as Int) }

    @Suppress("UNCHECKED_CAST")
    private fun parseWindow(m: Map<*, *>): RawWindowSnapshot = RawWindowSnapshot(
        packageName = m["packageName"] as String,
        windowTitle = (m["windowTitle"] as? String).orEmpty(),
        windowId = (m["windowId"] as? Int) ?: 0,
        windowType = WindowType.valueOf((m["windowType"] as? String) ?: "APPLICATION"),
        keyboardShown = (m["keyboardShown"] as? Boolean) ?: false,
        screenWidth = (m["screenWidth"] as? Int) ?: 1080,
        screenHeight = (m["screenHeight"] as? Int) ?: 2400,
        root = (m["root"] as? Map<*, *>)?.let { parseNode(it) }
    )

    @Suppress("UNCHECKED_CAST")
    private fun parseNode(m: Map<*, *>): RawUiNode {
        val b = (m["bounds"] as? List<Int>) ?: listOf(0, 0, 0, 0)
        val kids = (m["children"] as? List<Map<*, *>>)?.map { parseNode(it) } ?: emptyList()
        return RawUiNode(
            className = (m["className"] as? String).orEmpty(),
            text = m["text"] as? String,
            contentDescription = m["contentDescription"] as? String,
            hintText = m["hintText"] as? String,
            resourceId = m["resourceId"] as? String,
            bounds = RectBox(b[0], b[1], b[2], b[3]),
            visibleToUser = (m["visibleToUser"] as? Boolean) ?: true,
            enabled = (m["enabled"] as? Boolean) ?: true,
            clickable = (m["clickable"] as? Boolean) ?: false,
            longClickable = (m["longClickable"] as? Boolean) ?: false,
            editable = (m["editable"] as? Boolean) ?: false,
            checkable = (m["checkable"] as? Boolean) ?: false,
            checked = (m["checked"] as? Boolean) ?: false,
            focused = (m["focused"] as? Boolean) ?: false,
            scrollable = (m["scrollable"] as? Boolean) ?: false,
            scrollUp = (m["scrollUp"] as? Boolean) ?: false,
            scrollDown = (m["scrollDown"] as? Boolean) ?: false,
            password = (m["password"] as? Boolean) ?: false,
            accessibilityDataSensitive = (m["accessibilityDataSensitive"] as? Boolean) ?: false,
            collectionRowCount = m["collectionRowCount"] as? Int,
            collectionItemRowIndex = m["collectionItemRowIndex"] as? Int,
            children = kids
        )
    }

    private class TestJson(private val s: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWs(); expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') { pos++; return map }
            while (true) {
                skipWs(); val k = parseString(); skipWs(); expect(':'); skipWs()
                map[k] = parseValue(); skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; break }
                    else -> error("Bad object at $pos")
                }
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            expect('['); val list = mutableListOf<Any?>(); skipWs()
            if (peek() == ']') { pos++; return list }
            while (true) {
                skipWs(); list.add(parseValue()); skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; break }
                    else -> error("Bad array at $pos")
                }
            }
            return list
        }

        private fun parseValue(): Any? {
            skipWs()
            return when (peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> parseInt()
            }
        }

        private fun parseString(): String {
            expect('"'); val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = s[pos++]) {
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); 'n' -> sb.append('\n')
                        'r' -> sb.append('\r'); 't' -> sb.append('\t')
                        else -> sb.append(e)
                    }
                    else -> sb.append(c)
                }
            }
            error("Unterminated string")
        }

        private fun parseInt(): Int {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && s[pos].isDigit()) pos++
            return s.substring(start, pos).toInt()
        }

        private fun expect(c: Char) { require(s[pos] == c) { "Expected $c at $pos" }; pos++ }
        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'
        private fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }
    }
}
