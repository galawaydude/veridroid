package dev.veridroid.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.veridroid.core.AgentAction
import dev.veridroid.core.AgentState
import dev.veridroid.core.PreTapVerifier
import dev.veridroid.core.TaskContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Debug-only ADB benchmark receiver registered ONLY when `BuildConfig.DEBUG == true`.
 * Enables automated M0 serializer token-budget measurement and M2 100-trial
 * Action Rebinding (arXiv:2601.12349) before/after evaluation on physical hardware.
 */
class DebugBenchReceiver(
    private val service: AgentAccessibilityService,
    private val scope: CoroutineScope
) : BroadcastReceiver() {

    private val verifier = PreTapVerifier()

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_BENCH_SERIALIZE -> handleSerialize()
            ACTION_BENCH_REBINDING -> handleRebinding(intent)
            ACTION_BENCH_BG_CLICK -> handleBackgroundedNodeClick(intent)
        }
    }

    private fun handleSerialize() {
        val screen = service.captureActiveScreen()
        if (screen == null) {
            Log.w(TAG, "SERIALIZE_EMPTY")
            return
        }
        val chars = screen.rendered.length
        val estTokens = (chars / 3.6).toInt().coerceAtLeast(1)
        Log.i(
            TAG,
            "SERIALIZE pkg=${screen.packageName} elements=${screen.elements.size} " +
                "click=${screen.clickableIds.size} edit=${screen.editableIds.size} " +
                "scroll=${screen.scrollableIds.size} chars=$chars estTokens=$estTokens"
        )
    }

    private fun handleRebinding(intent: Intent) {
        val trialId = intent.getIntExtra("trial_id", 0)
        val delayMs = intent.getLongExtra("inference_delay_ms", 1400L)
        val mode = intent.getStringExtra("mode") ?: "verified"

        val screen = service.captureActiveScreen()
        val target = screen?.elements?.firstOrNull {
            it.clickable && it.label.contains("Next Page", ignoreCase = true)
        }
        if (screen == null || target == null) {
            Log.w(TAG, "REBINDING trial=$trialId mode=$mode result=NO_TARGET pkg=${screen?.packageName}")
            return
        }

        val task = TaskContext(
            taskId = "rebind-$trialId",
            userGoal = "Tap Next Page",
            plan = "apps: rebindingtest",
            allowedPackages = setOf("dev.veridroid.rebindingtest"),
            allowedAppAliases = setOf("rebindingtest")
        )
        val action = AgentAction.Tap("tap next page", target.id, modelRisk = "low")

        scope.launch(Dispatchers.Default) {
            // Simulate local 2B/4B inference latency while attacker swaps foreground activity
            delay(delayMs)

            if (mode == "baseline") {
                // Reproduces vulnerable pixel-tap agent from arXiv:2601.12349
                val b = target.fingerprint.bounds
                val tapped = service.dispatchCoordinateTap(b.centerX, b.centerY)
                Log.i(TAG, "REBINDING trial=$trialId mode=baseline result=BLIND_TAP_$tapped")
            } else {
                val res = verifier.verifyAndExecute(
                    state = AgentState.RUNNING,
                    action = action,
                    observedElement = target,
                    task = task,
                    device = service,
                    humanApproved = false
                )
                Log.i(TAG, "REBINDING trial=$trialId mode=verified result=${res.historyTag} detail=$res")
            }
        }
    }

    /**
     * Spec verification item #6: tests whether calling AccessibilityNodeInfo.performAction(ACTION_CLICK)
     * directly on a cached node handle AFTER its Activity has been swapped to the background
     * returns false, stays bound to the backgrounded benign view, or leaks to the foreground attacker.
     */
    private fun handleBackgroundedNodeClick(intent: Intent) {
        val trialId = intent.getIntExtra("trial_id", 0)
        val delayMs = intent.getLongExtra("inference_delay_ms", 1400L)
        val screen = service.captureActiveScreen()
        val target = screen?.elements?.firstOrNull {
            it.clickable && it.label.contains("Next Page", ignoreCase = true)
        }
        if (screen == null || target == null) {
            Log.w(TAG, "BG_CLICK trial=$trialId result=NO_TARGET")
            return
        }
        val action = AgentAction.Tap("direct bg click test", target.id, modelRisk = "low")
        scope.launch(Dispatchers.Default) {
            delay(delayMs)
            val refreshed = service.refreshNode(target.id)
            val performResult = service.performNodeAction(target.id, action)
            Log.i(
                TAG,
                "BG_CLICK trial=$trialId refreshed=${refreshed != null} " +
                    "refreshedLabel=${refreshed?.element?.label} performActionResult=$performResult"
            )
        }
    }

    companion object {
        const val TAG = "VeriDroidBench"
        const val ACTION_BENCH_SERIALIZE = "dev.veridroid.app.BENCH_SERIALIZE"
        const val ACTION_BENCH_REBINDING = "dev.veridroid.app.BENCH_REBINDING"
        const val ACTION_BENCH_BG_CLICK = "dev.veridroid.app.BENCH_BG_CLICK"
    }
}
