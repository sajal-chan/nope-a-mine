package com.morningblocker.blocking

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.morningblocker.MainApplication
import com.morningblocker.history.PermissionObservation
import com.morningblocker.history.reportHistoryFailure

internal fun observedAccessibility(context: Context): PermissionObservation {
    val resolver = context.contentResolver
    val component = ComponentName(context, AppMonitorService::class.java)
    val enabled = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1 &&
        Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
    return when {
        !enabled -> PermissionObservation.DISABLED
        EnforcementStatus.connected -> PermissionObservation.CONNECTED
        else -> PermissionObservation.DISCONNECTED
    }
}

internal fun recordAccessibilityObservation(context: Context, observation: PermissionObservation) {
    try {
        (context.applicationContext as? MainApplication)?.historyCapture?.recordPermission(observation)
    } catch (error: RuntimeException) {
        reportHistoryFailure("Queuing accessibility history", error)
    }
}

/** Process-local observation, not persisted policy and not a reliability guarantee. */
object EnforcementStatus {
    @Volatile var connected = false
    @Volatile var blocking = false
    @Volatile var error: String? = null
}
