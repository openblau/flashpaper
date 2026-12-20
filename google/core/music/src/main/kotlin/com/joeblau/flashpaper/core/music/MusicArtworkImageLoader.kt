package com.joeblau.flashpaper.core.music

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.serviceLoaderEnabled
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Coil image loader for music artwork. Artwork URLs are checked against the provider allowlist
 * before display, but Coil's default OkHttp client follows redirects, so an allowlisted host could
 * send the request anywhere. This loader never follows redirects and rejects any network hop whose
 * URL is not allowlisted artwork.
 */
object MusicArtworkImageLoader {
    @Volatile
    private var instance: ImageLoader? = null

    fun get(context: Context): ImageLoader =
        instance ?: synchronized(this) {
            instance ?: newImageLoader(context.applicationContext).also { instance = it }
        }

    internal fun newImageLoader(
        context: Context,
        isAllowedHop: (HttpUrl) -> Boolean = { MusicUrlSecurity.isAllowedArtworkUrl(it.toString()) },
    ): ImageLoader {
        val client = musicArtworkHttpClient(isAllowedHop)
        return ImageLoader.Builder(context)
            .serviceLoaderEnabled(false)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }
            .build()
    }

    internal fun musicArtworkHttpClient(isAllowedHop: (HttpUrl) -> Boolean): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (!isAllowedHop(url)) throw IOException("Blocked music artwork request to ${url.host}")
                chain.proceed(chain.request())
            }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
}

/** The shared [MusicArtworkImageLoader] for `AsyncImage(imageLoader = ...)` music artwork. */
@Composable
fun rememberMusicArtworkImageLoader(): ImageLoader {
    val context = LocalContext.current
    return remember(context) { MusicArtworkImageLoader.get(context) }
}
