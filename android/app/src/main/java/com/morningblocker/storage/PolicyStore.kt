package com.morningblocker.storage

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import com.morningblocker.emergency.advanceFrozenSessionRevision
import com.morningblocker.history.HistoryJournal

// One delegate at file scope guarantees one DataStore per application file in this process.
private val Context.morningPolicyStore by preferencesDataStore(name = "morning_policy")

fun policyRepository(context: Context): PolicyRepository =
    PolicyRepository(context.applicationContext.morningPolicyStore, ::advanceFrozenSessionRevision)

internal fun policyHistoryJournal(context: Context) =
    HistoryJournal(context.applicationContext.morningPolicyStore)
