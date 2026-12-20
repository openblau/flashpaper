package com.joeblau.flashpaper.core.cloud

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object DriveStartupPolicy {
    const val CONSENT_TIMEOUT_MS = 10_000L

    suspend fun <T> withConsentTimeout(block: suspend () -> T): T = try {
        withTimeout(CONSENT_TIMEOUT_MS) { block() }
    } catch (error: TimeoutCancellationException) {
        throw CloudSyncError.NetworkError("Google Drive setup timed out. Try again.", error)
    }
}

/** Credentials stay in Google Play services. Always bind the grant to the signed-in Google account. */
class DriveAccess(
    private val context: Context,
    httpClientProvider: (() -> OkHttpClient)? = null,
) {
    private val client by lazy { Identity.getAuthorizationClient(context.applicationContext) }
    private val scopes = listOf("drive.appdata", "drive.file").map { Scope("https://www.googleapis.com/auth/$it") }
    private val lock = Mutex()

    private fun account(uid: String): Account {
        val user = FirebaseAuth.getInstance().currentUser
        val email = user?.providerData?.firstOrNull { it.providerId == "google.com" }?.email
        if (user?.uid != uid || email.isNullOrBlank()) throw CloudSyncError.AccountUnavailable()
        return Account(email, "com.google")
    }

    internal fun readerEmail(uid: String) = account(uid).name

    internal fun readerEmailOrNull(uid: String): String? = runCatching { readerEmail(uid) }.getOrNull()

    companion object {
        fun consentMatchesAccount(initiatingUid: String?, currentUid: String?): Boolean =
            !initiatingUid.isNullOrBlank() && initiatingUid == currentUid

        /**
         * Resolves a Drive consent activity result. Returns `null` when the result belongs to an
         * account that is no longer signed in and must be discarded; otherwise whether Drive is ready.
         * [finish] runs only for an approved result from the initiating account.
         */
        fun consentResult(
            initiatingUid: String?,
            currentUid: String?,
            approved: Boolean,
            finish: (uid: String) -> Unit,
        ): Boolean? {
            if (!consentMatchesAccount(initiatingUid, currentUid)) return null
            return approved && runCatching { finish(requireNotNull(initiatingUid)) }.isSuccess
        }
    }

    private suspend fun request(uid: String): AuthorizationResult = lock.withLock {
        val account = account(uid)
        val request = AuthorizationRequest.builder().setAccount(account).setRequestedScopes(scopes).build()
        val result = DriveStartupPolicy.withConsentTimeout { client.authorize(request).await() }
        check(account(uid) == account)
        result
    }

    private fun token(result: AuthorizationResult): String {
        if (result.hasResolution() || result.accessToken.isNullOrBlank() ||
            !result.grantedScopes.containsAll(scopes.map { it.scopeUri })) {
            throw CloudSyncError.PermissionDenied("Allow Google Drive access to sync your Flashpaper files.")
        }
        return requireNotNull(result.accessToken)
    }

    suspend fun consent(uid: String): PendingIntent? {
        val result = request(uid)
        if (result.hasResolution()) return requireNotNull(result.pendingIntent)
        token(result)
        return null
    }

    fun finishConsent(uid: String, data: Intent?) {
        account(uid)
        token(client.getAuthorizationResultFromIntent(data))
    }

    internal val files = PersonalDrive(
        authorization = { token(request(it)) },
        httpClientProvider = httpClientProvider,
    )
}

internal class DriveFileNotFoundException(message: String) : IOException(message)

/** appDataFolder is private to this user and app. Only encrypted delivery files enter My Drive. */
internal open class PersonalDrive(
    private val authorization: suspend (String) -> String,
    private val root: HttpUrl = "https://www.googleapis.com/".toHttpUrl(),
    httpClient: OkHttpClient? = null,
    httpClientProvider: (() -> OkHttpClient)? = null,
) {
    private val http: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        httpClient ?: (httpClientProvider?.invoke() ?: OkHttpClient()).newBuilder()
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val binary = "application/octet-stream".toMediaType()
    private val idPattern = Regex("[A-Za-z0-9_-]{1,200}")
    private val writes = Mutex()
    data class Entry(val id: String, val name: String, val properties: Map<String, String>)

    private fun safe(value: String) = value.also { require(idPattern.matches(it)) }
    private fun file(id: String) = "drive/v3/files/" + safe(id)

    private suspend fun call(
        uid: String, path: String, method: String = "GET", body: RequestBody? = null,
        query: Map<String, String> = emptyMap(), limit: Long = 2_097_152, missingOk: Boolean = false,
    ): ByteArray = withContext(Dispatchers.IO) {
        val url = root.newBuilder().addPathSegments(path).apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + authorization(uid))
            .method(method, body).build()
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use { res ->
                            if (res.code == 404 && missingOk) return@use ByteArray(0)
                            if (res.code == 404) {
                                throw DriveFileNotFoundException("Google Drive file is no longer available.")
                            }
                            if (!res.isSuccessful) {
                                throw IOException(when (res.code) {
                                    401 -> "Reconnect Google Drive to continue."
                                    403 -> "Google Drive denied access. Check your account permissions and available storage."
                                    else -> "Google Drive could not sync this file (HTTP ${res.code})."
                                })
                            }
                            val stream = res.body?.source() ?: return@use ByteArray(0)
                            if (stream.request(limit + 1)) throw IOException("Drive file exceeds the download limit.")
                            stream.readByteArray()
                        }
                        if (cont.isActive) cont.resume(bytes)
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            })
        }
    }

    private suspend fun list(uid: String, space: String, condition: String): List<Entry> {
        val query = mutableMapOf(
            "spaces" to space, "q" to "trashed = false and 'me' in owners and $condition",
            "fields" to "nextPageToken,files(id,name,appProperties)", "pageSize" to "100",
            "orderBy" to "modifiedTime desc",
        )
        val entries = mutableListOf<Entry>()
        while (true) {
            val page = Json.parseToJsonElement(call(uid, "drive/v3/files", query = query).decodeToString()).jsonObject
            for (value in page.getValue("files").jsonArray) {
                val item = value.jsonObject
                entries += Entry(
                    safe(item.getValue("id").jsonPrimitive.content),
                    item.getValue("name").jsonPrimitive.content,
                    item["appProperties"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
                )
            }
            query["pageToken"] = page["nextPageToken"]?.jsonPrimitive?.content ?: break
        }
        return entries
    }

    private suspend fun privateEntries(uid: String, name: String) =
        list(uid, "appDataFolder", "name = '${safe(uid)}-${safe(name)}'")

    private suspend fun deduplicate(uid: String, entries: List<Entry>): List<Entry> {
        val canonical = LinkedHashMap<String, Entry>()
        val duplicates = mutableListOf<Entry>()
        for (entry in entries) {
            if (canonical.putIfAbsent(entry.name, entry) != null) duplicates += entry
        }
        for (duplicate in duplicates) delete(uid, duplicate.id)
        return canonical.values.toList()
    }

    open suspend fun groupIndex(uid: String): List<Entry> = writes.withLock {
        deduplicate(uid, list(uid, "appDataFolder", "name contains '${safe(uid)}-'"))
    }

    open suspend fun read(uid: String, name: String): ByteArray? = writes.withLock {
        deduplicate(uid, privateEntries(uid, name)).firstOrNull()
            ?.let { download(uid, it.id, 2_097_152) }
    }

    open suspend fun download(uid: String, id: String, limit: Long): ByteArray =
        call(uid, file(id), query = mapOf("alt" to "media"), limit = limit)

    open suspend fun delete(uid: String, id: String) {
        call(uid, file(id), "DELETE", missingOk = true)
    }

    open suspend fun remove(uid: String, name: String): Unit = writes.withLock {
        privateEntries(uid, name).forEach { delete(uid, it.id) }
    }

    private suspend fun create(uid: String, metadata: JsonObject, bytes: ByteArray): String {
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(metadata.toString().toRequestBody(jsonType))
            .addPart(bytes.toRequestBody(binary)).build()
        val result = call(uid, "upload/drive/v3/files", "POST", body, mapOf("uploadType" to "multipart", "fields" to "id"))
        return safe(Json.parseToJsonElement(result.decodeToString()).jsonObject.getValue("id").jsonPrimitive.content)
    }

    open suspend fun put(uid: String, name: String, bytes: ByteArray): Unit = writes.withLock {
        val existing = deduplicate(uid, privateEntries(uid, name)).firstOrNull()
        if (existing == null) {
            create(uid, buildJsonObject {
                put("name", "$uid-$name")
                putJsonArray("parents") { add("appDataFolder") }
            }, bytes)
        } else {
            call(uid, "upload/" + file(existing.id), "PATCH", bytes.toRequestBody(binary), mapOf("uploadType" to "media"))
        }
        Unit
    }

    open suspend fun deliveries(uid: String): List<Entry> = list(uid, "drive", "appProperties has { key='sender' and value='${safe(uid)}' }")

    suspend fun <T> withDeliveryLock(block: suspend () -> T): T = writes.withLock { block() }

    suspend fun peerDeliveries(uid: String) =
        list(uid, "drive", "appProperties has { key='app' and value='flashpaper-peer' }")

    /**
     * Uploads one encrypted peer delivery blob to the sender's own Google Drive and grants
     * named access or an unlisted reader link for sealed cross-platform deliveries only.
     */
    suspend fun deliverPeer(
        uid: String,
        addresses: Set<String>,
        ciphertext: ByteArray,
        transferId: String,
        kind: String,
        nowMs: Long = System.currentTimeMillis(),
        ownerEmail: String? = null,
        linkReader: Boolean = false,
    ): String {
        require(if (linkReader) addresses.isEmpty() && ciphertext.size > 28 else addresses.isNotEmpty() && addresses.all { it.isNotBlank() && '@' in it })
        val normalizedOwner = normalizeDriveEmail(ownerEmail)
        val id = create(uid, buildJsonObject {
            put("name", "Flashpaper encrypted $kind")
            putJsonObject("appProperties") {
                put("app", "flashpaper-peer")
                put("sender", uid)
                put("transfer", transferId)
                put("kind", kind)
                put("created", nowMs.toString())
            }
        }, ciphertext)
        try {
            if (linkReader) {
                val grant = buildJsonObject {
                    put("type", "anyone")
                    put("role", "reader")
                    put("allowFileDiscovery", false)
                }
                call(uid, file(id) + "/permissions", "POST", grant.toString().toRequestBody(jsonType))
            }
            for (address in addresses) {
                if (normalizedOwner != null && address.equals(normalizedOwner, ignoreCase = true)) {
                    continue
                }
                val grant = buildJsonObject {
                    put("type", "user")
                    put("role", "reader")
                    put("emailAddress", address)
                }
                call(
                    uid,
                    file(id) + "/permissions",
                    "POST",
                    grant.toString().toRequestBody(jsonType),
                    mapOf("sendNotificationEmail" to "false"),
                )
            }
            return id
        } catch (error: Exception) {
            withContext(NonCancellable) { runCatching { delete(uid, id) } }
            throw error
        }
    }

    suspend fun pruneExpiredPeerDeliveries(
        uid: String,
        maxAgeMs: Long = 86_400_000L,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val cutoff = nowMs - maxAgeMs
        val entries = runCatching { peerDeliveries(uid) }.getOrDefault(emptyList())
        for (entry in entries) {
            val created = entry.properties["created"]?.toLongOrNull() ?: continue
            if (created < cutoff) {
                runCatching { delete(uid, entry.id) }
            }
        }
    }

    /** Publish the delivery reference only after every named reader has access. Never use link sharing. */
    suspend fun deliver(
        uid: String, addresses: Set<String>, ciphertext: ByteArray, documentPath: String,
        reconcilePublication: (suspend (String) -> Boolean)? = null,
        publish: suspend (String) -> Unit,
    ) = withDeliveryLock {
        require(addresses.isNotEmpty() && addresses.all { it.isNotBlank() && '@' in it })
        require(CloudSchema.deliveryFolderForDocumentPath(documentPath) != null)
        val id = create(uid, buildJsonObject {
            put("name", "Flashpaper encrypted message")
            putJsonObject("appProperties") {
                put("sender", uid)
                put("folder", documentPath.substringBeforeLast('/'))
                put("record", documentPath.substringAfterLast('/'))
                put("created", System.currentTimeMillis().toString())
            }
        }, ciphertext)
        var publishStarted = false
        try {
            for (address in addresses) {
                val grant = buildJsonObject {
                    put("type", "user")
                    put("role", "reader")
                    put("emailAddress", address)
                }
                call(uid, file(id) + "/permissions", "POST", grant.toString().toRequestBody(jsonType),
                    mapOf("sendNotificationEmail" to "false"))
            }
            publishStarted = true
            publish("drive:$id")
        } catch (error: Exception) {
            val preserveUpload = if (publishStarted && reconcilePublication != null) {
                runCatching { reconcilePublication("drive:$id") }.getOrDefault(true)
            } else {
                false
            }
            if (!preserveUpload) {
                withContext(NonCancellable) { runCatching { delete(uid, id) } }
            }
            throw error
        }
    }
}
