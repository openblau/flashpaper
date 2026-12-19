package com.joeblau.flashpaper.core.cloud

import com.google.firebase.firestore.FirebaseFirestoreException
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale

/**
 * Verified Android App Links parser for Flashpaper group invitations (`https://flashpaper.app/invite/{token}`)
 * and Flash Links (`https://flashpaper.app/flash/{id}`).
 *
 * Uses `java.net.URI` rather than `android.net.Uri` so validation works identically in Android runtime
 * and plain JVM unit tests.
 */
object InviteLinkParser {
    private val TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{6,128}$")
    private val ACCEPTED_INVITE_HOSTS = setOf(
        Constants.INVITE_HOST.lowercase(Locale.US),
        "flashpaper.joeblau.com",
    )

    fun buildInviteUrl(token: String): String {
        val clean = token.trim()
        require(TOKEN_REGEX.matches(clean)) { "Invite token must match [A-Za-z0-9_-]{6,128}." }
        return "https://${Constants.INVITE_HOST}${Constants.INVITE_PATH_PREFIX}$clean"
    }

    fun buildFlashLinkUrl(id: String): String {
        val clean = id.trim()
        require(TOKEN_REGEX.matches(clean)) { "Flash link ID must match [A-Za-z0-9_-]{6,128}." }
        return "https://${Constants.INVITE_HOST}${Constants.FLASH_LINK_PATH_PREFIX}$clean"
    }

    /**
     * Strictly validates an incoming group invitation App Link:
     * - Scheme MUST be `https`
     * - Host MUST be `flashpaper.app` (case-insensitive, no port override, no userinfo)
     * - Path MUST be `/invite/{token}` with a single valid `[A-Za-z0-9_-]{6,128}` token segment
     *
     * Returns the extracted token or `null` if invalid or untrusted.
     */
    fun parseInviteToken(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (host !in ACCEPTED_INVITE_HOSTS) return null
        if (uri.port != -1 || !uri.userInfo.isNullOrEmpty()) return null

        val path = uri.rawPath ?: return null
        if (!path.startsWith(Constants.INVITE_PATH_PREFIX)) return null
        val remainder = path.removePrefix(Constants.INVITE_PATH_PREFIX).trimEnd('/')
        if (remainder.isEmpty() || '/' in remainder) return null
        return remainder.takeIf { TOKEN_REGEX.matches(it) }
    }

    /**
     * Canonicalizes a valid invite URL to `https://flashpaper.app/invite/{token}`, stripping
     * stray query parameters/fragments/trailing slashes. Returns `null` if invalid.
     */
    fun canonicalizeInviteUrl(rawUrl: String?): String? =
        parseInviteToken(rawUrl)?.let(::buildInviteUrl)

    fun parseFlashLinkId(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (host !in ACCEPTED_INVITE_HOSTS) return null
        if (uri.port != -1 || !uri.userInfo.isNullOrEmpty()) return null
        val path = uri.rawPath ?: return null
        if (!path.startsWith(Constants.FLASH_LINK_PATH_PREFIX)) return null
        val remainder = path.removePrefix(Constants.FLASH_LINK_PATH_PREFIX).trimEnd('/')
        if (remainder.isEmpty() || '/' in remainder) return null
        return remainder.takeIf { TOKEN_REGEX.matches(it) }
    }
}

/**
 * Single-message invitation text builder mirroring Apple's `GroupInvitation` (`GroupInvitation.swift`).
 * Keeps both the group link and optional install link in one message so share sheets that accept
 * a single text item never drop either link.
 */
object GroupInvitationFormatter {
    private val PLAY_STORE_HOSTS = setOf("play.google.com", "flashpaper.app", "flashpaper.joeblau.com")

    fun groupDisplayName(group: FlashGroup): String =
        group.name.trim().takeIf { it.isNotEmpty() } ?: "Group"

    fun formatMessage(
        groupName: String? = null,
        inviteUrl: String? = null,
        installLink: String? = null,
    ): String {
        val validatedInstall = validInstallLink(installLink)
        val cleanUrl = inviteUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanUrl != null) {
            val title = groupName?.trim()?.takeIf { it.isNotEmpty() } ?: "Group"
            val builder = StringBuilder()
            builder.append("Join \u201C").append(title).append("\u201D on Flashpaper\n").append(cleanUrl)
            if (validatedInstall != null) {
                builder.append("\n\nNew to Flashpaper? Install it on Google Play, then tap the group link above.\n")
                builder.append(validatedInstall)
            }
            return builder.toString()
        }
        return if (validatedInstall != null) {
            "Try Flashpaper with me!\n$validatedInstall"
        } else {
            "Want to try Flashpaper with me?"
        }
    }

    private fun validInstallLink(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        return if (host in PLAY_STORE_HOSTS) trimmed else null
    }
}

/**
 * Exact mirror of Apple's `GroupJoinOutcome` (`CKContainer+Groups.swift`).
 */
sealed interface GroupInvitationOutcome {
    val group: FlashGroup

    data class Joined(override val group: FlashGroup) : GroupInvitationOutcome
    data class AlreadyMember(override val group: FlashGroup) : GroupInvitationOutcome
}

@Serializable
private data class PendingInviteEntry(
    val token: String,
    val canonicalUrl: String,
    val receivedAtEpochMs: Long,
    val opened: Boolean = false,
)

/**
 * Encrypted persistent queue holding incoming verified Android App Link group invitations
 * across sign-in, interrupted onboarding, offline states, and app relaunches.
 *
 * 1:1 port of `GroupInvitationInbox` in `apple/Flashpaper/Types/World/CloudKit/GroupInvitation.swift`:
 * - Encrypts the queue at rest using a 256-bit symmetric key stored in [SecretKeyStore] +
 *   ChaCha20-Poly1305 AEAD, written atomically and removed completely once empty.
 * - Deduplicates invitations by invite token while preserving FIFO order.
 * - Retries transient network/auth/service failures automatically on sign-in or reconnect.
 * - Discards permanently invalid/expired invites and emits the exact Apple error string
 *   `"Couldn’t join the group. Ask for a new invite."` on [errorMessage].
 * - Triggers [HapticCue.SUCCESS] strictly when an invite transitions to [GroupInvitationOutcome.Joined].
 */
class GroupInvitationInbox(
    private val storageFile: File,
    private val secretKeyStore: SecretKeyStore,
    private val isSignedIn: () -> Boolean,
    private val acceptInvite: suspend (canonicalInviteUrl: String) -> Result<GroupInvitationOutcome>,
    private val hapticsEngine: HapticsEngine? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    scope: CoroutineScope? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val listSerializer = ListSerializer(PendingInviteEntry.serializer())
    private val queueMutex = Mutex()
    private val processMutex = Mutex()

    private val pending = mutableListOf<PendingInviteEntry>()
    private var loadedFromDisk = false

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _pendingUrls = MutableStateFlow<List<String>>(emptyList())
    val pendingUrls: StateFlow<List<String>> = _pendingUrls.asStateFlow()

    private val _hasOpenedInvite = MutableStateFlow(false)
    val hasOpenedInvite: StateFlow<Boolean> = _hasOpenedInvite.asStateFlow()

    private fun publishPendingLocked() {
        _pendingUrls.value = pending.map { it.canonicalUrl }
        _hasOpenedInvite.value = pending.any { it.opened }
    }

    init {
        scope?.launch(ioDispatcher) {
            queueMutex.withLock {
                ensureLoadedLocked()
            }
        }
    }

    /**
     * Validates, deduplicates, and atomically persists an incoming invite URL.
     * Returns `true` if the URL was a valid Flashpaper App Link (whether newly queued or already queued).
     */
    suspend fun enqueue(inviteUrl: String, opened: Boolean = false): Boolean {
        val token = InviteLinkParser.parseInviteToken(inviteUrl) ?: return false
        val canonical = InviteLinkParser.buildInviteUrl(token)
        withContext(ioDispatcher) {
            queueMutex.withLock {
                ensureLoadedLocked()
                val index = pending.indexOfFirst { it.token == token }
                if (index < 0) {
                    pending.add(
                        PendingInviteEntry(
                            token = token,
                            canonicalUrl = canonical,
                            receivedAtEpochMs = clockMs(),
                            opened = opened,
                        ),
                    )
                } else if (opened && !pending[index].opened) {
                    // A notification can arrive before the user taps it.
                    pending[index] = pending[index].copy(opened = true)
                } else {
                    return@withLock
                }
                persistLocked()
                publishPendingLocked()
            }
        }
        return true
    }

    /**
     * Processes all pending invites in FIFO order if a user is currently signed in.
     * Returns the number of invites that succeeded (`Joined` or `AlreadyMember`) in this pass.
     */
    suspend fun processPending(): Int {
        if (!isSignedIn()) return 0
        return processMutex.withLock {
            withContext(ioDispatcher) {
                queueMutex.withLock {
                    ensureLoadedLocked()
                }
            }
            var acceptedCount = 0
            val attempted = HashSet<String>()

            while (isSignedIn()) {
                val nextEntry = queueMutex.withLock {
                    pending.firstOrNull { it.token !in attempted }
                } ?: break

                attempted.add(nextEntry.token)

                val outcomeResult = acceptInvite(nextEntry.canonicalUrl)
                if (outcomeResult.isSuccess) {
                    val outcome = outcomeResult.getOrThrow()
                    acceptedCount += 1
                    if (outcome is GroupInvitationOutcome.Joined) {
                        hapticsEngine?.play(HapticCue.SUCCESS)
                    }
                    removeEntry(nextEntry.token)
                } else {
                    val error = outcomeResult.exceptionOrNull()
                    if (error != null && shouldRetry(error)) {
                        FirebaseRuntime.safeLogInfo(
                            TAG,
                            "Will retry pending group invitation when Flashpaper reconnects.",
                        )
                        continue
                    }
                    _errorMessage.value = PERMANENT_JOIN_FAILURE_MESSAGE
                    removeEntry(nextEntry.token)
                }
            }
            acceptedCount
        }
    }

    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    suspend fun pendingCount(): Int = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            pending.size
        }
    }

    private suspend fun removeEntry(token: String) = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            pending.removeAll { it.token == token }
            persistLocked()
            publishPendingLocked()
        }
    }

    private fun ensureLoadedLocked() {
        if (loadedFromDisk) return
        loadedFromDisk = true
        loadPersistedLocked()
    }

    private fun loadPersistedLocked() {
        if (!storageFile.exists()) return
        val loaded = runCatching {
            val encrypted = storageFile.readBytes()
            val key = secretKeyStore.readKey(INVITE_QUEUE_KEY_ALIAS) ?: return
            val plaintext = try {
                PublicKeyCryptography.openSymmetric(encrypted, key)
            } finally {
                key.fill(0)
            }
            json.decodeFromString(listSerializer, plaintext.toString(Charsets.UTF_8))
                .filter { InviteLinkParser.parseInviteToken(it.canonicalUrl) == it.token }
        }.getOrNull() ?: return

        pending.clear()
        pending.addAll(loaded)
        publishPendingLocked()
    }

    private fun persistLocked() {
        runCatching {
            if (pending.isEmpty()) {
                if (storageFile.exists()) {
                    storageFile.delete()
                }
                return
            }
            val key = getOrCreateQueueKey()
            val encrypted = try {
                val payload = json.encodeToString(listSerializer, pending).toByteArray(Charsets.UTF_8)
                PublicKeyCryptography.sealSymmetric(payload, key)
            } finally {
                key.fill(0)
            }
            MediaStoragePaths.writeAtomically(storageFile, encrypted)
        }.onFailure { error ->
            FirebaseRuntime.safeLogError(TAG, "Could not update pending group invitations", error)
        }
    }

    private fun getOrCreateQueueKey(): ByteArray {
        secretKeyStore.readKey(INVITE_QUEUE_KEY_ALIAS)?.let { existing ->
            if (existing.size == PublicKeyCryptography.KEY_SIZE_BYTES) return existing
            existing.fill(0)
        }
        val generated = PublicKeyCryptography.generateSymmetricKey()
        secretKeyStore.storeKey(INVITE_QUEUE_KEY_ALIAS, generated)
        return generated
    }

    companion object {
        private const val TAG = "GroupInvitationInbox"
        const val INVITE_QUEUE_KEY_ALIAS: String = "pending_group_invites_key"
        const val PERMANENT_JOIN_FAILURE_MESSAGE: String = "Couldn’t join the group. Ask for a new invite."

        /**
         * 1:1 mirror of Apple's `GroupInvitationInbox.shouldRetry(_:)`:
         * retries transient network, rate-limit, auth, cancellation, and IO failures while
         * rejecting invalid/expired/revoked invite errors permanently.
         */
        fun shouldRetry(error: Throwable): Boolean = when (error) {
            is FirebaseFirestoreException -> when (error.code) {
                FirebaseFirestoreException.Code.CANCELLED,
                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
                FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED,
                FirebaseFirestoreException.Code.ABORTED,
                FirebaseFirestoreException.Code.INTERNAL,
                FirebaseFirestoreException.Code.UNAVAILABLE,
                FirebaseFirestoreException.Code.UNAUTHENTICATED,
                -> true
                else -> false
            }
            is CloudSyncError.NetworkError,
            is CloudSyncError.AccountUnavailable,
            is IOException,
            is CancellationException,
            -> true
            is CloudSyncError.InviteInvalid,
            is CloudSyncError.ValidationError,
            is CloudSyncError.NotFound,
            is CloudSyncError.PermissionDenied,
            -> false
            else -> {
                val msg = error.message.orEmpty().lowercase(Locale.US)
                "unavailable" in msg ||
                    "network" in msg ||
                    "timeout" in msg ||
                    "rate" in msg ||
                    "busy" in msg ||
                    "unauthenticated" in msg
            }
        }
    }
}
