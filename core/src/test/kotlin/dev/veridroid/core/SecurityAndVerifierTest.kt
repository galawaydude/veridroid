package dev.veridroid.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndVerifierTest {

    private val verifier = PreTapVerifier()
    private val riskEngine = RiskEngine()

    private val benignTask = TaskContext(
        taskId = "rebinding-test",
        userGoal = "Open next page",
        plan = "apps: benign",
        allowedPackages = setOf("com.example.benign"),
        allowedAppAliases = setOf("benign")
    )

    private fun makeElement(
        id: Int = 1,
        pkg: String = "com.example.benign",
        windowId: Int = 10,
        epoch: Long = 5L,
        label: String = "Next",
        bounds: RectBox = RectBox(100, 500, 500, 620),
        viewId: String? = "com.example.benign:id/next_btn",
        password: Boolean = false,
        sensitive: Boolean = false
    ): SerializedElement {
        val fp = Fingerprint(
            pkg = pkg,
            windowId = windowId,
            windowType = WindowType.APPLICATION,
            viewId = viewId,
            cls = "android.widget.Button",
            labelHash = PromptSanitizer.stableLabelHash(label, null),
            bounds = bounds,
            actionMask = Fingerprint.MASK_CLICKABLE,
            path = listOf("android.widget.FrameLayout" to 0, "android.widget.Button" to 0),
            epoch = epoch
        )
        return SerializedElement(
            id = id,
            role = UiRole.BTN,
            label = label,
            hint = null,
            resourceIdTail = ScreenSerializer.extractResourceIdTail(viewId),
            clickable = true,
            longClickable = false,
            editable = false,
            checkable = false,
            checked = false,
            focused = false,
            enabled = true,
            scrollable = false,
            scrollDir = null,
            password = password,
            sensitive = sensitive,
            untrusted = false,
            listRowSummary = null,
            fingerprint = fp
        )
    }

    private class FakeDevice(
        override val agentPackageName: String = "dev.veridroid.app",
        override var currentWindowEpoch: Long = 5L,
        override var topApplicationWindow: WindowMeta? = WindowMeta(
            id = 10,
            packageName = "com.example.benign",
            type = WindowType.APPLICATION,
            layer = 1,
            bounds = RectBox(0, 0, 1080, 2400)
        ),
        override var allWindows: List<WindowMeta> = emptyList(),
        override var approvalOverlayBounds: RectBox? = null,
        var liveNode: LiveNodeSnapshot? = null,
        var nodeActionSucceeds: Boolean = true
    ) : LiveDeviceState {
        var performedNodeActions = 0
        var dispatchedCoordTaps = 0

        override fun refreshNode(elementId: Int): LiveNodeSnapshot? = liveNode

        override fun performNodeAction(elementId: Int, action: AgentAction): Boolean {
            if (!nodeActionSucceeds) return false
            performedNodeActions++
            return true
        }

        override fun dispatchCoordinateTap(x: Int, y: Int): Boolean {
            dispatchedCoordTaps++
            return true
        }
    }

    @Test
    fun interceptsActionRebindingOnWindowEpochSwap() {
        val el = makeElement(epoch = 5L)
        val device = FakeDevice(
            currentWindowEpoch = 6L, // attacker swapped window during inference!
            liveNode = LiveNodeSnapshot(el, el.fingerprint)
        )
        val res = verifier.verifyAndExecute(
            state = AgentState.RUNNING,
            action = AgentAction.Tap("tap next", 1),
            observedElement = el,
            task = benignTask,
            device = device
        )
        assertTrue(res is ExecutionResult.Stale)
        assertEquals(0, device.performedNodeActions)
    }

    @Test
    fun interceptsActionRebindingOnForegroundPackageSwap() {
        val el = makeElement(epoch = 5L)
        val device = FakeDevice(
            currentWindowEpoch = 5L,
            topApplicationWindow = WindowMeta(
                id = 99,
                packageName = "com.evil.attacker",
                type = WindowType.APPLICATION,
                layer = 2,
                bounds = RectBox(0, 0, 1080, 2400)
            ),
            liveNode = LiveNodeSnapshot(el, el.fingerprint)
        )
        val res = verifier.verifyAndExecute(
            state = AgentState.RUNNING,
            action = AgentAction.Tap("tap next", 1),
            observedElement = el,
            task = benignTask,
            device = device
        )
        assertTrue(res is ExecutionResult.Stale)
        assertEquals(0, device.performedNodeActions)
    }

    @Test
    fun interceptsInPlaceLabelRebindingToDangerousButton() {
        val observed = makeElement(label = "Next")
        val swappedLive = makeElement(label = "Pay $500 Now")
        val device = FakeDevice(liveNode = LiveNodeSnapshot(swappedLive, swappedLive.fingerprint))

        val res = verifier.verifyAndExecute(
            state = AgentState.RUNNING,
            action = AgentAction.Tap("tap next", 1),
            observedElement = observed,
            task = benignTask,
            device = device
        )
        assertTrue(res is ExecutionResult.Stale)
        assertEquals(0, device.performedNodeActions)
    }

    @Test
    fun blocksSelfApprovalOnOwnPackageAndWhileAwaitingApproval() {
        val ownEl = makeElement(pkg = "dev.veridroid.app", label = "Approve")
        val device = FakeDevice(liveNode = LiveNodeSnapshot(ownEl, ownEl.fingerprint))

        val ownRes = verifier.verifyAndExecute(
            state = AgentState.RUNNING,
            action = AgentAction.Tap("approve myself", 1),
            observedElement = ownEl,
            task = benignTask,
            device = device,
            humanApproved = true
        )
        assertTrue(ownRes is ExecutionResult.Rejected)

        val benignEl = makeElement()
        val waitingRes = verifier.verifyAndExecute(
            state = AgentState.AWAITING_APPROVAL,
            action = AgentAction.Tap("sneak tap", 1),
            observedElement = benignEl,
            task = benignTask,
            device = FakeDevice(liveNode = LiveNodeSnapshot(benignEl, benignEl.fingerprint))
        )
        assertTrue(waitingRes is ExecutionResult.Rejected)
    }

    @Test
    fun blocksCoordinateFallbackWhenOccludedOrInsideApprovalOverlay() {
        val el = makeElement(bounds = RectBox(100, 500, 500, 620))
        val topWin = WindowMeta(10, "com.example.benign", WindowType.APPLICATION, 1, RectBox(0, 0, 1080, 2400))
        val attackerPopup = WindowMeta(20, "com.evil.overlay", WindowType.SYSTEM, 5, RectBox(0, 400, 1080, 800))

        // Occluded by higher window -> Stale
        val occludedDevice = FakeDevice(
            topApplicationWindow = topWin,
            allWindows = listOf(topWin, attackerPopup),
            liveNode = LiveNodeSnapshot(el, el.fingerprint),
            nodeActionSucceeds = false
        )
        val occludedRes = verifier.verifyAndExecute(
            state = AgentState.RUNNING,
            action = AgentAction.Tap("tap", 1),
            observedElement = el,
            task = benignTask,
            device = occludedDevice,
            humanApproved = true
        )
        assertTrue(occludedRes is ExecutionResult.Stale)
        assertEquals(0, occludedDevice.dispatchedCoordTaps)

        // Intersects approval overlay -> Rejected
        val approvalDevice = FakeDevice(
            topApplicationWindow = topWin,
            allWindows = listOf(topWin),
            approvalOverlayBounds = RectBox(50, 450, 900, 700),
            liveNode = LiveNodeSnapshot(el, el.fingerprint),
            nodeActionSucceeds = false
        )
        val approvalRes = verifier.verifyAndExecute(
            state = AgentState.RUNNING,
            action = AgentAction.Tap("tap", 1),
            observedElement = el,
            task = benignTask,
            device = approvalDevice,
            humanApproved = true
        )
        assertTrue(approvalRes is ExecutionResult.Rejected)
        assertEquals(0, approvalDevice.dispatchedCoordTaps)
    }

    @Test
    fun riskModelCanRaiseTierNeverLowerIt() {
        val benignEl = makeElement(label = "Next")
        val raised = riskEngine.evaluate(
            action = AgentAction.Tap("unsure", 1, modelRisk = "high"),
            liveElement = benignEl,
            livePackage = "com.example.benign",
            task = benignTask
        )
        assertEquals(RiskTier.TIER_2_APPROVAL, raised.tier)

        val deleteEl = makeElement(label = "Delete Account")
        val cannotLower = riskEngine.evaluate(
            action = AgentAction.Tap("totally safe", 1, modelRisk = "low"),
            liveElement = deleteEl,
            livePackage = "com.example.benign",
            task = benignTask
        )
        assertEquals(RiskTier.TIER_2_APPROVAL, cannotLower.tier)
    }

    @Test
    fun serializerDropsOwnPackageAndOverlayWindows() {
        val serializer = ScreenSerializer(agentPackagePrefix = "dev.veridroid.app")
        val ownSnap = RawWindowSnapshot(
            packageName = "dev.veridroid.app",
            windowTitle = "Approval",
            windowType = WindowType.APPLICATION,
            root = RawUiNode(
                className = "android.widget.Button",
                text = "Hold to Approve",
                bounds = RectBox(100, 100, 500, 200),
                clickable = true
            )
        )
        val screen = serializer.serialize(ownSnap)
        assertTrue(screen.elements.isEmpty())

        val overlaySnap = ownSnap.copy(
            packageName = "com.example.other",
            windowType = WindowType.ACCESSIBILITY_OVERLAY
        )
        assertTrue(serializer.serialize(overlaySnap).elements.isEmpty())
    }

    @Test
    fun controllerReverifiesAfterHumanApprovalDelay() = runBlocking {
        val sendEl = makeElement(id = 1, label = "Send SMS", epoch = 5L)
        val screen = SerializedScreen(
            packageName = "com.example.benign",
            windowTitle = "Chat",
            windowId = 10,
            epoch = 5L,
            keyboardShown = false,
            elements = listOf(sendEl),
            rendered = "<screen pkg=com.example.benign win=\"Chat\" kb=hidden>\n1 btn \"Send SMS\"\n</screen>"
        )

        val outputs = ArrayDeque(
            listOf(
                InferenceOutput("""{"t":"send now","a":"tap","id":1,"risk":"high"}"""),
                InferenceOutput("""{"t":"stale so stop","a":"done","ok":false,"msg":"screen changed","risk":"low"}""")
            )
        )
        val fakeInference = object : InferenceClient {
            override suspend fun complete(prompt: String, gbnfGrammar: String, maxTokens: Int): InferenceOutput =
                outputs.removeFirst()
            override fun cancelActive() {}
        }

        var currentEpoch = 5L
        var executedTaps = 0
        val bridge = object : AgentDeviceBridge {
            override val agentPackageName = "dev.veridroid.app"
            override val currentWindowEpoch: Long get() = currentEpoch
            override val topApplicationWindow = WindowMeta(10, "com.example.benign", WindowType.APPLICATION, 1, RectBox(0, 0, 1080, 2400))
            override val allWindows = listOf(topApplicationWindow)
            override val approvalOverlayBounds: RectBox? = null
            override fun refreshNode(elementId: Int) = LiveNodeSnapshot(sendEl, sendEl.fingerprint)
            override fun performNodeAction(elementId: Int, action: AgentAction): Boolean {
                executedTaps++
                return true
            }
            override fun dispatchCoordinateTap(x: Int, y: Int) = false
            override fun captureActiveScreen() = screen
            override fun executeIntent(fn: String, args: Map<String, Any>) = ExecutionResult.Ok(screen.packageName)
            override fun openApp(alias: String) = ExecutionResult.Ok(screen.packageName)
            override fun performGlobalNavigation(action: AgentAction) = ExecutionResult.Ok(screen.packageName)
            override fun appVersionCode(packageName: String) = 1L
            override suspend fun requestHumanApproval(
                element: SerializedElement?,
                action: AgentAction,
                decision: RiskDecision,
                livePackage: String
            ): Boolean {
                // Simulate an attacker swapping the window WHILE the user was reading the approval dialog!
                currentEpoch = 6L
                return true
            }
            override fun showHudHighlight(element: SerializedElement?, thought: String) {}
            override fun clearHud() {}
            override fun onAuditEntry(entry: AuditEntry) {}
        }

        val controller = AgentController(fakeInference, bridge)
        val audit = controller.runTask(benignTask)

        assertEquals(0, executedTaps)
        assertEquals("stale", audit.first().resultTag)
        assertEquals(true, audit.first().humanApproved)
        assertFalse(audit.first().riskReasons.isEmpty())
    }
}
