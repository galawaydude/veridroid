package dev.veridroid.core

/**
 * Seven-step Android accessibility-tree pruner and flat indexed serializer.
 * Must stay byte-for-byte identical to `ml/serializer.py` against `spec/golden/`.
 */
class ScreenSerializer(
    private val agentPackagePrefix: String = "dev.veridroid.app",
    private val maxElements: Int = 40,
    private val maxListItems: Int = 12,
    private val maxWebViewItems: Int = 15
) {
    fun serialize(snapshot: RawWindowSnapshot): SerializedScreen {
        val winTitle = PromptSanitizer.sanitizeLabel(snapshot.windowTitle, maxLen = 40)
        val kbState = if (snapshot.keyboardShown) "shown" else "hidden"

        if (shouldSkipWindow(snapshot)) {
            val emptyRendered = "<screen pkg=${snapshot.packageName} win=\"$winTitle\" kb=$kbState>\n</screen>"
            return SerializedScreen(
                packageName = snapshot.packageName,
                windowTitle = winTitle,
                windowId = snapshot.windowId,
                epoch = snapshot.epoch,
                keyboardShown = snapshot.keyboardShown,
                elements = emptyList(),
                rendered = emptyRendered
            )
        }

        val screenRect = RectBox(0, 0, snapshot.screenWidth, snapshot.screenHeight)
        val elements = mutableListOf<SerializedElement>()
        val root = snapshot.root
        if (root != null) {
            traverse(
                node = root,
                snapshot = snapshot,
                screenRect = screenRect,
                path = listOf(root.className to 0),
                inWebView = false,
                webViewCounter = IntArray(1),
                listItemRemaining = null,
                out = elements
            )
        }

        val sb = StringBuilder()
        sb.append("<screen pkg=").append(snapshot.packageName)
            .append(" win=\"").append(winTitle).append("\"")
            .append(" kb=").append(kbState).append(">\n")

        for (el in elements) {
            sb.append(formatElementLine(el)).append('\n')
        }
        sb.append("</screen>")

        return SerializedScreen(
            packageName = snapshot.packageName,
            windowTitle = winTitle,
            windowId = snapshot.windowId,
            epoch = snapshot.epoch,
            keyboardShown = snapshot.keyboardShown,
            elements = elements,
            rendered = sb.toString()
        )
    }

    private fun shouldSkipWindow(snapshot: RawWindowSnapshot): Boolean {
        if (snapshot.packageName.startsWith(agentPackagePrefix)) return true
        if (snapshot.windowType == WindowType.ACCESSIBILITY_OVERLAY) return true
        if (snapshot.windowType == WindowType.INPUT_METHOD) return true
        return false
    }

    private fun traverse(
        node: RawUiNode,
        snapshot: RawWindowSnapshot,
        screenRect: RectBox,
        path: List<Pair<String, Int>>,
        inWebView: Boolean,
        webViewCounter: IntArray,
        listItemRemaining: IntArray?,
        out: MutableList<SerializedElement>
    ) {
        if (out.size >= maxElements) return
        if (!node.visibleToUser) return

        val isWebRoot = node.className.contains("WebView", ignoreCase = true)
        val nowInWebView = inWebView || isWebRoot

        val onScreen = node.bounds.isValid() && node.bounds.intersects(screenRect)
        val interactive = node.clickable || node.longClickable || node.editable || node.checkable || node.scrollable

        var directLabel = extractDirectLabel(node)
        var foldedLeaves: Set<RawUiNode> = emptySet()

        if ((node.clickable || node.longClickable) && directLabel.isEmpty() && !node.scrollable && !node.editable) {
            val collected = mutableListOf<Pair<RawUiNode, String>>()
            collectFoldableLeaves(node, screenRect, collected)
            if (collected.isNotEmpty()) {
                val folded = collected.take(3).map { it.second }.joinToString(" · ")
                directLabel = PromptSanitizer.sanitizeLabel(folded)
                foldedLeaves = collected.map { it.first }.toSet()
            }
        }

        val role = classifyRole(node)
        val isLeafWithText = node.children.isEmpty() && directLabel.isNotEmpty()
        val shouldEmit = onScreen && !isWebRoot && (interactive || isLeafWithText)

        var childListQuota = listItemRemaining

        if (shouldEmit) {
            val allowByQuota = when {
                nowInWebView && webViewCounter[0] >= maxWebViewItems -> false
                listItemRemaining != null && !node.scrollable && listItemRemaining[0] <= 0 -> false
                else -> true
            }

            if (allowByQuota) {
                val listSummary = if (role == UiRole.LIST) buildListRowSummary(node) else null
                val scrollDir = computeScrollDir(node)
                val hint = if (node.editable) PromptSanitizer.sanitizeLabel(node.hintText, maxLen = 40).ifEmpty { null } else null

                val nextId = out.size + 1
                val fp = buildFingerprint(node, snapshot, path)
                val element = SerializedElement(
                    id = nextId,
                    role = role,
                    label = directLabel,
                    hint = hint,
                    resourceIdTail = extractResourceIdTail(node.resourceId),
                    clickable = node.clickable,
                    longClickable = node.longClickable,
                    editable = node.editable,
                    checkable = node.checkable,
                    checked = node.checked,
                    focused = node.focused,
                    enabled = node.enabled,
                    scrollable = node.scrollable,
                    scrollDir = scrollDir,
                    password = node.password,
                    sensitive = node.accessibilityDataSensitive,
                    untrusted = nowInWebView,
                    listRowSummary = listSummary,
                    fingerprint = fp
                )
                out.add(element)

                if (nowInWebView) webViewCounter[0]++
                if (role == UiRole.LIST) {
                    childListQuota = intArrayOf(maxListItems)
                } else if (listItemRemaining != null) {
                    listItemRemaining[0]--
                }
            }
        }

        for ((idx, child) in node.children.withIndex()) {
            if (out.size >= maxElements) break
            if (child in foldedLeaves) continue
            traverse(
                node = child,
                snapshot = snapshot,
                screenRect = screenRect,
                path = path + (child.className to idx),
                inWebView = nowInWebView,
                webViewCounter = webViewCounter,
                listItemRemaining = childListQuota,
                out = out
            )
        }
    }

    private fun extractDirectLabel(node: RawUiNode): String {
        if (node.password) return PromptSanitizer.REDACTED_PASSWORD
        val raw = node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription
        return PromptSanitizer.sanitizeLabel(raw)
    }

    private fun collectFoldableLeaves(
        parent: RawUiNode,
        screenRect: RectBox,
        out: MutableList<Pair<RawUiNode, String>>
    ) {
        for (child in parent.children) {
            if (!child.visibleToUser) continue
            val childInteractive = child.clickable || child.longClickable || child.editable || child.checkable || child.scrollable
            if (childInteractive) continue
            if (child.children.isEmpty()) {
                if (child.bounds.isValid() && child.bounds.intersects(screenRect)) {
                    val lbl = extractDirectLabel(child)
                    if (lbl.isNotEmpty()) out.add(child to lbl)
                }
            } else {
                collectFoldableLeaves(child, screenRect, out)
            }
        }
    }

    private fun buildListRowSummary(listNode: RawUiNode): String? {
        val total = listNode.collectionRowCount ?: return null
        val rowIndices = mutableListOf<Int>()
        fun walk(n: RawUiNode) {
            if (!n.visibleToUser) return
            n.collectionItemRowIndex?.let { rowIndices.add(it) }
            for (c in n.children) walk(c)
        }
        walk(listNode)
        if (rowIndices.isEmpty()) return null
        val minRow = rowIndices.min()
        val maxRow = rowIndices.max()
        return "rows $minRow-$maxRow of $total"
    }

    private fun computeScrollDir(node: RawUiNode): String? {
        if (!node.scrollable) return null
        return when {
            node.scrollUp && node.scrollDown -> "both"
            node.scrollUp -> "up"
            node.scrollDown -> "down"
            else -> "down"
        }
    }

    private fun classifyRole(node: RawUiNode): UiRole {
        val cls = node.className
        return when {
            node.editable || cls.contains("EditText") || cls.contains("AutoCompleteTextView") -> UiRole.EDIT
            cls.contains("Switch") || cls.contains("ToggleButton") -> UiRole.SWITCH
            node.checkable || cls.contains("CheckBox") || cls.contains("RadioButton") || cls.contains("CheckedTextView") -> UiRole.CHECK
            cls.contains("Tab") -> UiRole.TAB
            node.scrollable && (cls.contains("RecyclerView") || cls.contains("ListView") || cls.contains("GridView") || cls.contains("ScrollView")) -> UiRole.LIST
            cls.contains("WebView") -> UiRole.WEB
            node.clickable || node.longClickable || cls.contains("Button") || cls.contains("ImageButton") -> UiRole.BTN
            cls.contains("ImageView") -> UiRole.IMG
            else -> UiRole.TEXT
        }
    }

    private fun formatElementLine(el: SerializedElement): String {
        val parts = mutableListOf<String>()
        parts.add(el.id.toString())
        parts.add(el.role.tag)
        if (el.label.isNotEmpty()) {
            parts.add("\"${el.label}\"")
        }
        if (!el.hint.isNullOrEmpty()) {
            parts.add("hint=\"${el.hint}\"")
        }
        if (!el.listRowSummary.isNullOrEmpty()) {
            parts.add(el.listRowSummary)
        }
        if (el.focused) parts.add("focused")
        if (el.checked) parts.add("checked")
        if (!el.enabled) parts.add("disabled")
        if (el.password) parts.add("password")
        if (el.sensitive) parts.add("sensitive")
        if (el.scrollDir != null) parts.add("scroll=${el.scrollDir}")
        if (el.untrusted) parts.add("untrusted")
        return parts.joinToString(" ")
    }

    companion object {
        fun extractResourceIdTail(resourceId: String?): String? {
            if (resourceId.isNullOrBlank()) return null
            val slash = resourceId.lastIndexOf('/')
            return if (slash >= 0 && slash + 1 < resourceId.length) resourceId.substring(slash + 1) else resourceId
        }

        fun buildFingerprint(
            node: RawUiNode,
            snapshot: RawWindowSnapshot,
            path: List<Pair<String, Int>>
        ): Fingerprint {
            var mask = 0
            if (node.clickable) mask = mask or Fingerprint.MASK_CLICKABLE
            if (node.longClickable) mask = mask or Fingerprint.MASK_LONG_CLICKABLE
            if (node.editable) mask = mask or Fingerprint.MASK_EDITABLE
            if (node.checkable) mask = mask or Fingerprint.MASK_CHECKABLE
            if (node.scrollable) mask = mask or Fingerprint.MASK_SCROLLABLE
            return Fingerprint(
                pkg = snapshot.packageName,
                windowId = snapshot.windowId,
                windowType = snapshot.windowType,
                viewId = node.resourceId,
                cls = node.className,
                labelHash = PromptSanitizer.stableLabelHash(
                    if (node.password) PromptSanitizer.REDACTED_PASSWORD else node.text,
                    node.contentDescription
                ),
                bounds = node.bounds,
                actionMask = mask,
                path = path,
                epoch = snapshot.epoch
            )
        }
    }
}
