package dev.veridroid.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.veridroid.core.AgentAction
import dev.veridroid.core.RectBox
import dev.veridroid.core.RiskDecision
import dev.veridroid.core.SerializedElement
import kotlinx.coroutines.CompletableDeferred

/**
 * Renders two separate TYPE_ACCESSIBILITY_OVERLAY windows (requiring no extra overlay permission):
 *  1. Non-touchable, non-focusable Bounding-Box HUD highlighting the planned target & thought.
 *  2. Blocking Tier-2 Press-and-Hold Approval Overlay displaying ground-truth live node metadata,
 *     with `filterTouchesWhenObscured = true` and excluded from observation & gesture dispatch.
 */
class OverlayController(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var hudView: HudCanvasView? = null
    private var approvalView: View? = null

    @Volatile
    var activeApprovalBounds: RectBox? = null
        private set

    fun showHud(element: SerializedElement?, thought: String) {
        mainHandler.post {
            val existing = hudView
            if (existing != null) {
                existing.update(element?.fingerprint?.bounds, thought)
                return@post
            }
            val view = HudCanvasView(context).apply {
                update(element?.fingerprint?.bounds, thought)
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            runCatching {
                wm.addView(view, params)
                hudView = view
            }
        }
    }

    fun clearHud() {
        mainHandler.post {
            hudView?.let { v ->
                runCatching { wm.removeView(v) }
            }
            hudView = null
        }
    }

    /**
     * Shows a blocking approval card showing OS-verified ground truth (app package, live label,
     * risk rules) with model thought explicitly demoted to secondary text. Requires press-and-hold
     * (450 ms) to approve so stray taps cannot confirm irreversible actions.
     */
    suspend fun requestApproval(
        element: SerializedElement?,
        action: AgentAction,
        decision: RiskDecision,
        livePackage: String
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        mainHandler.post {
            dismissApprovalLocked()

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#EE141820"))
                setPadding(44, 36, 44, 36)
                filterTouchesWhenObscured = true
            }

            fun addText(text: String, sizeSp: Float, color: Int) {
                card.addView(
                    TextView(context).apply {
                        this.text = text
                        textSize = sizeSp
                        setTextColor(color)
                        setPadding(0, 0, 0, 14)
                    }
                )
            }

            addText("VeriDroid Approval Required (Tier ${decision.tier.level})", 17f, Color.parseColor("#FFB74D"))
            addText("App (OS verified): $livePackage", 14f, Color.WHITE)
            addText("Action: ${action.javaClass.simpleName}", 14f, Color.WHITE)
            if (element != null) {
                addText("Live Control: [${element.role.tag}] \"${element.label}\"", 14f, Color.WHITE)
            }
            if (action is AgentAction.TypeText) {
                addText("Text to type: \"${action.text}\"", 14f, Color.WHITE)
            }
            addText("Rules triggered: ${decision.reasons.joinToString(", ")}", 12f, Color.parseColor("#FF8A80"))
            addText("Model note (untrusted): ${action.thought}", 12f, Color.parseColor("#B0BEC5"))

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 16, 0, 0)
            }

            val cancelBtn = Button(context).apply {
                text = "Cancel"
                filterTouchesWhenObscured = true
                setOnClickListener {
                    dismissApprovalLocked()
                    deferred.complete(false)
                }
            }

            val holdBtn = Button(context).apply {
                text = "Hold to Approve (0.5s)"
                filterTouchesWhenObscured = true
                var holdRunnable: Runnable? = null
                setOnTouchListener { v, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            text = "Holding..."
                            val r = Runnable {
                                dismissApprovalLocked()
                                deferred.complete(true)
                            }
                            holdRunnable = r
                            mainHandler.postDelayed(r, 450L)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            holdRunnable?.let { mainHandler.removeCallbacks(it) }
                            holdRunnable = null
                            text = "Hold to Approve (0.5s)"
                            v.performClick()
                            true
                        }
                        else -> false
                    }
                }
            }

            row.addView(cancelBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(holdBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
            card.addView(row)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM
                y = 64
            }

            val added = runCatching {
                wm.addView(card, params)
                approvalView = card
                card.post {
                    val loc = IntArray(2)
                    card.getLocationOnScreen(loc)
                    activeApprovalBounds = RectBox(loc[0], loc[1], loc[0] + card.width, loc[1] + card.height)
                }
            }.isSuccess

            if (!added) {
                deferred.complete(false)
            }
        }
        return deferred.await()
    }

    fun dismissApproval() {
        mainHandler.post { dismissApprovalLocked() }
    }

    private fun dismissApprovalLocked() {
        approvalView?.let { v -> runCatching { wm.removeView(v) } }
        approvalView = null
        activeApprovalBounds = null
    }

    private class HudCanvasView(context: Context) : View(context) {
        private var box: RectBox? = null
        private var label: String = ""

        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC0D1117")
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
        }

        fun update(bounds: RectBox?, thought: String) {
            box = bounds
            label = thought.take(80)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            box?.let { b ->
                canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), boxPaint)
            }
            if (label.isNotEmpty()) {
                val pad = 24f
                val w = textPaint.measureText(label) + pad * 2
                val top = 96f
                canvas.drawRoundRect(32f, top, 32f + w, top + 72f, 24f, 24f, pillBg)
                canvas.drawText(label, 32f + pad, top + 48f, textPaint)
            }
        }
    }
}
