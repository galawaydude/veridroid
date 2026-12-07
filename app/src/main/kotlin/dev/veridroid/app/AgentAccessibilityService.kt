package dev.veridroid.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.IntentFilter
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.veridroid.core.AgentAction
import dev.veridroid.core.AgentController
import dev.veridroid.core.AgentDeviceBridge
import dev.veridroid.core.AuditEntry
import dev.veridroid.core.ExecutionResult
import dev.veridroid.core.LiveNodeSnapshot
import dev.veridroid.core.PromptSanitizer
import dev.veridroid.core.RectBox
import dev.veridroid.core.RiskDecision
import dev.veridroid.core.SerializedElement
import dev.veridroid.core.SerializedScreen
import dev.veridroid.core.TaskContext
import dev.veridroid.core.WindowMeta
import dev.veridroid.core.WindowType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Core Android AccessibilityService (`isAccessibilityTool="false"`).
 * Tracks `windowEpoch` on every window-state/windows-changed event so PreTapVerifier
 * detects Action Rebinding races during local LLM inference, and persists replay-ready
 * JSONL audit logs to app-private `filesDir/audit/`.
 */
class AgentAccessibilityService : AccessibilityService(), AgentDeviceBridge {

    private val epochCounter = AtomicLong(0L)
    private val treeBridge = NodeTreeBridge()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var overlayController: OverlayController
    private lateinit var intentDispatcher: IntentDispatcher
    private var debugBenchReceiver: DebugBenchReceiver? = null

    @Volatile
    var activeController: AgentController? = null

    @Volatile
    var activeTask: TaskContext? = null

    @Volatile
    var recordingSelfTraces: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlayController = OverlayController(this)
        intentDispatcher = IntentDispatcher(this)
        if (BuildConfig.DEBUG) {
            val receiver = DebugBenchReceiver(this, serviceScope)
            val filter = IntentFilter().apply {
                addAction(DebugBenchReceiver.ACTION_BENCH_SERIALIZE)
                addAction(DebugBenchReceiver.ACTION_BENCH_REBINDING)
                addAction(DebugBenchReceiver.ACTION_BENCH_BG_CLICK)
                addAction(DebugBenchReceiver.ACTION_BENCH_LIVE_TASK)
            }
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            debugBenchReceiver = receiver
        }
        instance = this
    }

    override fun onDestroy() {
        debugBenchReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugBenchReceiver = null
        serviceScope.cancel()
        if (::overlayController.isInitialized) {
            overlayController.clearHud()
            overlayController.dismissApproval()
        }
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                epochCounter.incrementAndGet()
                val pkg = event.packageName?.toString()
                val task = activeTask
                if (pkg != null && task != null) {
                    activeController?.onUnexpectedPackage(pkg, task)
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (recordingSelfTraces) {
                    recordScrubbedUserTap(event)
                }
            }
        }
    }

    override fun onInterrupt() {
        activeController?.pause("service_interrupted")
    }

    // --- AgentDeviceBridge & LiveDeviceState ---

    override val agentPackageName: String
        get() = packageName

    override val currentWindowEpoch: Long
        get() = epochCounter.get()

    override val topApplicationWindow: WindowMeta?
        get() = windows
            .map { treeBridge.toWindowMeta(it) }
            .filter { it.type == WindowType.APPLICATION }
            .maxByOrNull { it.layer }

    override val allWindows: List<WindowMeta>
        get() = windows.map { treeBridge.toWindowMeta(it) }

    override val approvalOverlayBounds: RectBox?
        get() = if (::overlayController.isInitialized) overlayController.activeApprovalBounds else null

    override fun captureActiveScreen(): SerializedScreen? {
        val dm = resources.displayMetrics
        return treeBridge.captureScreen(
            windows = windows,
            epoch = currentWindowEpoch,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
            agentPackage = packageName
        )
    }

    override fun refreshNode(elementId: Int): LiveNodeSnapshot? =
        treeBridge.refreshHandle(elementId, currentWindowEpoch)

    override fun performNodeAction(elementId: Int, action: AgentAction): Boolean {
        val node = treeBridge.getHandle(elementId) ?: return false
        return when (action) {
            is AgentAction.Tap -> performClickOnSelfOrClickableAncestor(node)
            is AgentAction.LongPress -> node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            is AgentAction.TypeText -> {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
                }
                val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                ok
            }
            is AgentAction.Scroll -> {
                val scrollAction = if (action.dir == "up") {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                node.performAction(scrollAction)
            }
            else -> false
        }
    }

    private fun performClickOnSelfOrClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 5) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
            hops++
        }
        return false
    }

    override fun dispatchCoordinateTap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    override fun executeIntent(fn: String, args: Map<String, Any>): ExecutionResult =
        intentDispatcher.dispatch(fn, args) { topApplicationWindow?.packageName.orEmpty() }

    override fun openApp(alias: String): ExecutionResult =
        intentDispatcher.openAppByAlias(alias)

    override fun performGlobalNavigation(action: AgentAction): ExecutionResult {
        val ok = when (action) {
            is AgentAction.Back -> performGlobalAction(GLOBAL_ACTION_BACK)
            is AgentAction.Home -> performGlobalAction(GLOBAL_ACTION_HOME)
            else -> false
        }
        val fg = topApplicationWindow?.packageName.orEmpty()
        return if (ok) ExecutionResult.Ok(fg) else ExecutionResult.Failed("global_nav_failed")
    }

    override fun appVersionCode(packageName: String): Long = runCatching {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    }.getOrDefault(-1L)

    override suspend fun requestHumanApproval(
        element: SerializedElement?,
        action: AgentAction,
        decision: RiskDecision,
        livePackage: String
    ): Boolean = overlayController.requestApproval(element, action, decision, livePackage)

    override fun showHudHighlight(element: SerializedElement?, thought: String) {
        overlayController.showHud(element, thought)
    }

    override fun clearHud() {
        overlayController.clearHud()
    }

    override fun onAuditEntry(entry: AuditEntry) {
        val dir = File(filesDir, "audit").apply { mkdirs() }
        val file = File(dir, "${entry.taskId}.jsonl")
        val line = buildString {
            append('{')
            append("\"ts\":").append(entry.timestampMs).append(',')
            append("\"step\":").append(entry.stepIndex).append(',')
            append("\"pkg\":\"").append(escapeJson(entry.packageName)).append("\",")
            append("\"ver\":").append(entry.appVersionCode).append(',')
            append("\"action\":\"").append(escapeJson(entry.actionSummary)).append("\",")
            append("\"resId\":\"").append(escapeJson(entry.selectorResourceId.orEmpty())).append("\",")
            append("\"role\":\"").append(escapeJson(entry.selectorRole.orEmpty())).append("\",")
            append("\"label\":\"").append(escapeJson(entry.selectorLabel.orEmpty())).append("\",")
            append("\"riskTier\":").append(entry.riskTier).append(',')
            append("\"approved\":").append(entry.humanApproved?.toString() ?: "null").append(',')
            append("\"result\":\"").append(escapeJson(entry.resultTag)).append("\",")
            append("\"prefillMs\":").append(entry.prefillMs).append(',')
            append("\"decodeMs\":").append(entry.decodeMs)
            append("}\n")
        }
        runCatching { file.appendText(line) }
    }

    private fun recordScrubbedUserTap(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        // Never record banking, password managers, or messaging apps for training traces
        val blocked = listOf("bank", "wallet", "pay", "whatsapp", "messaging", "telegram", "signal", "pass")
        if (pkg.isEmpty() || pkg.startsWith(packageName) || blocked.any { pkg.contains(it, ignoreCase = true) }) {
            return
        }
        val src = event.source ?: return
        if (src.isPassword) return
        val label = PromptSanitizer.scrubPiiForTrace(
            PromptSanitizer.sanitizeLabel(src.text?.toString() ?: src.contentDescription?.toString())
        )
        val dir = File(filesDir, "traces").apply { mkdirs() }
        val line = "{\"ts\":${System.currentTimeMillis()},\"pkg\":\"${escapeJson(pkg)}\",\"label\":\"${escapeJson(label)}\"}\n"
        runCatching { File(dir, "self_taps.jsonl").appendText(line) }
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set
    }
}
