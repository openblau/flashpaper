package com.joeblau.flashpaper.core.music

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.browser.customtabs.CustomTabsIntent
import com.joeblau.flashpaper.core.model.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Exact 1:1 mirror of SpotifyError in apple/Flashpaper/Types/World/Models/SpotifyClient.swift.
 */
sealed class SpotifyError(override val message: String) : Exception(message) {
    data object SignIn : SpotifyError("Spotify couldn’t verify your account. Try again.")
    data object Unavailable : SpotifyError("Couldn’t reach Spotify. Try again.")
    data object Restricted : SpotifyError("Spotify didn’t allow this action. Check app access and Premium.")
    data object NoDevice : SpotifyError("Start a song in Spotify first.")
    data object Busy : SpotifyError("Spotify is busy. Try again in a moment.")
    data object Cancelled : SpotifyError("Spotify sign-in was cancelled.")
}

/**
 * PKCE OAuth 2.0 authorization builder & strict callback validator.
 * Exact 1:1 mirror of SpotifyAuthorization in SpotifyClient.swift.
 */
data class SpotifyAuthorization(
    val clientId: String,
    val state: String = UUID.randomUUID().toString(),
    val verifier: String = generateVerifier(),
    val scopes: String = DEFAULT_SCOPES,
    val accountsBaseUrl: String = DEFAULT_ACCOUNTS_BASE_URL,
) {
    val codeChallenge: String
        get() = challenge(verifier)

    fun buildAuthorizeUrl(): String {
        val params = listOf(
            "client_id" to clientId,
            "response_type" to "code",
            "redirect_uri" to REDIRECT_URI,
            "scope" to scopes,
            "state" to state,
            "code_challenge_method" to "S256",
            "code_challenge" to codeChallenge,
        ).joinToString("&") { (k, v) ->
            "${MusicUrlSecurity.percentEncodeQueryValue(k)}=${MusicUrlSecurity.percentEncodeQueryValue(v)}"
        }
        return "${accountsBaseUrl.trimEnd('/')}/authorize?$params"
    }

    /**
     * Validates that [callbackUri] targets our exact registered redirect URI, carries the
     * matching [state], has no OAuth `error`, and contains exactly one non-empty `code`.
     */
    fun extractCodeFromCallback(callbackUri: String): String {
        if (!isCallbackUri(callbackUri)) throw SpotifyError.SignIn
        val uri = try {
            URI(callbackUri)
        } catch (_: Throwable) {
            throw SpotifyError.SignIn
        }
        val items = MusicUrlSecurity.parseRawQuery(uri.rawQuery)
        if (items.any { it.first == "error" }) throw SpotifyError.SignIn
        val states = items.filter { it.first == "state" }.map { it.second }
        if (states != listOf(state)) throw SpotifyError.SignIn
        val codes = items.filter { it.first == "code" }.map { it.second }
        if (codes.size != 1 || codes.first().isEmpty()) throw SpotifyError.SignIn
        return codes.first()
    }

    fun hasMatchingCallbackState(callbackUri: String): Boolean {
        if (!isCallbackUri(callbackUri)) return false
        val uri = runCatching { URI(callbackUri) }.getOrNull() ?: return false
        val states = MusicUrlSecurity.parseRawQuery(uri.rawQuery)
            .filter { it.first == "state" }
            .map { it.second }
        return states == listOf(state)
    }

    companion object {
        const val SCHEME = Constants.SPOTIFY_CALLBACK_SCHEME
        const val REDIRECT_URI = Constants.SPOTIFY_CALLBACK_URI
        const val DEFAULT_SCOPES = "user-read-playback-state user-modify-playback-state app-remote-control"
        const val DEFAULT_ACCOUNTS_BASE_URL = "https://accounts.spotify.com"

        fun generateVerifier(): String =
            (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "")

        /**
         * RFC 7636 S256 code challenge: BASE64URL-ENCODE(SHA256(ASCII(verifier))) without padding.
         */
        fun challenge(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.UTF_8))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /**
         * Exact mirror of SpotifyPhoneLogin.isCallback(_:): verifies scheme, authority, and empty path
         * match `com.joeblau.flashpaper.spotify://callback`.
         */
        fun isCallbackUri(callbackUri: String): Boolean {
            val uri = try {
                URI(callbackUri.trim())
            } catch (_: Throwable) {
                return false
            }
            if (uri.scheme != SCHEME) return false
            if (uri.rawUserInfo != null || uri.port != -1) return false
            if (uri.rawAuthority != "callback") return false
            if (!uri.rawPath.isNullOrEmpty()) return false
            return true
        }

        /**
         * Encodes form-urlencoded body replacing '+' with '%2B' (exact Apple parity).
         */
        fun buildTokenFormBody(fields: Map<String, String>): String =
            fields.entries.joinToString("&") { (key, value) ->
                "${MusicUrlSecurity.percentEncodeQueryValue(key)}=${MusicUrlSecurity.percentEncodeQueryValue(value)}"
            }

        fun buildTokenRequest(
            fields: Map<String, String>,
            accountsBaseUrl: String = DEFAULT_ACCOUNTS_BASE_URL,
        ): Request {
            val bodyString = buildTokenFormBody(fields)
            val mediaType = "application/x-www-form-urlencoded".toMediaType()
            return Request.Builder()
                .url("${accountsBaseUrl.trimEnd('/')}/api/token")
                .post(bodyString.toByteArray(Charsets.UTF_8).toRequestBody(mediaType))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .build()
        }
    }
}

/**
 * Storage contract for Spotify OAuth refresh tokens (mirroring Apple's GenericPasswordStore).
 */
interface SpotifyTokenStore {
    fun readRefreshToken(accountKey: String): String?
    fun writeRefreshToken(accountKey: String, refreshToken: String)
    fun deleteRefreshToken(accountKey: String)
}

/**
 * In-memory token store for deterministic JVM unit tests.
 */
class InMemorySpotifyTokenStore : SpotifyTokenStore {
    private val map = LinkedHashMap<String, String>()

    @Synchronized
    override fun readRefreshToken(accountKey: String): String? = map[accountKey]

    @Synchronized
    override fun writeRefreshToken(accountKey: String, refreshToken: String) {
        map[accountKey] = refreshToken
    }

    @Synchronized
    override fun deleteRefreshToken(accountKey: String) {
        map.remove(accountKey)
    }
}

internal inline fun <T> recoverSpotifyTokenRead(reset: () -> Unit, operation: () -> T): T? =
    try {
        operation()
    } catch (_: KeyPermanentlyInvalidatedException) {
        reset()
        null
    }

internal inline fun <T> recoverSpotifyTokenWrite(reset: () -> Unit, operation: () -> T): T =
    try {
        operation()
    } catch (_: KeyPermanentlyInvalidatedException) {
        reset()
        operation()
    }

/**
 * Hardware-backed Android Keystore (AES-256-GCM) refresh token store.
 * Encrypts the Spotify refresh token before persisting in private SharedPreferences.
 */
class KeystoreSpotifyTokenStore(
    context: Context,
) : SpotifyTokenStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cachedSecretKey: SecretKey? = null

    @Synchronized
    override fun readRefreshToken(accountKey: String): String? {
        val encoded = prefs.getString(accountKey, null) ?: return null
        return runCatching {
            recoverSpotifyTokenRead(reset = ::resetInvalidatedKeyStorage) {
                val combined = Base64.getDecoder().decode(encoded)
                if (combined.size <= GCM_IV_BYTES) return@recoverSpotifyTokenRead null
                val iv = combined.copyOfRange(0, GCM_IV_BYTES)
                val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
                val cipher = initDecryptCipher(iv)
                cipher.doFinal(ciphertext).toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

    @Synchronized
    override fun writeRefreshToken(accountKey: String, refreshToken: String) {
        recoverSpotifyTokenWrite(reset = ::resetInvalidatedKeyStorage) {
            val cipher = initEncryptCipher()
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(refreshToken.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            val encoded = Base64.getEncoder().encodeToString(combined)
            prefs.edit().putString(accountKey, encoded).apply()
        }
    }

    @Synchronized
    override fun deleteRefreshToken(accountKey: String) {
        prefs.edit().remove(accountKey).apply()
    }

    private fun initEncryptCipher(): Cipher {
        val key = getOrCreateSecretKey()
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
    }

    private fun initDecryptCipher(iv: ByteArray): Cipher {
        val key = getOrCreateSecretKey()
        val spec = GCMParameterSpec(GCM_TAG_BITS, iv)
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, spec)
        }
    }

    private fun resetInvalidatedKeyStorage() {
        cachedSecretKey = null
        runCatching {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply {
                load(null)
                deleteEntry(KEY_ALIAS)
            }
        }
        prefs.edit().clear().apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        cachedSecretKey?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            cachedSecretKey = existing
            return existing
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey().also { cachedSecretKey = it }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "com.joeblau.flashpaper.spotify.refresh.aes"
        private const val PREFS_NAME = "flashpaper_spotify_secure_tokens"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}

@Serializable
data class SpotifyDevice(
    @SerialName("is_private_session") val isPrivateSession: Boolean? = null,
    @SerialName("is_restricted") val isRestricted: Boolean? = null,
    val id: String? = null,
)

@Serializable
data class SpotifyArtist(
    val name: String = "",
)

@Serializable
data class SpotifyCover(
    val url: String = "",
)

@Serializable
data class SpotifyAlbum(
    val name: String? = null,
    val images: List<SpotifyCover> = emptyList(),
)

@Serializable
data class SpotifyTrackItem(
    val id: String? = null,
    val name: String = "",
    val type: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0L,
    val artists: List<SpotifyArtist>? = null,
    val album: SpotifyAlbum? = null,
) {
    fun toTrack(): SpotifyTrack? {
        if (type != "track") return null
        val trackId = SpotifyTrackId.fromRaw(id) ?: return null
        val title = name.trim().takeIf { it.isNotEmpty() } ?: return null
        val images = album?.images.orEmpty()
        val chosenArtwork = images.getOrNull(1)?.url ?: images.firstOrNull()?.url
        val artistNames = artists
            ?.map { it.name.trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(", ")
            ?.takeIf { it.isNotEmpty() }
        return SpotifyTrack(
            id = trackId,
            title = title,
            artist = artistNames,
            album = album?.name?.trim()?.takeIf { it.isNotEmpty() },
            artworkUrl = chosenArtwork?.takeIf(MusicUrlSecurity::isAllowedSpotifyArtworkUrl),
            durationMs = durationMs.takeIf { it > 0L },
        )
    }
}

@Serializable
data class SpotifyPlayback(
    val device: SpotifyDevice? = null,
    val item: SpotifyTrackItem? = null,
    @SerialName("progress_ms") val progressMs: Long? = null,
    @SerialName("is_playing") val isPlaying: Boolean = false,
) {
    val track: SpotifyTrack?
        get() = if (device?.isPrivateSession == true) null else item?.toTrack()
}

sealed interface SpotifyCommand {
    val webApiPath: String

    data object Play : SpotifyCommand {
        override val webApiPath: String = "play"
    }

    data object Pause : SpotifyCommand {
        override val webApiPath: String = "pause"
    }

    data class Start(
        val trackId: SpotifyTrackId,
        val positionMs: Long = 0L,
    ) : SpotifyCommand {
        override val webApiPath: String = "play"
    }

    data class Seek(
        val positionMs: Long,
    ) : SpotifyCommand {
        override val webApiPath: String
            get() = "seek?position_ms=${positionMs.coerceAtLeast(0L)}"
    }
}

/**
 * Abstraction for local on-device Spotify control (Spotify App Remote SDK or local MediaController),
 * mirroring SpotifyPhonePlayer in apple/Flashpaper/Types/World/Models/SpotifyPhonePlayer.swift.
 */
interface SpotifyAppRemoteBridge {
    sealed interface Event {
        data class State(val playback: SpotifyPlayback?, val canSeek: Boolean) : Event
        data class Artwork(val trackId: SpotifyTrackId, val artworkBytes: ByteArray) : Event {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Artwork) return false
                return trackId == other.trackId && artworkBytes.contentEquals(other.artworkBytes)
            }

            override fun hashCode(): Int =
                31 * trackId.hashCode() + artworkBytes.contentHashCode()
        }
        data object Unavailable : Event
        data object Restricted : Event
    }

    val isConnected: Boolean
    val playingTrackId: SpotifyTrackId?
    val currentTrackId: SpotifyTrackId?
        get() = playingTrackId

    fun start(listener: (Event) -> Unit)
    fun stop()
    fun refreshState()
    fun send(command: SpotifyCommand): Boolean
    fun fetchCredits(trackId: SpotifyTrackId, onResult: (title: String, artist: String) -> Unit)
    fun watchPreview(onEnd: () -> Unit)
    fun pauseAndDisconnect(ifPlaying: SpotifyTrackId)
}

/**
 * Local Android MediaController fallback bridge for `com.spotify.music`.
 * Provides instant playback state observation & pause/resume/seek when Notification Access
 * is granted, gracefully emitting [SpotifyAppRemoteBridge.Event.Unavailable] if no active
 * local Spotify MediaController exists so [SpotifyAuthAndApiClient] falls back to Spotify Web API.
 */
class LocalMediaControllerSpotifyBridge(
    context: Context,
) : SpotifyAppRemoteBridge {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var listener: ((SpotifyAppRemoteBridge.Event) -> Unit)? = null
    private var _playingTrackId: SpotifyTrackId? = null
    private var _currentTrackId: SpotifyTrackId? = null

    override val isConnected: Boolean
        get() = controller != null

    override val playingTrackId: SpotifyTrackId?
        get() = _playingTrackId

    override val currentTrackId: SpotifyTrackId?
        get() = _currentTrackId

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            emitCurrentState()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            emitCurrentState()
        }

        override fun onSessionDestroyed() {
            val cb = listener
            stop()
            cb?.invoke(SpotifyAppRemoteBridge.Event.Unavailable)
        }
    }

    override fun start(listener: (SpotifyAppRemoteBridge.Event) -> Unit) {
        this.listener = listener
        val manager = appContext.getSystemService(MediaSessionManager::class.java)
        val component = FlashpaperMusicNotificationListenerService.componentName(appContext)
        val spotifyController = try {
            manager?.getActiveSessions(component)
                ?.firstOrNull { it.packageName == MusicProviderMeta.SPOTIFY_PACKAGE }
        } catch (_: SecurityException) {
            null
        }
        if (spotifyController == null) {
            this.listener = null
            listener(SpotifyAppRemoteBridge.Event.Unavailable)
            return
        }
        controller = spotifyController
        spotifyController.registerCallback(callback, mainHandler)
        emitCurrentState()
    }

    override fun stop() {
        listener = null
        controller?.unregisterCallback(callback)
        controller = null
        _playingTrackId = null
        _currentTrackId = null
    }

    override fun refreshState() {
        if (controller == null) {
            listener?.invoke(SpotifyAppRemoteBridge.Event.Unavailable)
            return
        }
        emitCurrentState()
    }

    override fun send(command: SpotifyCommand): Boolean {
        val active = controller
        if (active == null) {
            listener?.invoke(SpotifyAppRemoteBridge.Event.Unavailable)
            return false
        }
        return when (command) {
            SpotifyCommand.Play -> {
                active.transportControls.play()
                true
            }
            SpotifyCommand.Pause -> {
                active.transportControls.pause()
                true
            }
            is SpotifyCommand.Seek -> {
                active.transportControls.seekTo(command.positionMs.coerceAtLeast(0L))
                true
            }
            is SpotifyCommand.Start -> {
                // MediaController cannot start an arbitrary track URI; fall back to Web API.
                listener?.invoke(SpotifyAppRemoteBridge.Event.Unavailable)
                false
            }
        }
    }

    override fun fetchCredits(trackId: SpotifyTrackId, onResult: (title: String, artist: String) -> Unit) {
        val meta = controller?.metadata ?: return
        val currentId = extractSpotifyTrackId(meta) ?: return
        if (currentId != trackId) return
        val title = meta.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
        if (title.isNotEmpty() && artist.isNotEmpty()) {
            onResult(title, artist)
        }
    }

    override fun watchPreview(onEnd: () -> Unit) {
        val targetId = _currentTrackId
        listener = { event ->
            when (event) {
                SpotifyAppRemoteBridge.Event.Unavailable -> onEnd()
                is SpotifyAppRemoteBridge.Event.State -> {
                    val playback = event.playback
                    val observedTrack = playback?.track?.id ?: SpotifyTrackId.fromRaw(playback?.item?.id)
                    if (observedTrack != null && observedTrack != targetId) {
                        onEnd()
                    }
                }
                else -> Unit
            }
        }
    }

    override fun pauseAndDisconnect(ifPlaying: SpotifyTrackId) {
        if (_playingTrackId == ifPlaying) {
            controller?.transportControls?.pause()
        }
        stop()
    }

    private fun emitCurrentState() {
        val active = controller ?: return
        val meta = active.metadata
        val playbackState = active.playbackState
        val trackId = meta?.let(::extractSpotifyTrackId)
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
        if (trackId == null || title == null) {
            _playingTrackId = null
            _currentTrackId = null
            listener?.invoke(SpotifyAppRemoteBridge.Event.State(playback = null, canSeek = false))
            return
        }
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
        val duration = meta.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val position = (playbackState?.position ?: 0L).coerceAtLeast(0L)
        val actions = playbackState?.actions ?: 0L
        val canSeek = duration > 0L && (actions == 0L || (actions and PlaybackState.ACTION_SEEK_TO) != 0L)
        _currentTrackId = trackId
        _playingTrackId = if (isPlaying) trackId else null

        val playback = SpotifyPlayback(
            device = SpotifyDevice(isPrivateSession = null, isRestricted = false, id = null),
            item = SpotifyTrackItem(
                id = trackId.value,
                name = title,
                type = "track",
                durationMs = duration,
                artists = artist?.let { listOf(SpotifyArtist(it)) },
                album = null,
            ),
            progressMs = position,
            isPlaying = isPlaying,
        )
        listener?.invoke(SpotifyAppRemoteBridge.Event.State(playback = playback, canSeek = canSeek))
    }

    private fun extractSpotifyTrackId(meta: MediaMetadata): SpotifyTrackId? {
        val mediaId = meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val mediaUri = meta.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
        return SpotifyTrackId.fromLink(mediaUri)
            ?: SpotifyTrackId.fromLink(mediaId)
            ?: SpotifyTrackId.fromRaw(mediaId?.trim())
    }
}

@Serializable
private data class SpotifyTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_in") val expiresIn: Long,
    @SerialName("refresh_token") val refreshToken: String? = null,
)

@Serializable
private data class SpotifyErrorBody(
    val error: String? = null,
)

@Serializable
private data class SpotifyStartBody(
    val uris: List<String>,
    @SerialName("position_ms") val positionMs: Long? = null,
)

private data class CachedAccessToken(
    val token: String,
    val expiresAtElapsedMs: Long,
)

/**
 * Complete Android 1:1 mirror of SpotifyClient.swift & SpotifyPhonePlayer.swift:
 * - PKCE OAuth with Custom Tabs & Keystore-backed refresh token rotation
 * - Coalesced concurrent token refresh & generation guard against disconnect races
 * - Spotify Web API player endpoints with 401 retry, 403/404/429 handling
 * - Strict preview ownership so Flashpaper only pauses playback it started/scrubbed
 */
class SpotifyAuthAndApiClient(
    private val clientId: String,
    private val tokenStore: SpotifyTokenStore,
    private val httpClient: OkHttpClient = defaultMusicHttpClient(),
    private val accountsBaseUrl: String = SpotifyAuthorization.DEFAULT_ACCOUNTS_BASE_URL,
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val appRemoteFactory: (suspend (clientId: String, accessToken: String) -> SpotifyAppRemoteBridge?)? = null,
    private val onAttachmentInvalidated: (() -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val secureHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val accountKey: String = "com.joeblau.flashpaper.spotify.refresh.$clientId"
    private val refreshMutex = Mutex()
    private val tokenStoreMutex = Mutex()
    private val authorizationCompletionMutex = Mutex()
    private val sessionLock = Any()
    private val generation = AtomicInteger(0)
    private val initialLoadDeferred = CompletableDeferred<Unit>()

    @Volatile
    private var refreshToken: String? = null

    @Volatile
    private var cachedAccess: CachedAccessToken? = null

    @Volatile
    private var retryAfterElapsedMs: Long = Long.MIN_VALUE

    @Volatile
    private var pendingAuthorization: Pair<Int, SpotifyAuthorization>? = null

    /** The pending attempt whose Custom Tab was launched; guarded by `this`. */
    private var launchedAuthorization: SpotifyAuthorization? = null

    /** The pending attempt whose redirect callback has been delivered; guarded by `this`. */
    private var callbackAuthorization: SpotifyAuthorization? = null

    @Volatile
    private var _previewTrackId: SpotifyTrackId? = null

    @Volatile
    private var previewDeviceId: String? = null

    @Volatile
    private var previewRemote: SpotifyAppRemoteBridge? = null

    val isConfigured: Boolean =
        clientId.length == 32 && clientId.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    val isConnected: Boolean
        get() = isConfigured && refreshToken != null

    val previewTrackId: SpotifyTrackId?
        get() = _previewTrackId

    val previewStartedByFlashpaper: Boolean
        get() = _previewTrackId != null

    private val _connectedState = MutableStateFlow(false)
    val connectedState: StateFlow<Boolean> = _connectedState.asStateFlow()

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting: StateFlow<Boolean> = _isConnecting.asStateFlow()

    init {
        if (isConfigured) {
            if (tokenStore is InMemorySpotifyTokenStore) {
                val stored = runCatching { tokenStore.readRefreshToken(accountKey) }.getOrNull()
                if (!stored.isNullOrEmpty()) {
                    refreshToken = stored
                    _connectedState.value = true
                }
                initialLoadDeferred.complete(Unit)
            } else {
                scope.launch(ioDispatcher) {
                    val expectedGen = generation.get()
                    val stored = tokenStoreMutex.withLock {
                        runCatching { tokenStore.readRefreshToken(accountKey) }.getOrNull()
                    }
                    synchronized(sessionLock) {
                        if (generation.get() == expectedGen && refreshToken == null && !stored.isNullOrEmpty()) {
                            refreshToken = stored
                            _connectedState.value = true
                        }
                    }
                    initialLoadDeferred.complete(Unit)
                }
            }
        } else {
            initialLoadDeferred.complete(Unit)
        }
    }

    @Synchronized
    fun beginAuthorization(
        scopes: String = SpotifyAuthorization.DEFAULT_SCOPES,
    ): SpotifyAuthorization {
        if (isConnected) throw SpotifyError.SignIn
        if (!isConfigured || _isConnecting.value || pendingAuthorization != null) throw SpotifyError.SignIn
        val currentGen = generation.get()
        val auth = SpotifyAuthorization(
            clientId = clientId,
            scopes = scopes,
            accountsBaseUrl = accountsBaseUrl,
        )
        pendingAuthorization = currentGen to auth
        _isConnecting.value = true
        return auth
    }

    fun launchAuthorizationInCustomTab(
        context: Context,
        authorization: SpotifyAuthorization,
    ): Boolean {
        synchronized(this) {
            if (pendingAuthorization?.second != authorization) return false
        }
        val url = authorization.buildAuthorizeUrl()
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val launched = uri != null && runCatching {
            val customTabsIntent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            if (context !is Activity) {
                customTabsIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            customTabsIntent.launchUrl(context, uri)
            true
        }.getOrDefault(false)
        if (launched) {
            synchronized(this) {
                if (pendingAuthorization?.second == authorization) launchedAuthorization = authorization
            }
        } else {
            cancelAuthorization(authorization)
        }
        return launched
    }

    /**
     * Ends a sign-in the user abandoned. Call when the host activity resumes: a launched attempt
     * whose redirect callback has not arrived by then was dismissed (Custom Tab closed, back
     * pressed, app switched), because Android delivers the callback through `onNewIntent` before
     * `onResume`. Only that attempt is cancelled; an attempt whose callback is being exchanged is kept.
     */
    @Synchronized
    fun onAuthorizationHostResumed() {
        val pending = pendingAuthorization?.second ?: return
        if (launchedAuthorization != pending || callbackAuthorization == pending) return
        cancelAuthorization(pending)
    }

    @Synchronized
    fun cancelAuthorization(authorization: SpotifyAuthorization? = null) {
        val pending = pendingAuthorization
        if (authorization != null && pending?.second != authorization) return
        val hadActiveAttempt = pending != null || _isConnecting.value
        pendingAuthorization = null
        launchedAuthorization = null
        callbackAuthorization = null
        _isConnecting.value = false
        if (hadActiveAttempt) generation.incrementAndGet()
    }

    suspend fun completeAuthorization(
        callbackUri: String,
        authorization: SpotifyAuthorization? = null,
    ): Result<Unit> {
        // Record the delivery before suspending so a resume that follows the callback intent does
        // not mistake this attempt for an abandoned one.
        synchronized(this) {
            val pending = pendingAuthorization?.second
            if (pending != null && (authorization == null || authorization == pending) &&
                pending.hasMatchingCallbackState(callbackUri)
            ) {
                callbackAuthorization = pending
            }
        }
        return completeAuthorizationLocked(callbackUri, authorization)
    }

    private suspend fun completeAuthorizationLocked(
        callbackUri: String,
        authorization: SpotifyAuthorization?,
    ): Result<Unit> = authorizationCompletionMutex.withLock {
        val pending = synchronized(this) { pendingAuthorization }
        val activeAuth = authorization ?: pending?.second
        if (pending == null || activeAuth == null || activeAuth != pending.second ||
            !activeAuth.hasMatchingCallbackState(callbackUri)
        ) {
            return@withLock Result.failure(SpotifyError.SignIn)
        }
        withContext(ioDispatcher) {
            try {
                val code = activeAuth.extractCodeFromCallback(callbackUri)
                exchangeToken(
                    fields = mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to SpotifyAuthorization.REDIRECT_URI,
                        "code_verifier" to activeAuth.verifier,
                    ),
                    expectedGeneration = pending.first,
                )
                Result.success(Unit)
            } catch (e: CancellationException) {
                // The caller being cancelled propagates; the attempt being cancelled, or the session
                // changing under it, is an ordinary failed sign-in.
                ensureActive()
                Result.failure(SpotifyError.Cancelled)
            } catch (t: Throwable) {
                Result.failure(t as? SpotifyError ?: SpotifyError.SignIn)
            } finally {
                synchronized(this@SpotifyAuthAndApiClient) {
                    if (pendingAuthorization?.second == activeAuth) {
                        pendingAuthorization = null
                        launchedAuthorization = null
                        callbackAuthorization = null
                        _isConnecting.value = false
                    }
                }
            }
        }
    }

    private fun markDisconnected(): Int {
        releasePreview()
        synchronized(this) {
            pendingAuthorization = null
            launchedAuthorization = null
            callbackAuthorization = null
            _isConnecting.value = false
        }
        return synchronized(sessionLock) {
            val nextGeneration = generation.incrementAndGet()
            refreshToken = null
            cachedAccess = null
            _connectedState.value = false
            nextGeneration
        }
    }

    fun disconnect() {
        val disconnectGen = markDisconnected()
        if (tokenStore is InMemorySpotifyTokenStore) {
            tokenStore.deleteRefreshToken(accountKey)
        }
        scope.launch(ioDispatcher) {
            tokenStoreMutex.withLock {
                if (generation.get() == disconnectGen && refreshToken == null) {
                    runCatching { tokenStore.deleteRefreshToken(accountKey) }
                }
            }
        }
        onAttachmentInvalidated?.invoke()
    }

    private suspend fun disconnectOnIo() {
        val disconnectGen = markDisconnected()
        withContext(ioDispatcher) {
            tokenStoreMutex.withLock {
                if (generation.get() == disconnectGen && refreshToken == null) {
                    runCatching { tokenStore.deleteRefreshToken(accountKey) }
                }
            }
        }
        onAttachmentInvalidated?.invoke()
    }

    // --- Preview Ownership (exact mirror of SpotifyClient.swift lines 275-329) ---

    fun beginPreview(trackId: SpotifyTrackId, deviceId: String?) {
        releasePreview()
        _previewTrackId = trackId
        previewDeviceId = deviceId
    }

    fun releasePreview() {
        previewRemote?.stop()
        previewRemote = null
        _previewTrackId = null
        previewDeviceId = null
    }

    fun observePreview(state: SpotifyPlayback?) {
        val id = _previewTrackId ?: return
        if (state == null) return
        val expectedDevice = previewDeviceId
        val observedTrack = state.track?.id ?: SpotifyTrackId.fromRaw(state.item?.id)
        val observedDevice = state.device?.id
        val trackChanged = observedTrack != null && observedTrack != id
        val deviceChanged = expectedDevice != null && observedDevice != null && observedDevice != expectedDevice
        if (trackChanged || deviceChanged) {
            releasePreview()
            return
        }
        if (observedDevice != null) {
            previewDeviceId = observedDevice
        }
    }

    fun detachAppRemote(remote: SpotifyAppRemoteBridge) {
        val id = _previewTrackId
        val observed = remote.currentTrackId
        if (id == null || observed != id) {
            remote.stop()
            // A null track is a transient metadata gap. Keep ownership so
            // finishPreview can still verify the track over the Web API.
            if (id != null && observed != null) releasePreview()
            return
        }
        previewRemote = remote
        remote.watchPreview {
            if (previewRemote === remote) {
                releasePreview()
            }
        }
    }

    /**
     * Stops ONLY the preview that Flashpaper started/scrubbed, on the exact same track & device.
     * Idempotent when called multiple times.
     */
    suspend fun finishPreview() {
        val id = _previewTrackId ?: return
        val device = previewDeviceId
        _previewTrackId = null
        previewDeviceId = null

        val remote = previewRemote
        if (remote != null) {
            previewRemote = null
            remote.pauseAndDisconnect(ifPlaying = id)
            return
        }

        val state = try {
            fetchPlayback()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return
        val deviceMatches = device == null || state.device?.id == device
        if (state.track?.id == id &&
            state.isPlaying &&
            state.device?.isRestricted != true &&
            deviceMatches
        ) {
            val targetDevice = device ?: state.device?.id
            try {
                sendCommand(SpotifyCommand.Pause, deviceId = targetDevice)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best-effort pause during teardown
            }
        }
    }

    suspend fun createAppRemote(): SpotifyAppRemoteBridge? {
        previewRemote?.stop()
        previewRemote = null
        val factory = appRemoteFactory ?: return null
        val token = getValidAccessToken()
        return factory(clientId, token)
    }

    // --- Web API ---

    suspend fun fetchPlayback(): SpotifyPlayback? {
        val bytes = playerRequest(command = null, deviceId = null) ?: return null
        val text = bytes.toString(Charsets.UTF_8).trim()
        if (text.isEmpty()) return null
        return try {
            json.decodeFromString(SpotifyPlayback.serializer(), text)
        } catch (_: Throwable) {
            throw SpotifyError.Unavailable
        }
    }

    suspend fun sendCommand(command: SpotifyCommand, deviceId: String? = null) {
        playerRequest(command = command, deviceId = deviceId)
    }

    suspend fun fetchArtworkBytes(track: SpotifyTrack): ByteArray? {
        val url = track.artworkUrl ?: return null
        if (!MusicUrlSecurity.isAllowedSpotifyArtworkUrl(url)) return null
        val request = Request.Builder().url(url).get().build()
        val response = try {
            executeHttpCall(secureHttpClient, request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        if (response.code !in 200..299) return null
        if (response.bodyBytes.isEmpty() || response.bodyBytes.size >= MusicProviderMeta.MAX_ARTWORK_BYTES) {
            return null
        }
        return response.bodyBytes
    }

    // --- Internal HTTP & Token Refresh ---

    private suspend fun playerRequest(command: SpotifyCommand?, deviceId: String?): ByteArray? {
        val suffix = if (command != null) "/${command.webApiPath}" else ""
        val base = "${apiBaseUrl.trimEnd('/')}/v1/me/player$suffix"
        val url = if (!deviceId.isNullOrBlank()) {
            val separator = if ('?' in base) '&' else '?'
            "$base${separator}device_id=${MusicUrlSecurity.percentEncodeQueryValue(deviceId)}"
        } else {
            base
        }
        return authenticatedRequest(url = url, command = command, allowRetry = true)
    }

    private suspend fun authenticatedRequest(
        url: String,
        command: SpotifyCommand?,
        allowRetry: Boolean,
        invalidatedToken: String? = null,
    ): ByteArray? {
        if (retryAfterElapsedMs > clockMs()) throw SpotifyError.Busy
        val expectedGen = generation.get()
        val token = getValidAccessToken(invalidatedToken)
        if (generation.get() != expectedGen) throw CancellationException("Spotify session disconnected")

        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")

        if (command == null) {
            builder.get()
        } else if (command is SpotifyCommand.Start) {
            val payload = SpotifyStartBody(
                uris = listOf(command.trackId.uri),
                positionMs = command.positionMs.takeIf { it > 0L },
            )
            val jsonBody = json.encodeToString(SpotifyStartBody.serializer(), payload)
            val mediaType = "application/json".toMediaType()
            builder.put(jsonBody.toByteArray(Charsets.UTF_8).toRequestBody(mediaType))
            builder.header("Content-Type", "application/json")
        } else {
            builder.put(ByteArray(0).toRequestBody(null))
        }

        val response = try {
            executeHttpCall(secureHttpClient, builder.build())
        } catch (e: IOException) {
            throw SpotifyError.Unavailable
        }

        if (generation.get() != expectedGen) throw CancellationException("Spotify session disconnected")

        return when (response.code) {
            in 200..299 -> response.bodyBytes.takeIf { it.isNotEmpty() }
            401 -> {
                if (allowRetry) {
                    authenticatedRequest(
                        url = url,
                        command = command,
                        allowRetry = false,
                        invalidatedToken = token,
                    )
                } else {
                    throw SpotifyError.SignIn
                }
            }
            403 -> throw SpotifyError.Restricted
            404 -> throw SpotifyError.NoDevice
            429 -> {
                val retrySeconds = response.retryAfterHeader?.trim()?.toLongOrNull()?.coerceAtLeast(1L) ?: 30L
                retryAfterElapsedMs = clockMs() + (retrySeconds * 1_000L)
                throw SpotifyError.Busy
            }
            else -> throw SpotifyError.Unavailable
        }
    }

    private suspend fun getValidAccessToken(invalidatedToken: String? = null): String {
        initialLoadDeferred.await()
        refreshToken ?: throw SpotifyError.SignIn
        val existing = cachedAccess
        if (existing != null && existing.expiresAtElapsedMs > clockMs() && existing.token != invalidatedToken) {
            return existing.token
        }
        return refreshMutex.withLock {
            val latest = cachedAccess
            if (latest != null && latest.expiresAtElapsedMs > clockMs() && latest.token != invalidatedToken) {
                return@withLock latest.token
            }
            // Read the credential and the generation it belongs to as one snapshot. Reading them
            // separately lets a disconnect slip in between, pairing a pre-disconnect refresh token
            // with the post-disconnect generation so the rotated token would be saved and published.
            val (tokenToUse, expectedGen) = synchronized(sessionLock) {
                (refreshToken ?: throw SpotifyError.SignIn) to generation.get()
            }
            exchangeToken(
                fields = mapOf(
                    "grant_type" to "refresh_token",
                    "refresh_token" to tokenToUse,
                ),
                expectedGeneration = expectedGen,
            )
            synchronized(sessionLock) {
                if (generation.get() != expectedGen) {
                    throw CancellationException("Spotify session changed during token exchange")
                }
                cachedAccess?.token ?: throw SpotifyError.SignIn
            }
        }
    }

    private suspend fun exchangeToken(
        fields: Map<String, String>,
        expectedGeneration: Int,
    ) = withContext(ioDispatcher) {
        val allFields = LinkedHashMap<String, String>(fields.size + 1)
        allFields.putAll(fields)
        allFields["client_id"] = clientId

        val request = SpotifyAuthorization.buildTokenRequest(
            fields = allFields,
            accountsBaseUrl = accountsBaseUrl,
        )
        val response = try {
            executeHttpCall(secureHttpClient, request)
        } catch (e: IOException) {
            throw SpotifyError.Unavailable
        }

        if (generation.get() != expectedGeneration) {
            throw CancellationException("Spotify session changed during token exchange")
        }

        if (response.code != 200) {
            if (fields["grant_type"] == "refresh_token") {
                val errorBody = runCatching {
                    json.decodeFromString(
                        SpotifyErrorBody.serializer(),
                        response.bodyBytes.toString(Charsets.UTF_8),
                    )
                }.getOrNull()
                if (response.code == 400 && errorBody?.error == "invalid_grant") {
                    disconnectOnIo()
                    throw SpotifyError.SignIn
                }
                throw SpotifyError.Unavailable
            }
            throw SpotifyError.SignIn
        }

        val tokenPayload = try {
            json.decodeFromString(
                SpotifyTokenResponse.serializer(),
                response.bodyBytes.toString(Charsets.UTF_8),
            )
        } catch (_: Throwable) {
            throw SpotifyError.SignIn
        }

        val rotatedRefresh = tokenPayload.refreshToken
        if (rotatedRefresh != null) {
            saveRefreshToken(rotatedRefresh, expectedGeneration)
        }

        val expiresInMs = ((tokenPayload.expiresIn - 60L).coerceAtLeast(1L)) * 1_000L
        synchronized(sessionLock) {
            if (generation.get() != expectedGeneration) {
                throw CancellationException("Spotify session changed during token exchange")
            }
            if (refreshToken == null) throw SpotifyError.SignIn
            cachedAccess = CachedAccessToken(
                token = tokenPayload.accessToken,
                expiresAtElapsedMs = clockMs() + expiresInMs,
            )
            _connectedState.value = isConnected
        }
    }

    private suspend fun saveRefreshToken(token: String, expectedGeneration: Int) {
        if (token.isEmpty()) throw SpotifyError.SignIn
        withContext(ioDispatcher) {
            tokenStoreMutex.withLock {
                if (generation.get() != expectedGeneration) {
                    throw CancellationException("Spotify session changed before credential write")
                }
                tokenStore.writeRefreshToken(accountKey, token)
                // Publish while still holding the store lock so a queued disconnect delete cannot run
                // between this write and its publication and erase a newer session's credential.
                val published = synchronized(sessionLock) {
                    if (generation.get() == expectedGeneration) {
                        refreshToken = token
                        _connectedState.value = isConnected
                        true
                    } else {
                        false
                    }
                }
                if (!published) {
                    // The session ended (disconnect or cancelled sign-in) while the write was running.
                    // Remove the credential it left behind so it cannot resurrect on the next launch.
                    if (refreshToken == null) runCatching { tokenStore.deleteRefreshToken(accountKey) }
                    throw CancellationException("Spotify session changed during credential write")
                }
            }
        }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.spotify.com"

        fun isSpotifyInstalled(context: Context): Boolean =
            isPackageInstalled(context, MusicProviderMeta.SPOTIFY_PACKAGE)

        fun openTrackInSpotify(context: Context, trackId: SpotifyTrackId? = null): Boolean {
            val targetUrl = trackId?.url ?: "https://open.spotify.com/"
            val uri = runCatching { Uri.parse(targetUrl) }.getOrNull() ?: return false
            if (isSpotifyInstalled(context)) {
                val appIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(MusicProviderMeta.SPOTIFY_PACKAGE)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(appIntent) }.isSuccess) {
                    return true
                }
            }
            val webIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching { context.startActivity(webIntent) }.isSuccess
        }
    }
}
