package dev.veridroid.app

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.veridroid.core.Fingerprint
import dev.veridroid.core.LiveNodeSnapshot
import dev.veridroid.core.PromptSanitizer
import dev.veridroid.core.RawUiNode
import dev.veridroid.core.RawWindowSnapshot
import dev.veridroid.core.RectBox
import dev.veridroid.core.ScreenSerializer
import dev.veridroid.core.SerializedElement
import dev.veridroid.core.SerializedScreen
import dev.veridroid.core.WindowMeta
import dev.veridroid.core.WindowType

/**
 * Bridges live Android AccessibilityNodeInfo / AccessibilityWindowInfo handles into
 * `:core`'s pure Kotlin `RawWindowSnapshot`, while keeping a handle table indexed by
 * element path so PreTapVerifier can call live `node.refresh()` and `node.performAction(...)`.
 */
class NodeTreeBridge(
    private val serializer: ScreenSerializer = ScreenSerializer()
) {
    private val activeHandles = LinkedHashMap<Int, Pair<AccessibilityNodeInfo, SerializedElement>>()
    private val pathToNode = LinkedHashMap<List<Pair<String, Int>>, AccessibilityNodeInfo>()

    fun clearHandles() {
        activeHandles.clear()
        pathToNode.clear()
    }

    fun captureScreen(
        windows: List<AccessibilityWindowInfo>,
        epoch: Long,
        screenWidth: Int,
        screenHeight: Int,
        agentPackage: String
    ): SerializedScreen? {
        clearHandles()
        val keyboardShown = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val topApp = windows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .filter { it.root?.packageName?.toString()?.startsWith(agentPackage) != true }
            .maxByOrNull { it.layer }
            ?: return null

        val root = topApp.root ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        val title = topApp.title?.toString().orEmpty()

        val rootPath = listOf((root.className?.toString().orEmpty()) to 0)
        val rawRoot = convertNode(root, rootPath)

        val snapshot = RawWindowSnapshot(
            packageName = pkg,
            windowTitle = title,
            windowId = topApp.id,
            windowType = mapWindowType(topApp.type),
            layer = topApp.layer,
            keyboardShown = keyboardShown,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            epoch = epoch,
            root = rawRoot
        )
        val serialized = serializer.serialize(snapshot)

        // Bind each emitted element ID to its live AccessibilityNodeInfo handle by structural path
        for (el in serialized.elements) {
            val handle = pathToNode[el.fingerprint.path]
            if (handle != null) {
                activeHandles[el.id] = handle to el
            }
        }
        return serialized
    }

    fun getHandle(elementId: Int): AccessibilityNodeInfo? = activeHandles[elementId]?.first

    fun refreshHandle(elementId: Int, currentEpoch: Long): LiveNodeSnapshot? {
        val pair = activeHandles[elementId] ?: return null
        val (node, oldEl) = pair
        if (!node.refresh()) return null

        val r = Rect()
        node.getBoundsInScreen(r)
        val bounds = RectBox(r.left, r.top, r.right, r.bottom)
        val isPassword = node.isPassword
        val isSensitive = if (Build.VERSION.SDK_INT >= 34) node.isAccessibilityDataSensitive else false
        val text = if (isPassword) PromptSanitizer.REDACTED_PASSWORD else node.text?.toString()
        val desc = node.contentDescription?.toString()
        val label = PromptSanitizer.sanitizeLabel(text?.takeIf { it.isNotBlank() } ?: desc)

        var mask = 0
        if (node.isClickable) mask = mask or Fingerprint.MASK_CLICKABLE
        if (node.isLongClickable) mask = mask or Fingerprint.MASK_LONG_CLICKABLE
        if (node.isEditable) mask = mask or Fingerprint.MASK_EDITABLE
        if (node.isCheckable) mask = mask or Fingerprint.MASK_CHECKABLE
        if (node.isScrollable) mask = mask or Fingerprint.MASK_SCROLLABLE

        val liveFp = Fingerprint(
            pkg = node.packageName?.toString().orEmpty(),
            windowId = node.windowId,
            windowType = oldEl.fingerprint.windowType,
            viewId = node.viewIdResourceName,
            cls = node.className?.toString().orEmpty(),
            labelHash = PromptSanitizer.stableLabelHash(text, desc),
            bounds = bounds,
            actionMask = mask,
            path = oldEl.fingerprint.path,
            epoch = currentEpoch
        )
        val liveEl = oldEl.copy(
            label = label,
            clickable = node.isClickable,
            longClickable = node.isLongClickable,
            editable = node.isEditable,
            checkable = node.isCheckable,
            checked = node.isChecked,
            focused = node.isFocused,
            enabled = node.isEnabled,
            scrollable = node.isScrollable,
            password = isPassword,
            sensitive = isSensitive,
            fingerprint = liveFp
        )
        return LiveNodeSnapshot(liveEl, liveFp)
    }

    fun toWindowMeta(w: AccessibilityWindowInfo): WindowMeta {
        val r = Rect()
        w.getBoundsInScreen(r)
        return WindowMeta(
            id = w.id,
            packageName = w.root?.packageName?.toString().orEmpty(),
            type = mapWindowType(w.type),
            layer = w.layer,
            bounds = RectBox(r.left, r.top, r.right, r.bottom)
        )
    }

    private fun convertNode(node: AccessibilityNodeInfo, path: List<Pair<String, Int>>): RawUiNode {
        pathToNode[path] = node
        val r = Rect()
        node.getBoundsInScreen(r)

        val actions = node.actionList.map { it.id }.toSet()
        val scrollUp = actions.contains(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        val scrollDown = actions.contains(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        val sensitive = if (Build.VERSION.SDK_INT >= 34) node.isAccessibilityDataSensitive else false

        val children = ArrayList<RawUiNode>(node.childCount)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childCls = child.className?.toString().orEmpty()
            children.add(convertNode(child, path + (childCls to i)))
        }

        return RawUiNode(
            className = node.className?.toString().orEmpty(),
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            hintText = node.hintText?.toString(),
            resourceId = node.viewIdResourceName,
            bounds = RectBox(r.left, r.top, r.right, r.bottom),
            visibleToUser = node.isVisibleToUser,
            enabled = node.isEnabled,
            clickable = node.isClickable,
            longClickable = node.isLongClickable,
            editable = node.isEditable,
            checkable = node.isCheckable,
            checked = node.isChecked,
            focused = node.isFocused,
            scrollable = node.isScrollable,
            scrollUp = scrollUp,
            scrollDown = scrollDown,
            password = node.isPassword,
            accessibilityDataSensitive = sensitive,
            collectionRowCount = node.collectionInfo?.rowCount?.takeIf { it > 0 },
            collectionItemRowIndex = node.collectionItemInfo?.rowIndex?.takeIf { it >= 0 },
            children = children
        )
    }

    private fun mapWindowType(type: Int): WindowType = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> WindowType.APPLICATION
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowType.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_SYSTEM -> WindowType.SYSTEM
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowType.ACCESSIBILITY_OVERLAY
        else -> WindowType.OTHER
    }
}
