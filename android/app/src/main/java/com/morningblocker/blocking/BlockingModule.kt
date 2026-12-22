package com.morningblocker.blocking

import android.content.Intent
import android.provider.Settings
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.morningblocker.MainApplication
import com.morningblocker.history.HistoryReadAccess
import com.morningblocker.storage.policyRepository
import com.morningblocker.emergency.trustedEmergencyCoordinator
import com.morningblocker.emergency.RuntimeCommand
import com.morningblocker.emergency.EnforcementUnavailableException
import com.morningblocker.emergency.InvalidEmergencyTransitionException
import com.morningblocker.history.PermissionObservation
import kotlinx.coroutines.*

class BlockingModule(context: ReactApplicationContext) : ReactContextBaseJavaModule(context) {
    private val configurationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val configuration by lazy { ScheduleConfigurationAccess(policyRepository(reactApplicationContext)) }
    private val coordinator by lazy { trustedEmergencyCoordinator(reactApplicationContext) }
    override fun getName() = "Blocking"

    @ReactMethod
    fun getHistoryPage(limit: Double, before: ReadableMap?, promise: Promise) {
        configurationScope.launch {
            try {
                val application = reactApplicationContext.applicationContext as MainApplication
                val page = HistoryReadAccess(application.historyStore).read(limit, before)
                ensureActive()
                promise.resolve(Arguments.makeNativeMap(page))
            } catch (error: CancellationException) {
                throw error
            } catch (error: IllegalArgumentException) {
                promise.reject("INVALID_HISTORY_PAGE", error.message, error)
            } catch (error: Exception) {
                promise.reject("HISTORY_UNAVAILABLE", "Cannot read local history", error)
            }
        }
    }

    @ReactMethod
    fun getScheduleConfiguration(promise: Promise) = configurationOperation(promise) { configuration.read() }

    @ReactMethod
    fun saveScheduleConfiguration(input: ReadableMap?, promise: Promise) = configurationOperation(promise) { configuration.save(input) }

    @ReactMethod
    fun getRuntimeSnapshot(promise: Promise) = runtimeOperation(promise, RuntimeCommand.STATUS)

    @ReactMethod
    fun requestEmergencyAccess(promise: Promise) = runtimeOperation(promise, RuntimeCommand.REQUEST)

    @ReactMethod
    fun confirmEmergencyAccess(promise: Promise) = runtimeOperation(promise, RuntimeCommand.CONFIRM)

    @ReactMethod
    fun cancelEmergencyAccess(promise: Promise) = runtimeOperation(promise, RuntimeCommand.CANCEL)

    private fun runtimeOperation(promise: Promise, command: RuntimeCommand) {
        configurationScope.launch {
            try {
                val result = coordinator.runtime(command, ::runtimeAvailability)
                ensureActive()
                promise.resolve(Arguments.makeNativeMap(RuntimeSnapshotCodec.encode(result)))
            } catch (error: CancellationException) {
                throw error
            } catch (error: EnforcementUnavailableException) {
                promise.reject("ENFORCEMENT_UNAVAILABLE", error.message, error)
            } catch (error: InvalidEmergencyTransitionException) {
                promise.reject("INVALID_EMERGENCY_TRANSITION", error.message, error)
            } catch (error: Exception) {
                promise.reject("RUNTIME_UNAVAILABLE", "Cannot evaluate native emergency access", error)
            }
        }
    }

    private fun runtimeAvailability(): Pair<Boolean, String?> {
        when (readAccessibility()) {
            PermissionObservation.DISABLED -> return false to "Accessibility service disabled"
            PermissionObservation.DISCONNECTED -> return false to "Accessibility service disconnected"
            PermissionObservation.CONNECTED -> Unit
        }
        val error = EnforcementStatus.error
        return if (error == null) true to null else false to error
    }

    private fun readAccessibility(): PermissionObservation = synchronized(EnforcementStatus) {
        observedAccessibility(reactApplicationContext).also {
            recordAccessibilityObservation(reactApplicationContext, it)
        }
    }

    private fun configurationOperation(promise: Promise, operation: suspend () -> Map<String, Any?>) {
        configurationScope.launch {
            try {
                val result = operation()
                ensureActive()
                promise.resolve(Arguments.makeNativeMap(result))
            } catch (error: CancellationException) {
                throw error
            } catch (error: IllegalArgumentException) {
                promise.reject("INVALID_SCHEDULE", error.message, error)
            } catch (error: Exception) {
                promise.reject("SCHEDULE_UNAVAILABLE", "Cannot read or save the native schedule: ${error.javaClass.simpleName}", error)
            }
        }
    }

    override fun invalidate() {
        configurationScope.cancel()
        super.invalidate()
    }

    @ReactMethod
    fun getStatus(promise: Promise) {
        try {
            val observation = readAccessibility()
            val connected = observation == PermissionObservation.CONNECTED
            promise.resolve(Arguments.createMap().apply {
                putBoolean("enabled", observation != PermissionObservation.DISABLED)
                putBoolean("connected", connected)
                putBoolean("blocking", connected && EnforcementStatus.blocking)
                putString("error", EnforcementStatus.error)
            })
        } catch (error: RuntimeException) {
            promise.reject("STATUS_UNAVAILABLE", "Cannot read native enforcement status", error)
        }
    }

    @ReactMethod
    fun openAccessibilitySettings(promise: Promise) {
        try {
            reactApplicationContext.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            promise.resolve(null)
        } catch (error: RuntimeException) {
            promise.reject("SETTINGS_UNAVAILABLE", "Cannot open Android accessibility settings", error)
        }
    }
}
