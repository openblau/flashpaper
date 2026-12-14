package com.joeblau.flashpaper

import android.app.Application
import com.joeblau.flashpaper.core.cloud.CloudPushHost
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

/**
 * Flashpaper Android [Application] hosting the lazily initialized [FlashpaperAppContainer]
 * and observing process-wide foreground/background transitions via [ProcessLifecycleOwner].
 */
class FlashpaperApplication : Application(), DefaultLifecycleObserver, CloudPushHost {

    internal var testContainerOverride: FlashpaperAppContainer? = null

    private val defaultContainerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FlashpaperAppContainer(this)
    }

    internal val isContainerInitialized: Boolean
        get() = testContainerOverride != null || defaultContainerDelegate.isInitialized()

    val container: FlashpaperAppContainer
        get() = testContainerOverride ?: defaultContainerDelegate.value

    override fun onCreate() {
        super<Application>.onCreate()
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        }
    }

    override fun preparePushDelivery() {
        // This initializes the push delegate even when the process starts in the background.
        container.cloud.notificationHelper.ensureChannelsCreatedAsync()
    }

    override fun onStart(owner: LifecycleOwner) {
        container.onAppForegroundChanged(true)
    }

    override fun onStop(owner: LifecycleOwner) {
        if (isContainerInitialized) {
            container.onAppForegroundChanged(false)
        }
    }

    override fun onTerminate() {
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        }
        val override = testContainerOverride
        if (override != null) {
            override.close()
        } else if (defaultContainerDelegate.isInitialized()) {
            defaultContainerDelegate.value.close()
        }
        super.onTerminate()
    }
}
