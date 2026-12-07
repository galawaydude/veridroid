package dev.veridroid.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.veridroid.core.AgentController
import dev.veridroid.core.IntentCatalog
import dev.veridroid.core.TaskContext
import dev.veridroid.llama.LlamaEngine
import dev.veridroid.llama.ScriptedMockInferenceClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Process-scoped holder keeping the warm LlamaEngine alive across Activity backgrounding
 * (when VeriDroid minimizes itself to control another app) so subsequent tasks have 0ms load wait.
 */
object SharedLlamaHolder {
    @Volatile
    var engine: LlamaEngine? = null
        private set

    @Volatile
    var loadedModelName: String? = null
        private set

    @Volatile
    var isLoading: Boolean = false
        private set

    @Volatile
    var lastLoadMs: Long = 0L
        private set

    suspend fun ensureLoaded(modelFile: File, nativeLibDir: String, threads: Int): LlamaEngine =
        withContext(Dispatchers.IO) {
            val existing = engine
            if (existing != null && existing.isLoaded && loadedModelName == modelFile.name) {
                return@withContext existing
            }
            isLoading = true
            try {
                val e = existing ?: LlamaEngine(appendEmptyThinkBlock = true).also { engine = it }
                val t0 = System.currentTimeMillis()
                val ok = e.loadModel(
                    modelPath = modelFile.absolutePath,
                    nativeLibDir = nativeLibDir,
                    contextSize = 2048,
                    threads = threads
                )
                lastLoadMs = System.currentTimeMillis() - t0
                if (ok) loadedModelName = modelFile.name
                e
            } finally {
                isLoading = false
            }
        }
}

/**
 * Sideload-first launcher UI with:
 *  - Async background model preloading (zero UI-thread freeze!)
 *  - Auto-minimizing (`moveTaskToBack`) when running a task so the target app is immediately visible
 *  - Fast-path (<20ms) Intent routing + warm on-device Qwen3.5-2B fallback
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var taskInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 48)
        }

        val title = TextView(this).apply {
            text = "VeriDroid — Offline Verified Phone Agent"
            textSize = 20f
            setPadding(0, 0, 0, 16)
        }
        statusView = TextView(this).apply {
            textSize = 13f
            setPadding(0, 0, 0, 20)
        }

        val onboardingBtn = Button(this).apply {
            text = "1. Open Accessibility Settings (Allow Restricted Settings first)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        val batteryBtn = Button(this).apply {
            text = "2. OEM Battery Survival Guide (dontkillmyapp.com)"
            setOnClickListener {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/")))
            }
        }

        taskInput = EditText(this).apply {
            hint = "Task (e.g., Set an alarm for 7:30 labeled Gym)"
            setPadding(16, 24, 16, 24)
        }

        val runBtn = Button(this).apply {
            text = "Run Offline Task"
            setOnClickListener { launchTask(useScriptedM0 = false) }
        }
        val m0Btn = Button(this).apply {
            text = "Run M0 Scripted Pipeline Check (No Model)"
            setOnClickListener { launchTask(useScriptedM0 = true) }
        }
        val stopBtn = Button(this).apply {
            text = "Emergency Stop"
            setOnClickListener {
                AgentAccessibilityService.instance?.activeController?.pause("ui_stop_button")
                stopService(Intent(this@MainActivity, AgentForegroundService::class.java))
                appendLog("Paused by user.")
            }
        }

        logView = TextView(this).apply {
            textSize = 12f
            setPadding(0, 20, 0, 0)
            text = "Audit log ready.\n"
        }

        root.addView(title)
        root.addView(statusView)
        root.addView(onboardingBtn)
        root.addView(batteryBtn)
        root.addView(taskInput)
        root.addView(runBtn)
        root.addView(m0Btn)
        root.addView(stopBtn)
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        // Preload local GGUF asynchronously on background thread so tapping Run has 0ms load delay
        preloadModelInBackground()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun preloadModelInBackground() {
        val modelFile = findLocalModels().firstOrNull() ?: return
        if (SharedLlamaHolder.engine?.isLoaded == true || SharedLlamaHolder.isLoading) return
        scope.launch {
            refreshStatus()
            SharedLlamaHolder.ensureLoaded(
                modelFile = modelFile,
                nativeLibDir = applicationInfo.nativeLibraryDir,
                threads = AgentForegroundService.recommendedThreads
            )
            refreshStatus()
            appendLog("Model warm: ${modelFile.name} (${SharedLlamaHolder.lastLoadMs}ms, ctx=2048)")
        }
    }

    private fun refreshStatus() {
        val svcConnected = AgentAccessibilityService.instance != null
        val models = findLocalModels()
        val modelState = when {
            SharedLlamaHolder.engine?.isLoaded == true -> "WARM (${SharedLlamaHolder.loadedModelName}, ${SharedLlamaHolder.lastLoadMs}ms)"
            SharedLlamaHolder.isLoading -> "LOADING IN BACKGROUND..."
            models.isNotEmpty() -> "FOUND (${models.first().name})"
            else -> "None found"
        }
        statusView.text = buildString {
            appendLine("Accessibility Service: ${if (svcConnected) "CONNECTED" else "NOT ENABLED"}")
            appendLine("Local GGUF Engine: $modelState")
            appendLine("Fast-Path Intents: ENABLED (<20ms for alarms/timers/settings/maps)")
        }
    }

    private fun findLocalModels(): List<File> =
        File(filesDir, "models").listFiles { f -> f.extension.equals("gguf", ignoreCase = true) }?.toList()
            ?: emptyList()

    private fun launchTask(useScriptedM0: Boolean) {
        val svc = AgentAccessibilityService.instance
        if (svc == null) {
            appendLog("Enable VeriDroid Accessibility Service first.")
            return
        }
        val goal = taskInput.text.toString().trim().ifEmpty { "Set an alarm for 7:30 labeled Gym" }

        startForegroundService(Intent(this, AgentForegroundService::class.java))
        appendLog("Starting task: $goal")

        // Minimize VeriDroid so the target app (or launcher) is immediately visible to the user & service
        moveTaskToBack(true)

        scope.launch(Dispatchers.Default) {
            // Brief settle for window transition before observing
            delay(250L)

            val client = if (useScriptedM0) {
                ScriptedMockInferenceClient(
                    listOf(
                        """{"t":"alarm is a standard intent","a":"intent","fn":"set_alarm","args":{"hour":7,"minute":30,"label":"Gym"},"risk":"low"}""",
                        """{"t":"alarm intent launched","a":"done","ok":true,"msg":"Alarm composer opened","risk":"low"}"""
                    )
                )
            } else {
                val modelFile = findLocalModels().firstOrNull()
                if (modelFile == null) {
                    runOnUiThread { appendLog("No .gguf file in ${File(filesDir, "models").absolutePath}.") }
                    return@launch
                }
                SharedLlamaHolder.ensureLoaded(
                    modelFile = modelFile,
                    nativeLibDir = applicationInfo.nativeLibraryDir,
                    threads = AgentForegroundService.recommendedThreads
                )
            }

            val task = TaskContext(
                taskId = UUID.randomUUID().toString().take(8),
                userGoal = goal,
                plan = "intent-first with verified GUI fallback",
                allowedPackages = IntentCatalog.defaultAppAliases.values.flatten().toSet(),
                allowedAppAliases = IntentCatalog.defaultAppAliases.keys
            )
            val controller = AgentController(inference = client, device = svc)
            svc.activeController = controller
            svc.activeTask = task

            val audit = controller.runTask(task)
            runOnUiThread {
                for (entry in audit) {
                    appendLog("Step ${entry.stepIndex}: ${entry.actionSummary} -> ${entry.resultTag} (tier=${entry.riskTier}, prefill=${entry.prefillMs}ms, decode=${entry.decodeMs}ms)")
                }
                stopService(Intent(this@MainActivity, AgentForegroundService::class.java))
            }
        }
    }

    private fun appendLog(msg: String) {
        logView.append("$msg\n")
    }

    override fun onDestroy() {
        // Note: intentionally keep SharedLlamaHolder warm across activity backgrounding
        scope.cancel()
        super.onDestroy()
    }
}
