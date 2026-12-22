package com.morningblocker

import android.app.Application
import com.facebook.react.PackageList
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.ReactNativeApplicationEntryPoint.loadReactNative
import com.facebook.react.defaults.DefaultReactHost.getDefaultReactHost
import com.morningblocker.blocking.BlockingPackage
import com.morningblocker.emergency.emergencyDataStore
import com.morningblocker.history.HistoryCapture
import com.morningblocker.history.HistoryDatabase
import com.morningblocker.history.HistoryJournal
import com.morningblocker.storage.policyHistoryJournal

class MainApplication : Application(), ReactApplication {

  internal lateinit var historyCapture: HistoryCapture
    private set

  internal val historyStore by lazy { HistoryDatabase.open(this).store() }

  override val reactHost: ReactHost by lazy {
    getDefaultReactHost(
      context = applicationContext,
      packageList =
        PackageList(this).packages.apply {
          add(BlockingPackage())
        },
    )
  }

  override fun onCreate() {
    super.onCreate()
    historyCapture = HistoryCapture(
      policyHistoryJournal(this),
      HistoryJournal(emergencyDataStore(this)),
    ) { historyStore }
    loadReactNative(this)
  }
}
