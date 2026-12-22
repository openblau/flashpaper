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
 * Verified Android App Links parser for Flashpaper group invitations (`https://flashpaper.joeblau.com/invite/{token}`)
 * and Flash Links (`https://flashpaper.joeblau.com/flash/{id}`).
 *
 * Uses `java.net.URI` rather than `android.net.Uri` so validation works identically in Android runtime
 * and plain JVM unit tests.
 */
object InviteLinkParser {
    private val TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{6,128}$")
    private val ACCEPTED_INVITE_HOSTS = Constants.ACCEPTED_INVITE_HOSTS.mapTo(HashSet()) { it.lowercase(Locale.US) }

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
     * - Host MUST be in [Constants.ACCEPTED_INVITE_HOSTS] (case-insensitive, no port override, no userinfo)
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
     * Canonicalizes a valid invite URL to `https://flashpaper.joeblau.com/invite/{token}`, stripping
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
    private val PLAY_STORE_HOSTS = setOf("play.google.com", "flashpaper.joeblau.com")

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
    val accountUid: String? = null,
    val requiresConfirmation: Boolean = false,
)

/**
 * Encrypted persistent queue holding incoming verified Android App Link group invitations
 * across sign-in, interrupted onboarding, offline states, and app relaunches.
 *
 * 1:1 port of `GroupInvitationInbox` in `apple/Flashpaper/Types/World/CloudKit/GroupInvitation.swift`:
 * - Encrypts the queue at rest using a 256-bit symmetric key stored in [SecretKeyStore] +
 *   ChaCha20-Poly1305 AEAD, written atomically and removed completely once empty.
 * - Deduplicates invitations by invite token and intended account while preserving FIFO order.
 * - Retries transient network/auth/service failures automatically on sign-in or reconnect.
 * - Discards permanently invalid/expired invites and emits the exact Apple error string
 *   `"Couldn’t join the group. Ask for a new invite."` on [errorMessage].
 * - Triggers [HapticCue.SUCCESS] strictly when an invite transitions to [GroupInvitationOutcome.Joined].
 */
class GroupInvitationInbox(
    private val storageFile: File,
    private val secretKeyStore: SecretKeyStore,
    private val isSignedIn: () -> Boolean,
    private val currentAccountUid: () -> String? = { null },
    private val canProcess: () -> Boolean = { true },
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

    private val _pendingConfirmationUrls = MutableStateFlow<List<String>>(emptyList())
    val pendingConfirmationUrls: StateFlow<List<String>> = _pendingConfirmationUrls.asStateFlow()

    private fun isVisibleLocked(entry: PendingInviteEntry): Boolean {
        val accountUid = if (isSignedIn()) currentAccountUid() else null
        return entry.accountUid == null || entry.accountUid == accountUid ||
            (accountUid == null && entry.accountUid == LEGACY_TEST_ACCOUNT_UID && isSignedIn())
    }

    private fun publishPendingLocked() {
        val visible = pending.filter(::isVisibleLocked)
        _pendingUrls.value = visible.map { it.canonicalUrl }
        _hasOpenedInvite.value = visible.any { it.opened }
        _pendingConfirmationUrls.value = visible.filter { it.requiresConfirmation }.map { it.canonicalUrl }
    }

    private fun eligibleAccountUid(): String? {
        if (!isSignedIn()) return null
        return currentAccountUid() ?: LEGACY_TEST_ACCOUNT_UID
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
    suspend fun enqueue(
        inviteUrl: String,
        opened: Boolean = false,
        requireConfirmation: Boolean = false,
    ): Boolean {
        val token = InviteLinkParser.parseInviteToken(inviteUrl) ?: return false
        val canonical = InviteLinkParser.buildInviteUrl(token)
        withContext(ioDispatcher) {
            queueMutex.withLock {
                ensureLoadedLocked()
                // Signed-out and demo sessions must never bind pending invites to a non-cloud UID.
                val accountUid = if (isSignedIn()) currentAccountUid() else null
                val index = pending.indexOfFirst {
                    it.token == token && (it.accountUid == accountUid || it.accountUid == null)
                }
                if (index < 0) {
                    pending.add(
                        PendingInviteEntry(
                            token = token,
                            canonicalUrl = canonical,
                            receivedAtEpochMs = clockMs(),
                            opened = opened,
                            accountUid = accountUid,
                            requiresConfirmation = requireConfirmation,
                        ),
                    )
                } else {
                    val existing = pending[index]
                    val updated = existing.copy(
                        opened = existing.opened || opened,
                        accountUid = existing.accountUid ?: accountUid,
                        requiresConfirmation = existing.requiresConfirmation && requireConfirmation,
                    )
                    if (updated == existing) return@withLock
                    pending[index] = updated
                }
                persistLocked()
                publishPendingLocked()
            }
        }
        return true
    }

    /** Marks a pending externally opened invite URL as explicitly confirmed by the user so [processPending] will join it. */
    suspend fun confirmPendingInvite(inviteUrl: String): Boolean {
        val token = InviteLinkParser.parseInviteToken(inviteUrl) ?: return false
        var found = false
        withContext(ioDispatcher) {
            queueMutex.withLock {
                ensureLoadedLocked()
                val accountUid = if (isSignedIn()) currentAccountUid() else null
                for (index in pending.indices) {
                    val entry = pending[index]
                    if (entry.token == token && (entry.accountUid == null || entry.accountUid == accountUid)) {
                        pending[index] = entry.copy(
                            requiresConfirmation = false,
                            accountUid = entry.accountUid ?: accountUid,
                        )
                        found = true
                    }
                }
                if (found) {
                    persistLocked()
                    publishPendingLocked()
                }
            }
        }
        return found
    }

    /** Dismisses an unconfirmed externally opened invite URL without joining the group. */
    suspend fun dismissPendingInvite(inviteUrl: String) {
        val token = InviteLinkParser.parseInviteToken(inviteUrl) ?: return
        withContext(ioDispatcher) {
            queueMutex.withLock {
                ensureLoadedLocked()
                val accountUid = if (isSignedIn()) currentAccountUid() else null
                val removed = pending.removeAll { entry ->
                    entry.token == token && (entry.accountUid == null || entry.accountUid == accountUid)
                }
                if (removed) {
                    persistLocked()
                    publishPendingLocked()
                }
            }
        }
    }

    /**
     * Processes all pending invites in FIFO order if a user is currently signed in.
     * Returns the number of invites that succeeded (`Joined` or `AlreadyMember`) in this pass.
     */
    suspend fun processPending(): Int {
        val initialUid = eligibleAccountUid() ?: return 0
        if (!canProcess()) return 0
        return processMutex.withLock {
            if (!canProcess()) return@withLock 0
            withContext(ioDispatcher) {
                queueMutex.withLock {
                    ensureLoadedLocked()
                    var changed = false
                    for (index in pending.indices) {
                        if (pending[index].accountUid == null) {
                            pending[index] = pending[index].copy(accountUid = initialUid)
                            changed = true
                        }
                    }
                    if (changed) {
                        persistLocked()
                        publishPendingLocked()
                    }
                }
            }
            var acceptedCount = 0
            val attempted = HashSet<String>()

            while (eligibleAccountUid() == initialUid && canProcess()) {
                val nextEntry = queueMutex.withLock {
                    pending.firstOrNull {
                        it.accountUid == initialUid &&
                            !it.requiresConfirmation &&
                            "${it.accountUid}:${it.token}" !in attempted
                    }
                } ?: break

                attempted.add("$initialUid:${nextEntry.token}")

                val outcomeResult = acceptInvite(nextEntry.canonicalUrl)
                if (outcomeResult.isSuccess) {
                    val outcome = outcomeResult.getOrThrow()
                    acceptedCount += 1
                    if (outcome is GroupInvitationOutcome.Joined) {
                        hapticsEngine?.play(HapticCue.SUCCESS)
                    }
                    removeEntry(nextEntry.token, initialUid)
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
                    removeEntry(nextEntry.token, initialUid)
                }
            }
            acceptedCount
        }
    }

    suspend fun refreshAccountScope() = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            publishPendingLocked()
        }
    }

    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    suspend fun pendingCount(): Int = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            pending.count(::isVisibleLocked)
        }
    }

    internal suspend fun pendingCountForAccount(uid: String): Int = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            pending.count { it.accountUid == uid }
        }
    }

    suspend fun clearForAccount(uid: String) = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            pending.removeAll { it.accountUid == uid }
            persistLocked()
            publishPendingLocked()
        }
    }

    private suspend fun removeEntry(token: String, accountUid: String) = withContext(ioDispatcher) {
        queueMutex.withLock {
            ensureLoadedLocked()
            pending.removeAll { it.token == token && it.accountUid == accountUid }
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

        var normalized = false
        val repaired = loaded.map { entry ->
            if (entry.accountUid == GoogleAuthRepository.DEFAULT_DEMO_UID) {
                normalized = true
                entry.copy(accountUid = null)
            } else {
                entry
            }
        }
        pending.clear()
        pending.addAll(repaired)
        if (normalized) persistLocked()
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
        private const val LEGACY_TEST_ACCOUNT_UID = "__legacy_test_account__"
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
            is CloudSyncError.DriveConsentRequired,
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
