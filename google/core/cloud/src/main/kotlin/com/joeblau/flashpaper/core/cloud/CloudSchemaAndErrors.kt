package com.joeblau.flashpaper.core.cloud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.ProfileAvatarProcessor
import com.joeblau.flashpaper.core.model.ProfileName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1:1 mirror of Apple's `CKRecord.RecordType` constants (`CKRecord+Extensions.swift`)
 * mapped onto Firestore collections and message routing types.
 */
object CloudRecordType {
    const val MESSAGE: String = "Message"
    const val VIDEO_ENVELOPE: String = "VideoEnvelope"
    const val VIDEO_RECEIPT: String = "VideoReceipt"
    const val GROUP: String = "Group"
    const val USER_ALIAS: String = "UserAlias"
    const val INBOX: String = "Inbox"
    const val PRIVATE_KEY: String = "PrivateKey"
    const val PUBLIC_KEY: String = "PublicKey"
}

/**
 * 1:1 mirror of Apple's `CloudKitKeys.swift` (`UserAliasKey`, `GroupKey`, `MessageKey`, `CryptoKey`)
 * paired with Firestore collections and legacy Cloud Storage paths.
 */
internal object AccountIdentifier {
    private val VALID = Regex("[A-Za-z0-9._-]{1,128}")

    fun isValid(value: String): Boolean = VALID.matches(value)

    fun validDistinct(values: Collection<String>): List<String> =
        values.filter(::isValid).distinct()
}

object CloudSchema {
    const val COLLECTION_USERS: String = "users"
    const val COLLECTION_PUBLIC_KEYS: String = "publicKeys"
    const val SUBCOLLECTION_PRIVATE_KEYS: String = "privateKeys"
    const val COLLECTION_GROUPS: String = "groups"
    const val COLLECTION_DELETED_GROUPS: String = "deletedGroups"
    const val COLLECTION_INVITES: String = "invites"
    const val SUBCOLLECTION_MESSAGES: String = "messages"
    const val SUBCOLLECTION_VIDEO_ENVELOPES: String = "videoEnvelopes"
    const val SUBCOLLECTION_VIDEO_RECEIPTS: String = "videoReceipts"
    const val COLLECTION_PUBLIC_MESSAGES: String = "publicMessages"
    const val SUBCOLLECTION_DEVICES: String = "devices"
    const val SUBCOLLECTION_DEVICE_TOKENS: String = SUBCOLLECTION_DEVICES

    const val MAX_GROUP_ID_LENGTH: Int = 128
    private val GROUP_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,$MAX_GROUP_ID_LENGTH}")
    private val MEMBER_UID_PATTERN = Regex("[A-Za-z0-9._-]{1,128}")

    fun isValidGroupId(id: String): Boolean = id != "public" && GROUP_ID_PATTERN.matches(id)

    fun isUsableMemberUid(uid: String): Boolean = uid != "." && uid != ".." && MEMBER_UID_PATTERN.matches(uid)

    fun isSupportedDeliveryFolder(folder: String): Boolean {
        if (folder == COLLECTION_PUBLIC_MESSAGES) return true
        val parts = folder.split('/')
        return parts.size == 3 && parts[0] == COLLECTION_GROUPS && isValidGroupId(parts[1]) &&
            (parts[2] == SUBCOLLECTION_MESSAGES || parts[2] == SUBCOLLECTION_VIDEO_ENVELOPES)
    }

    fun deliveryFolderForDocumentPath(documentPath: String): String? {
        val folder = documentPath.substringBeforeLast('/', missingDelimiterValue = "")
        val recordId = documentPath.substringAfterLast('/', missingDelimiterValue = "")
        return folder.takeIf { recordId.isNotEmpty() && isSupportedDeliveryFolder(it) }
    }

    const val PRIVATE_KEY_DOCUMENT_ID: String = "flashpaper-private-key"

    fun userDeviceDocumentPath(uid: String, deviceId: String): String =
        "$COLLECTION_USERS/$uid/$SUBCOLLECTION_DEVICES/$deviceId"

    fun userAliasDocumentId(uid: String): String = "flashpaper-user-$uid"

    private val HEX_64_PATTERN = Regex("^[0-9a-f]{64}$")

    fun isOwnedPublicKeyDoc(docId: String, uid: String): Boolean {
        if (!AccountIdentifier.isValid(uid)) return false
        val base = publicKeyDocumentId(uid)
        if (docId == uid || docId == base) return true
        val prefix = "$base-"
        return docId.length == prefix.length + 64 &&
            docId.startsWith(prefix) &&
            HEX_64_PATTERN.matches(docId.substring(prefix.length))
    }

    fun publicKeyDocumentId(uid: String, agreementPublicKey: ByteArray? = null): String {
        val base = "flashpaper-public-key-$uid"
        if (agreementPublicKey == null) return base
        val digest = MessageDigest.getInstance("SHA-256").digest(agreementPublicKey)
        val suffix = buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append("0123456789abcdef"[value ushr 4])
                append("0123456789abcdef"[value and 0x0f])
            }
        }
        return "$base-$suffix"
    }

    fun avatarStoragePath(uid: String): String = "avatars/$uid/profile.jpg"

    fun groupIconStoragePath(groupId: String): String = "groups/$groupId/icon.png"

    fun messageAssetStoragePath(groupId: String, messageId: String, part: String): String =
        "groups/$groupId/messages/$messageId/$part.dat"

    fun videoEnvelopeStoragePath(groupId: String, envelopeId: String): String =
        "groups/$groupId/videoEnvelopes/$envelopeId.bin"

    enum class UserAliasKey(val rawValue: String) {
        NAME("name"),
        AVATAR("avatar"),
        CREATOR("creator"),
    }

    enum class GroupKey(val rawValue: String) {
        NAME("name"),
        AVATAR("avatar"),
        USER_COUNT("userCount"),
        CREATOR("creator"),
    }

    enum class MessageKey(val rawValue: String) {
        MEDIA("media"),
        CIPHERTEXT("ciphertext"),
        SIGNATURE("signature"),
        SENDER_SIGNING_KEY("senderSigningKey"),
        RECIPIENT("recipient"),
        RECIPIENT_RECORD_NAME("recipientRecordName"),
        NOTIFICATION("notification"),
        VIDEO_MANIFEST("videoManifest"),
        MANIFEST_SIGNATURE("manifestSignature"),
        VIDEO_REFERENCE("videoReference"),
    }

    enum class CryptoKey(val rawValue: String) {
        VIDEO_ENVELOPE_VERSION("videoEnvelopeVersion"),
        CRYPTO_VERSION("cryptoVersion"),
        ENCRYPTION("encryption"),
        SIGNING("signing"),
        PREVIOUS_SIGNING("previousSigning"),
        CREATOR("creator"),
    }
}

/**
 * 1:1 mirror of Apple's `CKDatabase.Scope` used for ownership and flush-authorization boundaries.
 */
@Serializable
enum class CloudDatabaseScope {
    PRIVATE,
    SHARED,
    PUBLIC,
}

/**
 * 1:1 mirror of Apple's `CloudKitSyncError` (`CKContainer+Extensions.swift`) plus sanitized
 * Google Account / Google Cloud sign-in error formatting (`CKContainer+User.swift`).
 */
sealed class CloudSyncError(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class AccountUnavailable(
        val reason: String = "No Google Account is signed in on this device. Sign in to Google, then try again.",
        cause: Throwable? = null,
    ) : CloudSyncError(reason, cause)

    class MissingUserRecordId(
        message: String = "Unable to determine the current user account ID.",
    ) : CloudSyncError(message)

    class MissingShareReference(
        message: String = "This group does not have an associated share link.",
    ) : CloudSyncError(message)

    class MissingShareUrl(
        message: String = "Could not generate a share link for this group.",
    ) : CloudSyncError(message)

    class MissingSigningKeys(
        message: String = "Local signing keys are unavailable.",
    ) : CloudSyncError(message)

    class MissingEncryptionKey(
        message: String = "Local encryption key is unavailable.",
    ) : CloudSyncError(message)

    class NoRecipientsInGroup(
        val groupName: String = "Group",
        message: String = "There are no other participants in this group yet.",
    ) : CloudSyncError(message)

    class MissingRecipientKeys(
        val groupName: String,
        val expectedCount: Int,
        val resolvedCount: Int,
        message: String = "Missing encryption keys for $groupName ($resolvedCount/$expectedCount ready).",
    ) : CloudSyncError(message)

    class ValidationError(
        message: String,
    ) : CloudSyncError(message)

    class PermissionDenied(
        message: String = "Flashpaper can’t access your cloud data right now. Please try again in a few minutes.",
        cause: Throwable? = null,
    ) : CloudSyncError(message, cause)

    class DriveConsentRequired(
        message: String = "Allow Google Drive access to sync your Flashpaper files.",
        cause: Throwable? = null,
    ) : CloudSyncError(message, cause)

    class NetworkError(
        message: String = "Check your internet connection and try again.",
        cause: Throwable? = null,
        val retryAfterSeconds: Double? = null,
    ) : CloudSyncError(message, cause)

    class InviteInvalid(
        message: String = "Couldn’t join the group. Ask for a new invite.",
        cause: Throwable? = null,
    ) : CloudSyncError(message, cause)

    class NotFound(
        message: String = "The requested record could not be found.",
        cause: Throwable? = null,
    ) : CloudSyncError(message, cause)

    class PartialCleanup(
        val deletedCount: Int,
        val failedCount: Int,
    ) : CloudSyncError(
        "Deleted $deletedCount messages; $failedCount could not be removed. Try again to finish cleanup.",
    )

    companion object {
        const val MAX_SIGN_IN_RETRY_DELAY_SECONDS: Double = 5.0

        /**
         * Mirrors Apple's `CKContainer.signInRetryDelay(for:)`: honors finite retry-after
         * hints strictly within `0.0..5.0` seconds inclusive.
         */
        fun signInRetryDelaySeconds(retryAfterSeconds: Double?): Double? {
            if (retryAfterSeconds == null || !retryAfterSeconds.isFinite()) return null
            return if (retryAfterSeconds in 0.0..MAX_SIGN_IN_RETRY_DELAY_SECONDS) {
                retryAfterSeconds
            } else {
                null
            }
        }

        /**
         * Strictly sanitized user-facing sign-in error copy mirroring Apple's
         * `CKContainer.signInMessage(for:)` — never exposes raw server descriptions,
         * document IDs, account emails, or internal stack diagnostics.
         */
        fun signInMessage(error: Throwable): String {
            if (error is CloudSyncError) {
                return error.message
            }
            val name = error::class.java.simpleName.lowercase(Locale.US)
            val msg = error.message.orEmpty().lowercase(Locale.US)
            return when {
                "unauthenticated" in msg || "not_authenticated" in msg || "credential" in name ->
                    "Sign in to your Google Account, then try again."
                "network" in name || "network" in msg || "unavailable" in msg || "timeout" in msg || "unknownhost" in name ->
                    "Check your internet connection and try again."
                "permission" in msg || "denied" in msg || "forbidden" in msg || "appcheck" in msg ->
                    "Flashpaper can’t access cloud services right now. Please try again in a few minutes."
                else ->
                    "Couldn’t connect to Flashpaper. Please try again."
            }
        }
    }
}

object GroupName {
    fun usable(name: String?): String? {
        val trimmed = name?.let(::trimTitleEdges)?.takeIf { it.isNotEmpty() } ?: return null
        return trimmed.takeIf { it.length <= Constants.MAX_CLOUD_NAME_LENGTH }
    }
}

/**
 * Safe Firebase availability guard so every repository in `:core:cloud` runs cleanly
 * both with production `google-services.json` AND in offline/demo/emulator/JVM mode
 * without ever crashing on uninitialized Firebase singletons.
 */
object FirebaseRuntime {
    private const val TAG = "FlashpaperCloud"

    fun isConfigured(context: Context?): Boolean {
        if (context == null) return false
        return try {
            FirebaseApp.getApps(context.applicationContext).isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    fun installAppCheckIfConfigured(context: Context) {
        if (!isConfigured(context)) return
        runCatching {
            FirebaseAppCheck.getInstance()
                .installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())
        }.onFailure { error ->
            safeLogWarn(TAG, "Skipping Play Integrity App Check install: ${error.message}")
        }
    }

    internal fun safeLogInfo(tag: String, message: String) {
        runCatching { Log.i(tag, message) }
    }

    internal fun safeLogWarn(tag: String, message: String) {
        runCatching { Log.w(tag, message) }
    }

    internal fun safeLogError(tag: String, message: String, error: Throwable? = null) {
        runCatching {
            if (error != null) Log.e(tag, message, error) else Log.e(tag, message)
        }
    }
}

/**
 * 1:1 port of Apple's `UIImage+Extensions.swift` (`profilePhotoData()` & `groupThumbnail(from:)`).
 * Delegates profile avatar compression to [ProfileAvatarProcessor] so UI preview and cloud upload
 * share identical EXIF orientation handling, `<= 256×256` sizing (no upscaling), and `<= 32_000`-byte
 * JPEG limits without redundant lossy re-encoding.
 */
object AvatarImageProcessor {
    const val AVATAR_SIDE_PX: Int = ProfileAvatarProcessor.MAX_DIMENSION_PX
    const val APPLE_EXIF_SAFE_AVATAR_MAX_BYTES: Int = ProfileAvatarProcessor.MAX_BYTES
    const val GROUP_THUMBNAIL_SIDE_PX: Int = 180
    const val GROUP_THUMBNAIL_QUALITY: Int = 90

    /**
     * Normalizes EXIF orientation, center-crops without upscaling, and compresses [rawImageBytes]
     * into an opaque JPEG `<= 32_000` bytes. Returns `null` when unreadable or impossible to fit.
     */
    fun compressProfileAvatar(rawImageBytes: ByteArray): ByteArray? =
        ProfileAvatarProcessor.compressProfileAvatar(rawImageBytes)

    /** Returns the first non-empty encoded avatar within the EXIF-safe budget, trying qualities high to low. */
    internal fun firstAvatarJpegWithinBudget(encode: (quality: Int) -> ByteArray?): ByteArray? =
        ProfileAvatarProcessor.selectEncodedBytesWithinBudget(
            maxBytes = APPLE_EXIF_SAFE_AVATAR_MAX_BYTES,
            qualitySteps = ProfileAvatarProcessor.QUALITY_STEPS,
            encoder = encode,
        )

    /**
     * Mirrors Apple's `CKContainer.groupThumbnail(from:)` (`180×180`, JPEG quality 90).
     */
    fun createGroupThumbnail(
        rawImageBytes: ByteArray,
        sidePx: Int = GROUP_THUMBNAIL_SIDE_PX,
        quality: Int = GROUP_THUMBNAIL_QUALITY,
    ): ByteArray? {
        if (rawImageBytes.isEmpty() || sidePx <= 0) return null
        val decoded = runCatching {
            BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size)
        }.getOrNull() ?: return rawImageBytes.copyOf()

        return try {
            if (decoded.width <= 0 || decoded.height <= 0) return null
            val scale = sidePx.toFloat() / min(decoded.width, decoded.height).toFloat()
            val scaledW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val scaledH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val target = Bitmap.createBitmap(sidePx, sidePx, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(target)
                val left = (sidePx - scaledW) / 2f
                val top = (sidePx - scaledH) / 2f
                val dst = RectF(left, top, left + scaledW, top + scaledH)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(decoded, null, dst, paint)
                val out = ByteArrayOutputStream()
                if (target.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    out.toByteArray()
                } else {
                    null
                }
            } finally {
                target.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }
}

/**
 * 1:1 mirror of Apple's `URL+Extensions.swift` deterministic media storage directories,
 * sortable timestamp filenames (`%017.6f-<UUID>`), and atomic file writes.
 */
object MediaStoragePaths {
    private const val INBOX_DIR = "inbox"
    private const val OUTBOX_DIR = "outbox"
    private const val ENCRYPTED_OUTBOX_DIR = "encrypted-outbox"
    private const val AVATARS_DIR = "avatars"
    private const val GROUP_ICONS_DIR = "group-icons"
    private const val PENDING_INVITES_FILE = "PendingGroupInvites.enc"

    private fun accountDirectory(base: File, uid: String?): File {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() }?.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (cleanUid != null) File(base, cleanUid) else base
    }

    fun inboxDirectory(rootDir: File, uid: String? = null): File =
        accountDirectory(File(rootDir, INBOX_DIR), uid)

    fun outboxDirectory(rootDir: File, uid: String? = null): File =
        accountDirectory(File(rootDir, OUTBOX_DIR), uid)

    fun encryptedOutboxDirectory(rootDir: File, uid: String? = null): File =
        accountDirectory(File(rootDir, ENCRYPTED_OUTBOX_DIR), uid)

    fun avatarsDirectory(rootDir: File): File = File(rootDir, AVATARS_DIR)

    fun avatarDirectoryForAccount(rootDir: File, uid: String): File =
        accountDirectory(avatarsDirectory(rootDir), uid)

    fun legacyAvatarFile(rootDir: File, uid: String): File =
        File(avatarsDirectory(rootDir), "$uid.jpg")

    /**
     * Revisioned, content-addressed local avatar filename under `avatars/<uid>/` so replacing
     * an avatar never collides in path-keyed image caches across any UI surface.
     */
    fun avatarFile(rootDir: File, uid: String, revisionEpochMs: Long, contentBytes: ByteArray): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(contentBytes)
        val shortHash = buildString(12) {
            for (i in 0 until 6) {
                val value = digest[i].toInt() and 0xFF
                append("0123456789abcdef"[value ushr 4])
                append("0123456789abcdef"[value and 0x0F])
            }
        }
        return File(avatarDirectoryForAccount(rootDir, uid), "avatar-$revisionEpochMs-$shortHash.jpg")
    }

    fun deleteSupersededAvatars(rootDir: File, uid: String, keepFile: File?) {
        val keepCanonical = keepFile?.let { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }
        val legacy = legacyAvatarFile(rootDir, uid)
        val legacyCanonical = runCatching { legacy.canonicalFile }.getOrDefault(legacy.absoluteFile)
        if (legacy.exists() && legacyCanonical != keepCanonical) {
            runCatching { legacy.delete() }
        }
        val dir = avatarDirectoryForAccount(rootDir, uid)
        if (dir.isDirectory) {
            dir.listFiles()?.forEach { child ->
                val childCanonical = runCatching { child.canonicalFile }.getOrDefault(child.absoluteFile)
                if (childCanonical != keepCanonical) {
                    runCatching { child.deleteRecursively() }
                }
            }
        }
    }

    fun groupIconsDirectory(rootDir: File): File = File(rootDir, GROUP_ICONS_DIR)

    fun pendingInvitesFile(rootDir: File): File = File(rootDir, PENDING_INVITES_FILE)

    fun ensureDirectories(rootDir: File, uid: String? = null) {
        inboxDirectory(rootDir, uid).mkdirs()
        outboxDirectory(rootDir, uid).mkdirs()
        encryptedOutboxDirectory(rootDir, uid).mkdirs()
        avatarsDirectory(rootDir).mkdirs()
        groupIconsDirectory(rootDir).mkdirs()
    }

    /**
     * Exact mirror of Apple's `URL.sortableTimestampUUID(for:)`: `"%017.6f-<UUID>"` so lexicographical
     * descending sort orders newest taps first.
     */
    fun sortableTimestampUuid(
        epochMs: Long = System.currentTimeMillis(),
        uuid: String = UUID.randomUUID().toString().uppercase(Locale.US),
    ): String {
        val seconds = (epochMs.coerceAtLeast(0L)).toDouble() / 1000.0
        return String.format(Locale.US, "%017.6f-%s", seconds, uuid)
    }

    fun nextInboxFile(
        rootDir: File,
        uid: String?,
        mediaType: CaptureMediaType,
        capturedAtEpochMs: Long = System.currentTimeMillis(),
    ): File {
        val dir = inboxDirectory(rootDir, uid)
        dir.mkdirs()
        val ext = when (mediaType) {
            CaptureMediaType.PHOTO -> "jpg"
            CaptureMediaType.VIDEO -> "mp4"
        }
        return File(dir, "${sortableTimestampUuid(capturedAtEpochMs)}.$ext")
    }

    fun cleanUpEncryptedOutbox(rootDir: File, uid: String? = null) {
        val dir = encryptedOutboxDirectory(rootDir, uid)
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            runCatching { file.delete() }
        }
    }

    @Throws(IOException::class)
    fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
            ?: throw IOException("Target file has no parent directory: ${target.path}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create parent directory: ${parent.path}")
        }
        val tmp = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: IOException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }
}

/**
 * Process-scoped singleton registry for `:core:cloud` Jetpack Preferences DataStore instances
 * so multiple repositories sharing a [Context] never open duplicate DataStore handles for the same file.
 */
object FlashpaperCloudDataStore {
    const val DEFAULT_FILE_NAME: String = "flashpaper_cloud_prefs"

    private val instances = ConcurrentHashMap<String, DataStore<Preferences>>()

    fun get(
        context: Context,
        fileName: String = DEFAULT_FILE_NAME,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ): DataStore<Preferences> {
        val appContext = context.applicationContext
        val key = "${appContext.packageName}:$fileName"
        return instances.computeIfAbsent(key) {
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { appContext.preferencesDataStoreFile(fileName) },
            )
        }
    }
}
