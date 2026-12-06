package dev.veridroid.core

import kotlin.math.abs

data class RectBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun isValid(): Boolean = width > 0 && height > 0

    fun intersects(other: RectBox): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun containsPoint(x: Int, y: Int): Boolean =
        x in left..right && y in top..bottom

    fun near(other: RectBox, tolerancePx: Int = 48): Boolean =
        abs(left - other.left) <= tolerancePx &&
            abs(top - other.top) <= tolerancePx &&
            abs(right - other.right) <= tolerancePx &&
            abs(bottom - other.bottom) <= tolerancePx
}

enum class WindowType {
    APPLICATION,
    INPUT_METHOD,
    SYSTEM,
    ACCESSIBILITY_OVERLAY,
    OTHER
}

data class RawUiNode(
    val className: String = "",
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val resourceId: String? = null,
    val bounds: RectBox = RectBox(0, 0, 0, 0),
    val visibleToUser: Boolean = true,
    val enabled: Boolean = true,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val focused: Boolean = false,
    val scrollable: Boolean = false,
    val scrollUp: Boolean = false,
    val scrollDown: Boolean = false,
    val password: Boolean = false,
    val accessibilityDataSensitive: Boolean = false,
    val collectionRowCount: Int? = null,
    val collectionItemRowIndex: Int? = null,
    val children: List<RawUiNode> = emptyList()
)

data class RawWindowSnapshot(
    val packageName: String,
    val windowTitle: String = "",
    val windowId: Int = 0,
    val windowType: WindowType = WindowType.APPLICATION,
    val layer: Int = 0,
    val keyboardShown: Boolean = false,
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400,
    val epoch: Long = 0L,
    val root: RawUiNode? = null
)

enum class UiRole(val tag: String) {
    EDIT("edit"),
    SWITCH("switch"),
    CHECK("check"),
    TAB("tab"),
    LIST("list"),
    WEB("web"),
    BTN("btn"),
    IMG("img"),
    TEXT("text")
}

data class Fingerprint(
    val pkg: String,
    val windowId: Int,
    val windowType: WindowType,
    val viewId: String?,
    val cls: String,
    val labelHash: Int,
    val bounds: RectBox,
    val actionMask: Int,
    val path: List<Pair<String, Int>>,
    val epoch: Long
) {
    companion object {
        const val MASK_CLICKABLE = 1 shl 0
        const val MASK_LONG_CLICKABLE = 1 shl 1
        const val MASK_EDITABLE = 1 shl 2
        const val MASK_CHECKABLE = 1 shl 3
        const val MASK_SCROLLABLE = 1 shl 4
    }
}

data class SerializedElement(
    val id: Int,
    val role: UiRole,
    val label: String,
    val hint: String?,
    val resourceIdTail: String?,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val scrollable: Boolean,
    val scrollDir: String?,
    val password: Boolean,
    val sensitive: Boolean,
    val untrusted: Boolean,
    val listRowSummary: String?,
    val fingerprint: Fingerprint
)

data class SerializedScreen(
    val packageName: String,
    val windowTitle: String,
    val windowId: Int,
    val epoch: Long,
    val keyboardShown: Boolean,
    val elements: List<SerializedElement>,
    val rendered: String
) {
    val clickableIds: List<Int>
        get() = elements.filter { it.clickable || it.longClickable }.map { it.id }

    val editableIds: List<Int>
        get() = elements.filter { it.editable }.map { it.id }

    val scrollableIds: List<Int>
        get() = elements.filter { it.scrollable }.map { it.id }

    fun elementById(id: Int): SerializedElement? = elements.firstOrNull { it.id == id }
}

enum class RiskTier(val level: Int) {
    TIER_0_AUTO(0),
    TIER_1_ANNOUNCE(1),
    TIER_2_APPROVAL(2),
    TIER_3_USER_ONLY(3);

    companion object {
        fun max(a: RiskTier, b: RiskTier): RiskTier = if (a.level >= b.level) a else b
    }
}

data class RiskDecision(
    val tier: RiskTier,
    val reasons: List<String>
)

sealed class AgentAction {
    abstract val thought: String
    abstract val modelRisk: String

    val modelRiskTier: RiskTier
        get() = if (modelRisk.equals("high", ignoreCase = true)) RiskTier.TIER_2_APPROVAL else RiskTier.TIER_0_AUTO

    val isScrollOrNav: Boolean
        get() = this is Scroll || this is Back || this is Home || this is Wait

    data class IntentCall(
        override val thought: String,
        val fn: String,
        val args: Map<String, Any>,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class OpenApp(
        override val thought: String,
        val app: String,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class Tap(
        override val thought: String,
        val id: Int,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class LongPress(
        override val thought: String,
        val id: Int,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class TypeText(
        override val thought: String,
        val id: Int,
        val text: String,
        val enter: Boolean = false,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class Scroll(
        override val thought: String,
        val id: Int,
        val dir: String,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class Wait(
        override val thought: String,
        val ms: Int,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class Back(
        override val thought: String,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class Home(
        override val thought: String,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class AskUser(
        override val thought: String,
        val q: String,
        override val modelRisk: String = "low"
    ) : AgentAction()

    data class Done(
        override val thought: String,
        val ok: Boolean,
        val msg: String,
        override val modelRisk: String = "low"
    ) : AgentAction()
}

enum class AgentState {
    IDLE,
    RUNNING,
    AWAITING_APPROVAL,
    PAUSED
}

sealed class ExecutionResult(val historyTag: String) {
    data class Ok(val foregroundPkg: String) : ExecutionResult("ok")
    data class NoChange(val foregroundPkg: String) : ExecutionResult("no_change")
    data class Stale(val reason: String, val foregroundPkg: String = "") : ExecutionResult("stale")
    data class PendingApproval(val decision: RiskDecision) : ExecutionResult("pending")
    data class Denied(val reason: String = "user rejected") : ExecutionResult("denied")
    data class Blocked(val reason: String) : ExecutionResult("blocked")
    data class Rejected(val reason: String) : ExecutionResult("rejected")
    data class Failed(val reason: String) : ExecutionResult("failed")
}

data class TaskContext(
    val taskId: String,
    val userGoal: String,
    val plan: String,
    val allowedPackages: Set<String>,
    val allowedAppAliases: Set<String>,
    val expectedIrreversibleKinds: Set<String> = emptySet(),
    val maxSteps: Int = 20
)

/**
 * Replay-ready audit entry recorded for every attempted action (v1.0 logs; v1.1 replay).
 */
data class AuditEntry(
    val timestampMs: Long,
    val taskId: String,
    val stepIndex: Int,
    val packageName: String,
    val appVersionCode: Long,
    val actionSummary: String,
    val selectorResourceId: String?,
    val selectorRole: String?,
    val selectorLabel: String?,
    val selectorPath: List<Pair<String, Int>>?,
    val riskTier: Int,
    val riskReasons: List<String>,
    val humanApproved: Boolean?,
    val resultTag: String,
    val resultDetail: String,
    val prefillMs: Long = 0L,
    val decodeMs: Long = 0L
)
