package com.morningblocker.blocking

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.morningblocker.scheduling.MorningSchedule
import com.morningblocker.scheduling.RestrictionSession
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.R
import com.morningblocker.emergency.EmergencyPhase
import com.morningblocker.emergency.EmergencyState
import com.morningblocker.emergency.EnforcementVersion
import com.morningblocker.emergency.OverrideClock
import com.morningblocker.emergency.RuntimeCommand
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class BlockControllerTest {
    private fun block(packageName: String = "com.instagram.android", end: LocalTime = LocalTime.of(9, 0)) =
        RestrictionDecision.Blocked(packageName, RestrictionSession(LocalDate.of(2026, 11, 2), BlockingPolicy(
            MorningSchedule(LocalTime.of(6, 0), end, DayOfWeek.values().toSet()), setOf(packageName),
        )))

    @Test fun `overlay identifies the actual supported app and scheduled unlock time`() {
        val oldLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {})
        try {
            for ((packageName, label) in mapOf("com.instagram.android" to "Instagram", "com.google.android.youtube" to "YouTube", "com.reddit.frontpage" to "Reddit")) {
                assertTrue(controller.show(block(packageName)))
                val description = controller.overlay!!.findViewWithTag<TextView>("block-description").text.toString()
                assertTrue(description.contains(label))
                assertTrue(description.contains("9:00 AM"))
                assertFalse(description.contains("prototype"))
                controller.hide()
            }
        } finally { controller.hide(); Locale.setDefault(oldLocale) }
    }

    @Test fun `changed target and end time update one existing overlay`() {
        val oldLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {})
        try {
            controller.show(block())
            val original = controller.overlay!!
            controller.show(block("com.google.android.youtube", LocalTime.of(10, 30)))
            assertSame(original, controller.overlay)
            val description = original.findViewWithTag<TextView>("block-description").text.toString()
            assertTrue(description.contains("YouTube"))
            assertTrue(description.contains("10:30 AM"))
        } finally { controller.hide(); Locale.setDefault(oldLocale) }
    }

    @Test fun `future package labels fall back to their package identifier`() {
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {})
        try {
            controller.show(block("org.example.future"))
            assertTrue(controller.overlay!!.findViewWithTag<TextView>("block-description").text.contains("org.example.future"))
        } finally { controller.hide() }
    }

    @Test fun `accessibility disclosure describes saved schedules instead of continuous prototype enforcement`() {
        val description = RuntimeEnvironment.getApplication().getString(R.string.accessibility_description)
        assertTrue(description.contains("saved schedule"))
        assertFalse(description.contains("blocks whenever enabled"))
    }
    @Test fun `overlay intercepts touches without taking system navigation focus`() {
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {})
        try {
            assertTrue(controller.show(block()))
            val view = controller.overlay!!
            val params = view.layoutParams as WindowManager.LayoutParams
            assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
            assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            assertTrue(controller.show(block()))
            assertSame(view, controller.overlay)
        } finally { controller.hide() }
        assertNull(controller.overlay)
    }

    @Test fun `home action never dismisses block before foreground changes`() {
        var homes = 0
        val controller = BlockController(RuntimeEnvironment.getApplication(), { homes++; true }, {})
        try {
            controller.show(block())
            controller.overlay!!.findViewWithTag<Button>("go-home").performClick()
            assertEquals(1, homes)
            assertNotNull(controller.overlay)
        } finally { controller.hide() }
    }

    @Test fun `settings action remains available to revoke access`() {
        var settings = 0
        val controller = BlockController(RuntimeEnvironment.getApplication(), { false }, { settings++ })
        try {
            controller.show(block())
            controller.overlay!!.findViewWithTag<Button>("settings").performClick()
            assertEquals(1, settings)
        } finally { controller.hide() }
    }

    private fun emergencyBlock(state: EmergencyState, elapsed: Long) = block().copy(
        version = EnforcementVersion(), emergency = state, emergencyClock = OverrideClock(elapsed, state.bootCount),
    )

    @Test fun `unused blocked session offers emergency access without leaving the surface`() {
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {})
        try {
            controller.show(emergencyBlock(EmergencyState("session", 1, 0), 0))
            val request = controller.overlay!!.findViewWithTag<Button>("emergency-request")
            assertEquals(View.VISIBLE, request.visibility)
            assertTrue(request.isEnabled)
        } finally { controller.hide() }
    }

    @Test fun `late command response cannot restore an older phase`() {
        val initial = EmergencyState("session", 1, 0)
        val waiting = initial.copy(phase = EmergencyPhase.WAITING, readyAtElapsedMillis = 60_000)
        var finish: ((Result<Unit>) -> Unit)? = null
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {}) { _, _, _, _, done ->
            finish = done
        }
        try {
            controller.show(emergencyBlock(initial, 0))
            controller.overlay!!.findViewWithTag<Button>("emergency-request").performClick()
            controller.show(emergencyBlock(waiting, 1))
            finish!!(Result.success(Unit))
            assertEquals(View.GONE, controller.overlay!!.findViewWithTag<Button>("emergency-request").visibility)
            assertEquals(View.VISIBLE, controller.overlay!!.findViewWithTag<Button>("emergency-cancel").visibility)
        } finally { controller.hide() }
    }

    @Test fun `native wait requires confirmation and cancellation remains available after reopening`() {
        val initial = EmergencyState("session", 1, 0)
        val waiting = initial.copy(phase = EmergencyPhase.WAITING, readyAtElapsedMillis = 60_000)
        val ready = waiting.copy(lastElapsedMillis = 60_000, phase = EmergencyPhase.READY_TO_UNLOCK)
        val commands = mutableListOf<RuntimeCommand>()
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {}) { command, _, _, _, done ->
            commands += command
            done(Result.success(Unit))
        }
        try {
            controller.show(emergencyBlock(initial, 0))
            controller.overlay!!.findViewWithTag<Button>("emergency-request").performClick()
            assertEquals(listOf(RuntimeCommand.REQUEST), commands)
            controller.hide()
            controller.show(emergencyBlock(waiting, 59_000))
            assertEquals(View.GONE, controller.overlay!!.findViewWithTag<Button>("emergency-confirm").visibility)
            assertTrue(controller.overlay!!.findViewWithTag<TextView>("emergency-status").text.contains("1"))
            controller.overlay!!.findViewWithTag<Button>("emergency-cancel").performClick()
            assertEquals(RuntimeCommand.CANCEL, commands.last())
            controller.show(emergencyBlock(ready, 60_000))
            assertEquals(2, commands.size)
            controller.overlay!!.findViewWithTag<Button>("emergency-confirm").performClick()
            assertEquals(RuntimeCommand.CONFIRM, commands.last())
            assertNotNull(controller.overlay)
            val used = initial.copy(lastElapsedMillis = 360_000, used = true)
            controller.show(emergencyBlock(used, 360_000))
            assertEquals(View.GONE, controller.overlay!!.findViewWithTag<Button>("emergency-request").visibility)
            assertTrue(controller.overlay!!.findViewWithTag<TextView>("emergency-status").text.contains("already been used"))
        } finally { controller.hide() }
    }

    @Test fun `duplicate taps and failed action keep interception and show an error`() {
        val initial = EmergencyState("session", 1, 0)
        var calls = 0
        var finish: ((Result<Unit>) -> Unit)? = null
        var visible: (() -> Boolean)? = null
        val controller = BlockController(RuntimeEnvironment.getApplication(), { true }, {}) { _, _, _, guard, done ->
            calls++
            visible = guard
            finish = done
        }
        try {
            controller.show(emergencyBlock(initial, 0))
            val button = controller.overlay!!.findViewWithTag<Button>("emergency-request")
            button.performClick()
            button.performClick()
            assertEquals(1, calls)
            finish!!(Result.failure(IllegalStateException()))
            assertTrue(controller.overlay!!.findViewWithTag<TextView>("emergency-status").text.contains("failed"))
            assertNotNull(controller.overlay)
            button.performClick()
            controller.overlay!!.findViewWithTag<Button>("settings").performClick()
            assertFalse(visible!!())
            assertNotNull(controller.overlay)
        } finally { controller.hide() }
    }

    @Test
    @Config(qualifiers = "night")
    fun `emergency status remains readable on the light overlay in night mode`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val controller = BlockController(context, { true }, {})
        try {
            controller.show(block())
            val overlay = controller.overlay!!
            val status = overlay.findViewWithTag<TextView>("emergency-status")
            val textLuminance = Color.luminance(status.currentTextColor)
            val backgroundLuminance = Color.luminance((overlay.background as ColorDrawable).color)
            val contrast = (maxOf(textLuminance, backgroundLuminance) + 0.05f) /
                (minOf(textLuminance, backgroundLuminance) + 0.05f)
            assertTrue("Emergency status contrast was $contrast", contrast >= 4.5f)
        } finally { controller.hide() }
    }
}
