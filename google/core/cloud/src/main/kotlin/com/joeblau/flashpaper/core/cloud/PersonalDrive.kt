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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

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
    private val _consentedUid = MutableStateFlow<String?>(null)
    val consentedUid: StateFlow<String?> = _consentedUid.asStateFlow()

    fun isConsentReady(uid: String?): Boolean =
        !uid.isNullOrBlank() && _consentedUid.value == uid

    fun setConsentReady(uid: String?, ready: Boolean) {
        if (!uid.isNullOrBlank() && ready) {
            _consentedUid.value = uid
        } else if (uid == null || _consentedUid.value == uid) {
            _consentedUid.value = null
        }
    }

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

    private fun token(result: AuthorizationResult, uid: String? = null): String {
        if (result.hasResolution()) {
            setConsentReady(uid, false)
            throw CloudSyncError.DriveConsentRequired("Allow Google Drive access to sync your Flashpaper files.")
        }
        if (result.accessToken.isNullOrBlank() ||
            !result.grantedScopes.containsAll(scopes.map { it.scopeUri })
        ) {
            setConsentReady(uid, false)
            throw CloudSyncError.PermissionDenied("Allow Google Drive access to sync your Flashpaper files.")
        }
        if (!uid.isNullOrBlank()) setConsentReady(uid, true)
        return requireNotNull(result.accessToken)
    }

    suspend fun consent(uid: String): PendingIntent? {
        val result = request(uid)
        if (result.hasResolution()) {
            setConsentReady(uid, false)
            return requireNotNull(result.pendingIntent)
        }
        token(result, uid)
        return null
    }

    fun finishConsent(uid: String, data: Intent?) {
        account(uid)
        token(client.getAuthorizationResultFromIntent(data), uid)
    }

    internal val files = PersonalDrive(
        authorization = { uid -> token(request(uid), uid) },
        httpClientProvider = httpClientProvider,
    )
}

internal class DriveFileNotFoundException(message: String) : IOException(message)

internal class DriveFileTooLargeException(message: String) : IOException(message)

@Serializable
private data class DriveFileDto(
    val id: String,
    val name: String,
    val appProperties: Map<String, String?>? = null,
    val createdTime: String? = null,
)

@Serializable
private data class DriveFileListPageDto(
    val files: List<DriveFileDto> = emptyList(),
    val nextPageToken: String? = null,
)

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
    private val driveJson = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val binary = "application/octet-stream".toMediaType()
    private val idPattern = Regex("[A-Za-z0-9_-]{1,200}")
    private val writes = Mutex()

    data class Entry(
        val id: String,
        val name: String,
        val properties: Map<String, String>,
        val createdTimeEpochMs: Long? = null,
    )

    internal data class ListResult(
        val entries: List<Entry>,
        val serverNowEpochMs: Long? = null,
    )

    private data class CallResult(
        val bytes: ByteArray,
        val location: String? = null,
        val serverDateEpochMs: Long? = null,
    )

    private fun safe(value: String) = value.also { require(idPattern.matches(it)) }
    private fun file(id: String) = "drive/v3/files/" + safe(id)

    private fun parseHttpDateEpochMs(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        return runCatching {
            ZonedDateTime.parse(header.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()
    }

    private fun parseIsoTimestampEpochMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return runCatching { Instant.parse(raw.trim()).toEpochMilli() }.getOrNull()
    }

    private fun validateResumableSessionUrl(location: String): HttpUrl {
        val resolved = root.resolve(location)
            ?: throw IOException("Google Drive returned an invalid resumable upload URI.")
        val sameTestOrigin = resolved.scheme == root.scheme &&
            resolved.host.equals(root.host, ignoreCase = true) &&
            resolved.port == root.port
        val allowedGoogleOrigin = resolved.isHttps &&
            resolved.port == 443 &&
            resolved.username.isEmpty() &&
            resolved.password.isEmpty() &&
            (resolved.host.equals("googleapis.com", ignoreCase = true) ||
                resolved.host.lowercase(Locale.ROOT).endsWith(".googleapis.com"))
        if (!sameTestOrigin && !allowedGoogleOrigin) {
            throw IOException("Google Drive resumable upload URI host rejected.")
        }
        return resolved
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response) {
                            response.close()
                        }
                    } else {
                        response.close()
                    }
                }
            })
        }

    private suspend fun executeCall(
        uid: String,
        url: HttpUrl,
        method: String = "GET",
        body: RequestBody? = null,
        headers: Map<String, String> = emptyMap(),
        limit: Long = 2_097_152,
        missingOk: Boolean = false,
    ): CallResult = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + authorization(uid))
            .method(method, body)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val response = executeCancellable(builder.build())
        response.use { res ->
            val serverDate = parseHttpDateEpochMs(res.header("Date"))
            val location = res.header("Location")
            if (res.code == 404 && missingOk) {
                return@use CallResult(ByteArray(0), location = location, serverDateEpochMs = serverDate)
            }
            if (res.code == 404) {
                throw DriveFileNotFoundException("Google Drive file is no longer available.")
            }
            if (!res.isSuccessful) {
                throw IOException(
                    when (res.code) {
                        401 -> "Reconnect Google Drive to continue."
                        403 -> "Google Drive denied access. Check your account permissions and available storage."
                        else -> "Google Drive could not sync this file (HTTP ${res.code})."
                    },
                )
            }
            val stream = res.body?.byteStream()
                ?: return@use CallResult(ByteArray(0), location = location, serverDateEpochMs = serverDate)
            val output = ByteArrayOutputStream(minOf(limit, 64L * 1024L).toInt().coerceAtLeast(1024))
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                coroutineContext.ensureActive()
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
                if (total > limit) throw DriveFileTooLargeException("Drive file exceeds the download limit.")
                output.write(buffer, 0, read)
            }
            CallResult(output.toByteArray(), location = location, serverDateEpochMs = serverDate)
        }
    }

    private suspend fun callWithMeta(
        uid: String,
        path: String,
        method: String = "GET",
        body: RequestBody? = null,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        limit: Long = 2_097_152,
        missingOk: Boolean = false,
    ): CallResult {
        val url = root.newBuilder().addPathSegments(path).apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        return executeCall(
            uid = uid,
            url = url,
            method = method,
            body = body,
            headers = headers,
            limit = limit,
            missingOk = missingOk,
        )
    }

    private suspend fun call(
        uid: String,
        path: String,
        method: String = "GET",
        body: RequestBody? = null,
        query: Map<String, String> = emptyMap(),
        limit: Long = 2_097_152,
        missingOk: Boolean = false,
    ): ByteArray = callWithMeta(
        uid = uid,
        path = path,
        method = method,
        body = body,
        query = query,
        limit = limit,
        missingOk = missingOk,
    ).bytes

    private suspend fun listWithServerTime(uid: String, space: String, condition: String): ListResult {
        val query = mutableMapOf(
            "spaces" to space,
            "q" to "trashed = false and 'me' in owners and $condition",
            "fields" to "nextPageToken,files(id,name,appProperties,createdTime)",
            "pageSize" to "100",
            "orderBy" to "modifiedTime desc",
        )
        val entries = mutableListOf<Entry>()
        var latestServerDate: Long? = null
        while (true) {
            val response = callWithMeta(uid, "drive/v3/files", query = query)
            if (response.serverDateEpochMs != null) {
                latestServerDate = response.serverDateEpochMs
            }
            // Tolerate omitted "files" and JSON null for "nextPageToken"/"appProperties" (F254).
            val page = driveJson.decodeFromString(DriveFileListPageDto.serializer(), response.bytes.decodeToString())
            for (dto in page.files) {
                val props = dto.appProperties.orEmpty()
                    .mapNotNull { (k, v) -> v?.let { k to it } }
                    .toMap()
                entries += Entry(
                    id = safe(dto.id),
                    name = dto.name,
                    properties = props,
                    createdTimeEpochMs = parseIsoTimestampEpochMs(dto.createdTime),
                )
            }
            val nextToken = page.nextPageToken?.takeIf { it.isNotBlank() } ?: break
            query["pageToken"] = nextToken
        }
        return ListResult(entries = entries, serverNowEpochMs = latestServerDate)
    }

    private suspend fun list(uid: String, space: String, condition: String): List<Entry> =
        listWithServerTime(uid, space, condition).entries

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

    /**
     * Streams a Drive file directly to [destinationFile] with a hard byte-count ceiling [limit]
     * and cooperative coroutine cancellation, avoiding full-payload JVM heap copies (F112).
     */
    open suspend fun downloadToFile(uid: String, id: String, limit: Long, destinationFile: File): Long =
        withContext(Dispatchers.IO) {
            val url = root.newBuilder()
                .addPathSegments(file(id))
                .addQueryParameter("alt", "media")
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + authorization(uid))
                .get()
                .build()
            val response = executeCancellable(request)
            response.use { res ->
                if (res.code == 404) {
                    throw DriveFileNotFoundException("Google Drive file is no longer available.")
                }
                if (!res.isSuccessful) {
                    throw IOException(
                        when (res.code) {
                            401 -> "Reconnect Google Drive to continue."
                            403 -> "Google Drive denied access. Check your account permissions and available storage."
                            else -> "Google Drive could not sync this file (HTTP ${res.code})."
                        },
                    )
                }
                val parent = destinationFile.parentFile
                    ?: throw IOException("Destination file has no parent directory.")
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IOException("Unable to create parent directory: ${parent.path}")
                }
                val temp = File(parent, ".${destinationFile.name}.${UUID.randomUUID()}.tmp")
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                try {
                    val stream = res.body?.byteStream()
                    FileOutputStream(temp).use { out ->
                        if (stream != null) {
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = stream.read(buffer)
                                if (read <= 0) break
                                total += read
                                if (total > limit) {
                                    throw DriveFileTooLargeException("Drive file exceeds the download limit.")
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                        out.flush()
                    }
                    try {
                        Files.move(
                            temp.toPath(),
                            destinationFile.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        Files.move(temp.toPath(), destinationFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    total
                } finally {
                    buffer.fill(0)
                    temp.delete()
                }
            }
        }

    open suspend fun delete(uid: String, id: String) {
        call(uid, file(id), "DELETE", missingOk = true)
    }

    open suspend fun remove(uid: String, name: String): Unit = writes.withLock {
        privateEntries(uid, name).forEach { delete(uid, it.id) }
    }

    private suspend fun createResumable(
        uid: String,
        metadata: JsonObject,
        contentLength: Long,
        payloadBody: RequestBody,
    ): String {
        require(contentLength in 0L..MAX_UPLOAD_BYTES) {
            "Drive upload exceeds the $MAX_UPLOAD_BYTES-byte limit."
        }
        val init = callWithMeta(
            uid = uid,
            path = "upload/drive/v3/files",
            method = "POST",
            body = metadata.toString().toRequestBody(jsonType),
            query = mapOf("uploadType" to "resumable", "fields" to "id"),
            headers = mapOf(
                "X-Upload-Content-Type" to binary.toString(),
                "X-Upload-Content-Length" to contentLength.toString(),
            ),
        )
        val sessionLocation = init.location?.takeIf { it.isNotBlank() }
            ?: throw IOException("Google Drive did not return a resumable upload session URI.")
        val uploadUrl = validateResumableSessionUrl(sessionLocation)
        val result = executeCall(
            uid = uid,
            url = uploadUrl,
            method = "PUT",
            body = payloadBody,
            headers = mapOf("Content-Type" to binary.toString()),
        )
        return safe(Json.parseToJsonElement(result.bytes.decodeToString()).jsonObject.getValue("id").jsonPrimitive.content)
    }

    private suspend fun create(uid: String, metadata: JsonObject, bytes: ByteArray): String {
        val length = bytes.size.toLong()
        require(length in 0L..MAX_UPLOAD_BYTES) {
            "Drive upload exceeds the $MAX_UPLOAD_BYTES-byte limit."
        }
        // Google Drive API v3 enforces a 5 MB cap on uploadType=multipart; switch larger payloads to resumable (F087).
        if (length > MULTIPART_UPLOAD_LIMIT_BYTES) {
            return createResumable(
                uid = uid,
                metadata = metadata,
                contentLength = length,
                payloadBody = bytes.toRequestBody(binary),
            )
        }
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(metadata.toString().toRequestBody(jsonType))
            .addPart(bytes.toRequestBody(binary)).build()
        val result = call(uid, "upload/drive/v3/files", "POST", body, mapOf("uploadType" to "multipart", "fields" to "id"))
        return safe(Json.parseToJsonElement(result.decodeToString()).jsonObject.getValue("id").jsonPrimitive.content)
    }

    private suspend fun createFromFile(uid: String, metadata: JsonObject, file: File): String {
        val length = file.length()
        require(file.isFile && length in 1L..MAX_UPLOAD_BYTES) {
            "Drive upload file is missing or exceeds the $MAX_UPLOAD_BYTES-byte limit."
        }
        if (length > MULTIPART_UPLOAD_LIMIT_BYTES) {
            return createResumable(
                uid = uid,
                metadata = metadata,
                contentLength = length,
                payloadBody = file.asRequestBody(binary),
            )
        }
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(metadata.toString().toRequestBody(jsonType))
            .addPart(file.asRequestBody(binary)).build()
        val result = call(uid, "upload/drive/v3/files", "POST", body, mapOf("uploadType" to "multipart", "fields" to "id"))
        return safe(Json.parseToJsonElement(result.decodeToString()).jsonObject.getValue("id").jsonPrimitive.content)
    }

    open suspend fun put(uid: String, name: String, bytes: ByteArray): Unit = writes.withLock {
        val existing = deduplicate(uid, privateEntries(uid, name)).firstOrNull()
        if (existing == null) {
            create(
                uid,
                buildJsonObject {
                    put("name", "$uid-$name")
                    putJsonArray("parents") { add("appDataFolder") }
                },
                bytes,
            )
        } else {
            call(uid, "upload/" + file(existing.id), "PATCH", bytes.toRequestBody(binary), mapOf("uploadType" to "media"))
        }
        Unit
    }

    open suspend fun deliveries(uid: String): List<Entry> =
        list(uid, "drive", "appProperties has { key='sender' and value='${safe(uid)}' }")

    internal open suspend fun deliveriesWithServerTime(uid: String): ListResult =
        listWithServerTime(uid, "drive", "appProperties has { key='sender' and value='${safe(uid)}' }")

    suspend fun <T> withDeliveryLock(block: suspend () -> T): T = writes.withLock { block() }

    suspend fun peerDeliveries(uid: String) =
        list(uid, "drive", "appProperties has { key='app' and value='flashpaper-peer' }")

    internal suspend fun peerDeliveriesWithServerTime(uid: String): ListResult =
        listWithServerTime(uid, "drive", "appProperties has { key='app' and value='flashpaper-peer' }")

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
        require(
            if (linkReader) addresses.isEmpty() && ciphertext.size > 28
            else addresses.isNotEmpty() && addresses.all { it.isNotBlank() && '@' in it },
        )
        val id = create(
            uid,
            buildJsonObject {
                put("name", "Flashpaper encrypted $kind")
                putJsonObject("appProperties") {
                    put("app", "flashpaper-peer")
                    put("sender", uid)
                    put("transfer", transferId)
                    put("kind", kind)
                    put("created", nowMs.toString())
                }
            },
            ciphertext,
        )
        return grantPeerPermissionsOrRollback(uid, id, addresses, ownerEmail, linkReader)
    }

    /** Streaming file-backed peer delivery upload keeping large video ciphertexts off the JVM heap (F112, F087). */
    suspend fun deliverPeerFile(
        uid: String,
        addresses: Set<String>,
        ciphertextFile: File,
        transferId: String,
        kind: String,
        nowMs: Long = System.currentTimeMillis(),
        ownerEmail: String? = null,
        linkReader: Boolean = false,
    ): String {
        require(
            if (linkReader) addresses.isEmpty() && ciphertextFile.isFile && ciphertextFile.length() > 28L
            else addresses.isNotEmpty() && addresses.all { it.isNotBlank() && '@' in it } && ciphertextFile.isFile,
        )
        val id = createFromFile(
            uid,
            buildJsonObject {
                put("name", "Flashpaper encrypted $kind")
                putJsonObject("appProperties") {
                    put("app", "flashpaper-peer")
                    put("sender", uid)
                    put("transfer", transferId)
                    put("kind", kind)
                    put("created", nowMs.toString())
                }
            },
            ciphertextFile,
        )
        return grantPeerPermissionsOrRollback(uid, id, addresses, ownerEmail, linkReader)
    }

    private suspend fun grantPeerPermissionsOrRollback(
        uid: String,
        id: String,
        addresses: Set<String>,
        ownerEmail: String?,
        linkReader: Boolean,
    ): String {
        val normalizedOwner = normalizeDriveEmail(ownerEmail)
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
        val listing = runCatching { peerDeliveriesWithServerTime(uid) }.getOrNull() ?: return
        val effectiveNow = listing.serverNowEpochMs ?: nowMs
        val cutoff = effectiveNow - maxAgeMs
        for (entry in listing.entries) {
            val created = entry.createdTimeEpochMs ?: entry.properties["created"]?.toLongOrNull() ?: continue
            if (created < cutoff) {
                runCatching { delete(uid, entry.id) }
            }
        }
    }

    /** Publish the delivery reference only after every named reader has access. Never use link sharing. */
    suspend fun deliver(
        uid: String,
        addresses: Set<String>,
        ciphertext: ByteArray,
        documentPath: String,
        reconcilePublication: (suspend (String) -> Boolean)? = null,
        publish: suspend (String) -> Unit,
    ) = withDeliveryLock {
        require(addresses.isNotEmpty() && addresses.all { it.isNotBlank() && '@' in it })
        require(CloudSchema.deliveryFolderForDocumentPath(documentPath) != null)
        val id = create(
            uid,
            buildJsonObject {
                put("name", "Flashpaper encrypted message")
                putJsonObject("appProperties") {
                    put("sender", uid)
                    put("folder", documentPath.substringBeforeLast('/'))
                    put("record", documentPath.substringAfterLast('/'))
                    put("created", System.currentTimeMillis().toString())
                }
            },
            ciphertext,
        )
        var publishStarted = false
        try {
            for (address in addresses) {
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

    companion object {
        /** Google Drive API v3 simple/multipart upload cap (5 MB decimal; strictly <= 5 MiB) (F087). */
        internal const val MULTIPART_UPLOAD_LIMIT_BYTES: Long = 5_000_000L

        /** Upper bound matching 64 MiB video payload + 28-byte ChaCha20-Poly1305 overhead (F087). */
        internal const val MAX_UPLOAD_BYTES: Long = 64L * 1024L * 1024L + 28L
    }
}
