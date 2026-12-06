package dev.veridroid.core

/**
 * Abstract view of live platform state needed by PreTapVerifier,
 * enabling deterministic unit testing of Action Rebinding attacks on JVM
 * while binding directly to Android AccessibilityService on device.
 */
interface LiveDeviceState {
    val agentPackageName: String
    val currentWindowEpoch: Long
    val topApplicationWindow: WindowMeta?
    val allWindows: List<WindowMeta>
    val approvalOverlayBounds: RectBox?

    /** Refreshes the cached node handle from the OS and returns its live state, or null if gone. */
    fun refreshNode(elementId: Int): LiveNodeSnapshot?

    /** Performs node-bound AccessibilityNodeInfo.performAction (not blind pixels). */
    fun performNodeAction(elementId: Int, action: AgentAction): Boolean

    /** Coordinate gesture fallback (only used when node action fails and occlusion check passes). */
    fun dispatchCoordinateTap(x: Int, y: Int): Boolean
}

data class WindowMeta(
    val id: Int,
    val packageName: String,
    val type: WindowType,
    val layer: Int,
    val bounds: RectBox
)

data class LiveNodeSnapshot(
    val element: SerializedElement,
    val fingerprint: Fingerprint
)

/**
 * Android port of PUSV (Pre-Execution UI State Verification) defending against
 * Action Rebinding attacks (arXiv:2601.12349).
 *
 * Guarantees:
 * 1. Rejects any action unless state == RUNNING.
 * 2. Never targets the agent's own package or overlay bounds.
 * 3. Verifies windowEpoch and top APPLICATION window/package before touching any node.
 * 4. Calls node.refresh() and checks live Fingerprint (strict bounds + label for Tier >= 2).
 * 5. Prefers component-bound performAction over pixel coordinates; checks window occlusion before fallback.
 * 6. Re-runs the ENTIRE verification chain after human approval delay.
 */
class PreTapVerifier(
    private val riskEngine: RiskEngine = RiskEngine(),
    private val lowRiskBoundsTolerancePx: Int = 48
) {
    fun verifyAndExecute(
        state: AgentState,
        action: AgentAction,
        observedElement: SerializedElement,
        task: TaskContext,
        device: LiveDeviceState,
        humanApproved: Boolean = false
    ): ExecutionResult {
        if (state != AgentState.RUNNING) {
            return ExecutionResult.Rejected("executor_not_running:$state")
        }

        val fp = observedElement.fingerprint

        // 0. Never act on own UI
        if (fp.pkg == device.agentPackageName || fp.pkg.startsWith(device.agentPackageName)) {
            return ExecutionResult.Rejected("own_package_blocked")
        }

        // 1. Window-level check: nothing launched, closed, or refocused during inference
        if (device.currentWindowEpoch != fp.epoch) {
            return ExecutionResult.Stale("window_epoch_changed:${fp.epoch}->${device.currentWindowEpoch}")
        }
        val topApp = device.topApplicationWindow
        if (topApp == null || topApp.id != fp.windowId || topApp.packageName != fp.pkg) {
            return ExecutionResult.Stale(
                reason = "foreground_window_changed",
                foregroundPkg = topApp?.packageName.orEmpty()
            )
        }

        // 2. Node-level check: refresh cached handle and compare live fingerprint
        val refreshed = device.refreshNode(observedElement.id)
            ?: return ExecutionResult.Stale("node_gone_on_refresh", topApp.packageName)
        val liveFp = refreshed.fingerprint
        val liveEl = refreshed.element

        // Evaluate risk on the LIVE node first so we know whether strict bounds apply
        val riskDecision = riskEngine.evaluate(
            action = action,
            liveElement = liveEl,
            livePackage = topApp.packageName,
            task = task
        )
        val isRisky = riskDecision.tier.level >= RiskTier.TIER_2_APPROVAL.level

        val labelOk = (liveFp.labelHash == fp.labelHash) || (!isRisky && action.isScrollOrNav)
        val boundsOk = if (isRisky) {
            liveFp.bounds == fp.bounds
        } else {
            liveFp.bounds.near(fp.bounds, tolerancePx = lowRiskBoundsTolerancePx)
        }
        val sameIdentity = liveFp.pkg == fp.pkg &&
            liveFp.windowId == fp.windowId &&
            liveFp.cls == fp.cls &&
            liveFp.viewId == fp.viewId &&
            liveFp.path == fp.path &&
            labelOk &&
            boundsOk

        if (!sameIdentity) {
            return ExecutionResult.Stale("fingerprint_mismatch", topApp.packageName)
        }

        // 3. Risk Gate (on live node)
        if (riskDecision.tier == RiskTier.TIER_3_USER_ONLY) {
            return ExecutionResult.Blocked("tier3:${riskDecision.reasons.joinToString(",")}")
        }
        if (riskDecision.tier == RiskTier.TIER_2_APPROVAL && !humanApproved) {
            return ExecutionResult.PendingApproval(riskDecision)
        }

        // 4. Component-bound actuation first (not blind pixels)
        val acted = device.performNodeAction(observedElement.id, action)
        if (acted) {
            return ExecutionResult.Ok(topApp.packageName)
        }

        // 5. Gesture fallback ONLY for taps, ONLY with occlusion + approval-overlay check, and raises tier to 2
        if (action is AgentAction.Tap) {
            if (!humanApproved) {
                val escalated = riskEngine.evaluate(
                    action = action,
                    liveElement = liveEl,
                    livePackage = topApp.packageName,
                    task = task,
                    usedCoordinateFallback = true
                )
                return ExecutionResult.PendingApproval(escalated)
            }
            val cx = liveFp.bounds.centerX
            val cy = liveFp.bounds.centerY
            val approvalBox = device.approvalOverlayBounds
            if (approvalBox != null && approvalBox.containsPoint(cx, cy)) {
                return ExecutionResult.Rejected("tap_intersects_approval_overlay")
            }
            val coveredByHigherWindow = device.allWindows.any { w ->
                w.layer > topApp.layer &&
                    w.type != WindowType.ACCESSIBILITY_OVERLAY &&
                    w.bounds.containsPoint(cx, cy)
            }
            if (coveredByHigherWindow) {
                return ExecutionResult.Stale("target_occluded_by_higher_window", topApp.packageName)
            }
            val tapped = device.dispatchCoordinateTap(cx, cy)
            return if (tapped) ExecutionResult.Ok(topApp.packageName) else ExecutionResult.Failed("gesture_dispatch_failed")
        }

        return ExecutionResult.Failed("perform_action_failed")
    }
}
