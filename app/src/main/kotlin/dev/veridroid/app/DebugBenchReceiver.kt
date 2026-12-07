package dev.veridroid.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.veridroid.core.AgentAction
import dev.veridroid.core.AgentController
import dev.veridroid.core.AgentState
import dev.veridroid.core.IntentCatalog
import dev.veridroid.core.PreTapVerifier
import dev.veridroid.core.TaskContext
import dev.veridroid.llama.LlamaEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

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
            ACTION_BENCH_LIVE_TASK -> handleLiveTask(context, intent)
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

    /**
     * M1 live on-device test: loads a GGUF from `filesDir/models/` into the embedded
     * `LlamaEngine` JNI, runs AgentController with dynamic GBNF + KV-prefix reuse, and
     * logs per-step prefill/decode timings and execution results.
     */
    private fun handleLiveTask(context: Context, intent: Intent) {
        val goal = intent.getStringExtra("goal") ?: "Set an alarm for 7:30 labeled Gym"
        val maxSteps = intent.getIntExtra("max_steps", 2)
        val modelName = intent.getStringExtra("model") ?: "Qwen3.5-2B-Q4_0.gguf"
        val modelFile = File(File(context.filesDir, "models"), modelName)
        if (!modelFile.isFile) {
            Log.e(TAG, "LIVE_TASK_ERROR missing_model=${modelFile.absolutePath}")
            return
        }

        scope.launch(Dispatchers.Default) {
            val engine = LlamaEngine(appendEmptyThinkBlock = true)
            val tLoad0 = System.currentTimeMillis()
            val loaded = engine.loadModel(
                modelPath = modelFile.absolutePath,
                nativeLibDir = context.applicationInfo.nativeLibraryDir,
                contextSize = 4096,
                threads = 4
            )
            val loadMs = System.currentTimeMillis() - tLoad0
            Log.i(TAG, "LIVE_TASK_LOAD loaded=$loaded loadMs=$loadMs libDir=${context.applicationInfo.nativeLibraryDir}")
            if (!loaded) return@launch

            try {
                val task = TaskContext(
                    taskId = "m1-live",
                    userGoal = goal,
                    plan = "intent-first with verified GUI fallback",
                    allowedPackages = IntentCatalog.defaultAppAliases.values.flatten().toSet(),
                    allowedAppAliases = IntentCatalog.defaultAppAliases.keys,
                    maxSteps = maxSteps
                )
                val controller = AgentController(inference = engine, device = service)
                service.activeController = controller
                service.activeTask = task
                val audit = controller.runTask(task)
                for (e in audit) {
                    Log.i(
                        TAG,
                        "LIVE_TASK_STEP step=${e.stepIndex} action=${e.actionSummary} " +
                            "result=${e.resultTag} tier=${e.riskTier} " +
                            "prefillMs=${e.prefillMs} decodeMs=${e.decodeMs} pkg=${e.packageName}"
                    )
                }
                Log.i(TAG, "LIVE_TASK_DONE steps=${audit.size}")
            } finally {
                engine.close()
            }
        }
    }

    companion object {
        const val TAG = "VeriDroidBench"
        const val ACTION_BENCH_SERIALIZE = "dev.veridroid.app.BENCH_SERIALIZE"
        const val ACTION_BENCH_REBINDING = "dev.veridroid.app.BENCH_REBINDING"
        const val ACTION_BENCH_BG_CLICK = "dev.veridroid.app.BENCH_BG_CLICK"
        const val ACTION_BENCH_LIVE_TASK = "dev.veridroid.app.BENCH_LIVE_TASK"
    }
}
