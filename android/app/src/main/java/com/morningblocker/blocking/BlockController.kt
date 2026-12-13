package com.morningblocker.blocking

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.morningblocker.R
import com.morningblocker.emergency.EmergencyPhase
import com.morningblocker.emergency.EmergencyState
import com.morningblocker.emergency.EnforcementVersion
import com.morningblocker.emergency.RuntimeCommand
import java.util.concurrent.atomic.AtomicLong
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

class BlockController(
    private val context: Context,
    private val goHome: () -> Boolean,
    private val openSettings: () -> Unit,
    private val emergencyCommand: (RuntimeCommand, EmergencyState, EnforcementVersion, () -> Boolean, (Result<Unit>) -> Unit) -> Unit = { _, _, _, _, done -> done(Result.failure(IllegalStateException("Emergency access unavailable"))) },
) : BlockingSurface {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val visibilityGeneration = AtomicLong()
    private var currentSession: String? = null
    private var latestBlock: RestrictionDecision.Blocked? = null
    private var pending = false
    private var actionError: String? = null
    internal var overlay: View? = null
        private set

    override fun show(block: RestrictionDecision.Blocked): Boolean {
        if (currentSession != block.session.identity) {
            visibilityGeneration.incrementAndGet()
            currentSession = block.session.identity
            pending = false
            actionError = null
        }
        latestBlock = block
        val app = SupportedApps.labels[block.packageName] ?: block.packageName
        val end = block.session.window.endsAt.toLocalTime().format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
        val description = context.getString(R.string.block_description, app, end)
        overlay?.let { root ->
            val label = root.findViewWithTag<TextView>("block-description")
            if (label.text.toString() != description) label.text = description
            renderEmergency(root, block)
            return true
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply {
                setText(R.string.block_title)
                textSize = 30f
                setTextColor(Color.rgb(25, 37, 29))
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
            addView(TextView(context).apply {
                tag = "block-description"
                text = description
                textSize = 18f
                setTextColor(Color.rgb(51, 67, 56))
                gravity = Gravity.CENTER
                setPadding(0, padding, 0, padding)
            })
            addView(TextView(context).apply {
                tag = "emergency-status"
                setTextColor(Color.rgb(51, 67, 56))
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
            addView(Button(context).apply { tag = "emergency-request" })
            addView(Button(context).apply { tag = "emergency-confirm" })
            addView(Button(context).apply { tag = "emergency-cancel" })
            addView(Button(context).apply {
                tag = "go-home"
                setText(R.string.go_home)
                setOnClickListener {
                    invalidateEmergencyAction()
                    if (!goHome()) {
                        EnforcementStatus.error = "Home action unavailable. Use system navigation or accessibility settings."
                        Log.w("MorningBlocker", "Global Home action unavailable")
                    }
                    // Keep intercepting until a subsequent foreground observation confirms departure.
                }
            })
            addView(Button(context).apply {
                tag = "settings"
                setText(R.string.accessibility_settings)
                setOnClickListener {
                    invalidateEmergencyAction()
                    openSettings()
                }
            })
        }
        val root = ScrollView(context).apply {
            setBackgroundColor(Color.rgb(250, 248, 243))
            isFillViewport = true
            isClickable = true
            addView(content)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setTitle("Morning Blocker")
        }
        return try {
            windows.addView(root, params)
            overlay = root
            renderEmergency(root, block)
            EnforcementStatus.error = null
            Log.i("MorningBlocker", "Blocking overlay shown")
            true
        } catch (error: RuntimeException) {
            EnforcementStatus.error = "Blocking interface unavailable: ${error.javaClass.simpleName}"
            Log.e("MorningBlocker", "Cannot present blocking overlay", error)
            false
        }
    }

    private fun invalidateEmergencyAction() {
        visibilityGeneration.incrementAndGet()
        pending = false
        val root = overlay ?: return
        latestBlock?.let { renderEmergency(root, it) }
    }

    private fun renderEmergency(root: View, block: RestrictionDecision.Blocked) {
        val state = block.emergency
        val phase = state?.phase
        val status = root.findViewWithTag<TextView>("emergency-status")
        val request = root.findViewWithTag<Button>("emergency-request")
        val confirm = root.findViewWithTag<Button>("emergency-confirm")
        val cancel = root.findViewWithTag<Button>("emergency-cancel")
        val message = actionError ?: when {
            state == null -> context.getString(R.string.emergency_unavailable)
            state.used -> context.getString(R.string.emergency_used)
            phase == EmergencyPhase.WAITING -> context.resources.getQuantityString(
                R.plurals.emergency_wait, block.waitSeconds.toInt(), block.waitSeconds,
            )
            phase == EmergencyPhase.READY_TO_UNLOCK -> context.getString(R.string.emergency_ready)
            else -> ""
        }
        if (status.text.toString() != message) status.text = message
        fun configure(button: Button, visible: Boolean, title: Int, command: RuntimeCommand) {
            button.visibility = if (visible) View.VISIBLE else View.GONE
            button.setText(title)
            button.isEnabled = visible && !pending && state != null && block.version != null
            button.setOnClickListener {
                val current = state ?: return@setOnClickListener
                val version = block.version ?: return@setOnClickListener
                if (pending) return@setOnClickListener
                pending = true
                actionError = null
                renderEmergency(root, block)
                val token = visibilityGeneration.get()
                emergencyCommand(command, current, version, { visibilityGeneration.get() == token }) { result ->
                    if (visibilityGeneration.get() == token && overlay === root) {
                        pending = false
                        actionError = result.exceptionOrNull()?.let { context.getString(R.string.emergency_error) }
                        latestBlock?.let { renderEmergency(root, it) }
                    }
                }
            }
        }
        configure(request, state != null && phase == EmergencyPhase.BLOCKING && !state.used, R.string.emergency_request, RuntimeCommand.REQUEST)
        configure(confirm, phase == EmergencyPhase.READY_TO_UNLOCK && state?.used == false, R.string.emergency_confirm, RuntimeCommand.CONFIRM)
        configure(cancel, phase == EmergencyPhase.WAITING || phase == EmergencyPhase.READY_TO_UNLOCK, R.string.emergency_cancel, RuntimeCommand.CANCEL)
    }

    override fun hide() {
        visibilityGeneration.incrementAndGet()
        currentSession = null
        latestBlock = null
        pending = false
        actionError = null
        val root = overlay ?: return
        try {
            windows.removeViewImmediate(root)
        } catch (error: IllegalArgumentException) {
            Log.w("MorningBlocker", "Overlay was already removed", error)
        } finally {
            overlay = null
        }
    }
}
