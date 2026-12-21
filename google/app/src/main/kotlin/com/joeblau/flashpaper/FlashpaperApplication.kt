package com.joeblau.flashpaper

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.addLastModifiedToFileCacheKey
import coil3.serviceLoaderEnabled
import com.joeblau.flashpaper.core.cloud.CloudPushHost
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Flashpaper Android [Application] hosting the lazily initialized [FlashpaperAppContainer]
 * and observing process-wide foreground/background transitions via [ProcessLifecycleOwner].
 */
class FlashpaperApplication : Application(), DefaultLifecycleObserver, CloudPushHost, SingletonImageLoader.Factory {

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        createRestrictedImageLoader(context)

    companion object {
        /**
         * Builds the application-wide Coil [ImageLoader] with a strict, non-redirecting OkHttp
         * fetcher so remote avatar/icon loads can only ever reach allowlisted HTTPS hosts
         * (Google Photos / Firebase Storage) and can never follow redirects or leak client IP
         * addresses to arbitrary attacker-controlled URLs. Music artwork uses its own dedicated
         * [com.joeblau.flashpaper.core.music.MusicArtworkImageLoader].
         */
        internal fun createRestrictedImageLoader(
            context: PlatformContext,
            isAllowedHop: (HttpUrl) -> Boolean = { AvatarUrlSecurity.isTrustedRemoteAvatarUrl(it.toString()) },
        ): ImageLoader {
            val client = avatarImageHttpClient(isAllowedHop)
            return ImageLoader.Builder(context)
                .addLastModifiedToFileCacheKey(true)
                .serviceLoaderEnabled(false)
                .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }
                .build()
        }

        internal fun avatarImageHttpClient(
            isAllowedHop: (HttpUrl) -> Boolean = { AvatarUrlSecurity.isTrustedRemoteAvatarUrl(it.toString()) },
        ): OkHttpClient =
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val url = chain.request().url
                    if (!isAllowedHop(url)) {
                        throw IOException("Blocked untrusted remote image request to ${url.host}")
                    }
                    chain.proceed(chain.request())
                }
                .addNetworkInterceptor { chain ->
                    val url = chain.request().url
                    if (!isAllowedHop(url)) {
                        throw IOException("Blocked untrusted remote image network hop to ${url.host}")
                    }
                    chain.proceed(chain.request())
                }
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(18, TimeUnit.SECONDS)
                .build()
    }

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
