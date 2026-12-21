package com.joeblau.flashpaper.core.cloud

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal class UnsupportedDeliveryFormatException(
    val prefix: String,
    message: String = "Unsupported peer delivery format: $prefix",
) : IOException(message)

internal class CloudKitEnvironmentMismatchException(
    val expected: String,
    val actual: String,
) : IOException("CloudKit environment mismatch: expected $expected, got $actual.")

internal class CloudKitConfigurationException(message: String) : IOException(message)

/** Resolve read-only shares anonymously. Never log the response, which contains owner metadata. */
internal object CloudKitDelivery {
    enum class Environment(val wireName: String) {
        DEVELOPMENT("development"),
        PRODUCTION("production"),
    }

    sealed interface StorageBackend {
        data class CloudKitShare(
            val recordName: String,
            val guid: String,
            val environment: Environment?,
        ) : StorageBackend

        data class CloudKitPublic(val recordName: String) : StorageBackend
        data class GoogleDrive(val fileId: String) : StorageBackend
        data class Unsupported(val prefix: String) : StorageBackend
    }

    internal const val MAX_DOWNLOAD_BYTES: Long = 64L * 1024L * 1024L + 1024L * 1024L
    internal const val MAX_REDIRECTS: Int = 5
    private const val DEFAULT_CLOUDKIT_ROOT = "https://api.apple-cloudkit.com/database/1/iCloud.com.joeblau.flashpaper"
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    private val defaultClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    private val uuid = "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"
    private val record = Regex("ck1_$uuid")
    private val share = Regex("(ck[sdp])_($uuid)_([A-Za-z0-9_-]{1,87})")
    private val unknownCloudKitPrefix = Regex("^(ck[a-z0-9]{1,8}_).*")
    private val validFileId = Regex("[A-Za-z0-9_-]{1,200}")

    internal fun parseBackend(id: String): StorageBackend {
        require(validFileId.matches(id)) { "Invalid peer delivery identifier." }
        share.matchEntire(id)?.let { match ->
            require(id.length <= 128) { "Invalid CloudKit share identifier." }
            val env = when (match.groupValues[1]) {
                "ckd" -> Environment.DEVELOPMENT
                "ckp" -> Environment.PRODUCTION
                else -> null
            }
            return StorageBackend.CloudKitShare(
                recordName = match.groupValues[2],
                guid = match.groupValues[3],
                environment = env,
            )
        }
        if (record.matches(id)) {
            return StorageBackend.CloudKitPublic(id)
        }
        // Any unrecognized `ck<tag>_` prefix represents a newer/unknown CloudKit backend format;
        // never fall through to Google Drive HTTP 404 and silently discard the delivery (F086).
        unknownCloudKitPrefix.matchEntire(id)?.let { match ->
            return StorageBackend.Unsupported(match.groupValues[1])
        }
        return StorageBackend.GoogleDrive(id)
    }

    internal fun isAllowedAppleAssetHost(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT)
        return lower == "icloud.com" ||
            lower.endsWith(".icloud.com") ||
            lower == "icloud-content.com" ||
            lower.endsWith(".icloud-content.com") ||
            lower == "apple.com" ||
            lower.endsWith(".apple.com")
    }

    internal fun isAllowedAppleAssetUrl(url: HttpUrl): Boolean =
        url.isHttps &&
            url.port == 443 &&
            url.username.isEmpty() &&
            url.password.isEmpty() &&
            isAllowedAppleAssetHost(url.host)

    internal fun validatedRedirectUrl(
        current: HttpUrl,
        location: String,
        redirectCount: Int,
        urlValidator: (HttpUrl) -> Boolean = ::isAllowedAppleAssetUrl,
    ): HttpUrl? {
        if (redirectCount >= MAX_REDIRECTS) return null
        val resolved = current.resolve(location) ?: return null
        return resolved.takeIf(urlValidator)
    }

    internal fun lookup(
        id: String,
        token: String,
        development: Boolean,
        root: String = DEFAULT_CLOUDKIT_ROOT,
    ): Request {
        val backend = parseBackend(id)
        require((backend is StorageBackend.CloudKitShare || backend is StorageBackend.CloudKitPublic) && token.isNotBlank())
        val action = if (backend is StorageBackend.CloudKitShare) "resolve" else "lookup"
        val env = if (development) Environment.DEVELOPMENT.wireName else Environment.PRODUCTION.wireName
        val url = "$root/$env/public/records/$action".toHttpUrl().newBuilder()
            .addQueryParameter("ckAPIToken", token)
            .build()
        val body = when (backend) {
            is StorageBackend.CloudKitShare ->
                """{"shortGUIDs":[{"value":"${backend.guid}","shouldFetchRootRecord":true}]}"""
            is StorageBackend.CloudKitPublic ->
                """{"records":[{"recordName":"${backend.recordName}"}],"desiredKeys":["payload"]}"""
            else -> error("Unsupported backend")
        }
        return Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
    }

    internal fun asset(
        json: String,
        id: String,
        size: Long,
        urlValidator: (HttpUrl) -> Boolean = ::isAllowedAppleAssetUrl,
    ): Request {
        require(size in 1L..MAX_DOWNLOAD_BYTES)
        val backend = parseBackend(id)
        require(backend is StorageBackend.CloudKitShare || backend is StorageBackend.CloudKitPublic)
        val key = if (backend is StorageBackend.CloudKitPublic) "records" else "results"
        val result = Json.parseToJsonElement(json).jsonObject.getValue(key).jsonArray.single().jsonObject
        if (result["serverErrorCode"]?.jsonPrimitive?.content == "NOT_FOUND") {
            throw DriveFileNotFoundException("Delivery expired")
        }
        val row = if (backend is StorageBackend.CloudKitPublic) result else result.getValue("rootRecord").jsonObject
        val expectedName = when (backend) {
            is StorageBackend.CloudKitShare -> backend.recordName
            is StorageBackend.CloudKitPublic -> backend.recordName
            else -> error("Unsupported backend")
        }
        require(
            row["recordName"]?.jsonPrimitive?.content == expectedName &&
                row["recordType"]?.jsonPrimitive?.content == "PhoneDelivery",
        )
        val value = row.getValue("fields").jsonObject.getValue("payload").jsonObject.getValue("value").jsonObject
        require(value.getValue("size").jsonPrimitive.long == size)
        val url = value.getValue("downloadURL").jsonPrimitive.content.replace("\${f}", "payload.bin").toHttpUrl()
        require(urlValidator(url))
        return Request.Builder().url(url).build()
    }

    private suspend fun executeCancellable(
        client: OkHttpClient,
        request: Request,
    ): Response = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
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

    private suspend fun <T> executeWithBoundedRedirects(
        client: OkHttpClient,
        initialRequest: Request,
        allowRedirects: Boolean,
        urlValidator: (HttpUrl) -> Boolean,
        consumeBody: suspend (Response) -> T,
    ): T {
        var currentRequest = initialRequest
        var redirects = 0
        while (true) {
            coroutineContext.ensureActive()
            val response = executeCancellable(client, currentRequest)
            if (allowRedirects && response.code in REDIRECT_CODES) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw IOException("CloudKit redirect missing Location header (HTTP ${response.code})")
                }
                val nextUrl = validatedRedirectUrl(
                    current = currentRequest.url,
                    location = location,
                    redirectCount = redirects,
                    urlValidator = urlValidator,
                ) ?: throw IOException("CloudKit redirect target rejected or exceeded $MAX_REDIRECTS hops")
                redirects += 1
                // Strip any origin-scoped credentials/cookies across redirect hops (F139).
                currentRequest = Request.Builder()
                    .url(nextUrl)
                    .get()
                    .build()
                continue
            }
            return response.use { res ->
                if (res.code != 200) throw IOException("CloudKit HTTP ${res.code}")
                consumeBody(res)
            }
        }
    }

    private suspend fun readBytes(
        client: OkHttpClient,
        request: Request,
        limit: Long,
        allowRedirects: Boolean,
        urlValidator: (HttpUrl) -> Boolean,
    ): ByteArray = executeWithBoundedRedirects(
        client = client,
        initialRequest = request,
        allowRedirects = allowRedirects,
        urlValidator = urlValidator,
    ) { response ->
        val body = requireNotNull(response.body)
        val input = body.byteStream()
        val output = ByteArrayOutputStream(minOf(limit, 64L * 1024L).toInt().coerceAtLeast(1024))
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > limit) throw IOException("Oversized response")
            output.write(buffer, 0, read)
        }
        output.toByteArray()
    }

    private suspend fun readToFile(
        client: OkHttpClient,
        request: Request,
        limit: Long,
        destinationFile: File,
        allowRedirects: Boolean,
        urlValidator: (HttpUrl) -> Boolean,
    ): Long = executeWithBoundedRedirects(
        client = client,
        initialRequest = request,
        allowRedirects = allowRedirects,
        urlValidator = urlValidator,
    ) { response ->
        val parent = destinationFile.parentFile ?: throw IOException("Destination file has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create parent directory: ${parent.path}")
        }
        val temp = File(parent, ".${destinationFile.name}.${UUID.randomUUID()}.tmp")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        try {
            val input = requireNotNull(response.body).byteStream()
            FileOutputStream(temp).use { out ->
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > limit) throw IOException("Oversized response")
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
            if (total != limit) {
                throw IllegalArgumentException("CloudKit asset size mismatch: expected $limit bytes, got $total.")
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

    internal data class ResolvedEnvironment(
        val primaryDevelopment: Boolean,
        val primaryToken: String,
        val fallbackProductionToken: String? = null,
    )

    internal fun resolveEnvironment(
        backend: StorageBackend,
        isDebugBuild: Boolean,
        devToken: String,
        prodToken: String,
    ): ResolvedEnvironment = when (backend) {
        is StorageBackend.Unsupported -> throw UnsupportedDeliveryFormatException(backend.prefix)
        is StorageBackend.GoogleDrive -> throw IllegalArgumentException("Not a CloudKit delivery ID.")
        is StorageBackend.CloudKitShare -> when (backend.environment) {
            Environment.DEVELOPMENT -> {
                if (!isDebugBuild) {
                    throw CloudKitEnvironmentMismatchException(
                        expected = Environment.PRODUCTION.wireName,
                        actual = Environment.DEVELOPMENT.wireName,
                    )
                }
                if (devToken.isBlank()) {
                    throw CloudKitConfigurationException("Missing CLOUDKIT_DEVELOPMENT token.")
                }
                ResolvedEnvironment(primaryDevelopment = true, primaryToken = devToken)
            }
            Environment.PRODUCTION -> {
                if (prodToken.isBlank()) {
                    if (isDebugBuild) {
                        throw CloudKitEnvironmentMismatchException(
                            expected = Environment.DEVELOPMENT.wireName,
                            actual = Environment.PRODUCTION.wireName,
                        )
                    }
                    throw CloudKitConfigurationException("Missing CLOUDKIT_PRODUCTION token.")
                }
                ResolvedEnvironment(primaryDevelopment = false, primaryToken = prodToken)
            }
            null -> {
                val primaryToken = if (isDebugBuild) devToken else prodToken
                if (primaryToken.isBlank()) {
                    if (isDebugBuild && prodToken.isNotBlank()) {
                        ResolvedEnvironment(primaryDevelopment = false, primaryToken = prodToken)
                    } else {
                        throw CloudKitConfigurationException(
                            if (isDebugBuild) "Missing CLOUDKIT_DEVELOPMENT token." else "Missing CLOUDKIT_PRODUCTION token.",
                        )
                    }
                } else {
                    ResolvedEnvironment(
                        primaryDevelopment = isDebugBuild,
                        primaryToken = primaryToken,
                        fallbackProductionToken = if (isDebugBuild && prodToken.isNotBlank()) prodToken else null,
                    )
                }
            }
        }
        is StorageBackend.CloudKitPublic -> {
            val primaryToken = if (isDebugBuild) devToken else prodToken
            if (primaryToken.isBlank()) {
                throw CloudKitConfigurationException(
                    if (isDebugBuild) "Missing CLOUDKIT_DEVELOPMENT token." else "Missing CLOUDKIT_PRODUCTION token.",
                )
            }
            ResolvedEnvironment(primaryDevelopment = isDebugBuild, primaryToken = primaryToken)
        }
    }

    private suspend fun resolveAssetRequest(
        id: String,
        limit: Long,
        client: OkHttpClient,
        root: String,
        isDebugBuild: Boolean,
        devToken: String,
        prodToken: String,
        urlValidator: (HttpUrl) -> Boolean,
    ): Request {
        val backend = parseBackend(id)
        val env = resolveEnvironment(backend, isDebugBuild, devToken, prodToken)
        return try {
            val lookupReq = lookup(id, env.primaryToken, env.primaryDevelopment, root = root)
            val json = readBytes(
                client = client,
                request = lookupReq,
                limit = 64 * 1024L,
                allowRedirects = false,
                urlValidator = urlValidator,
            ).decodeToString()
            asset(json, id, limit, urlValidator = urlValidator)
        } catch (notFound: DriveFileNotFoundException) {
            val fallbackToken = env.fallbackProductionToken ?: throw notFound
            coroutineContext.ensureActive()
            val fallbackReq = lookup(id, fallbackToken, development = false, root = root)
            val json = readBytes(
                client = client,
                request = fallbackReq,
                limit = 64 * 1024L,
                allowRedirects = false,
                urlValidator = urlValidator,
            ).decodeToString()
            asset(json, id, limit, urlValidator = urlValidator)
        }
    }

    suspend fun download(id: String, limit: Long): ByteArray = downloadInternal(
        id = id,
        limit = limit,
        client = defaultClient,
        root = DEFAULT_CLOUDKIT_ROOT,
        isDebugBuild = BuildConfig.DEBUG,
        devToken = BuildConfig.CLOUDKIT_TOKEN,
        prodToken = BuildConfig.CLOUDKIT_PRODUCTION_TOKEN,
        urlValidator = ::isAllowedAppleAssetUrl,
    )

    internal suspend fun downloadInternal(
        id: String,
        limit: Long,
        client: OkHttpClient = defaultClient,
        root: String = DEFAULT_CLOUDKIT_ROOT,
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        devToken: String = BuildConfig.CLOUDKIT_TOKEN,
        prodToken: String = BuildConfig.CLOUDKIT_PRODUCTION_TOKEN,
        urlValidator: (HttpUrl) -> Boolean = ::isAllowedAppleAssetUrl,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(limit in 1L..MAX_DOWNLOAD_BYTES) { "CloudKit download limit exceeds maximum ($MAX_DOWNLOAD_BYTES bytes)." }
        val assetRequest = resolveAssetRequest(
            id = id,
            limit = limit,
            client = client,
            root = root,
            isDebugBuild = isDebugBuild,
            devToken = devToken,
            prodToken = prodToken,
            urlValidator = urlValidator,
        )
        coroutineContext.ensureActive()
        readBytes(
            client = client,
            request = assetRequest,
            limit = limit,
            allowRedirects = true,
            urlValidator = urlValidator,
        ).also { require(it.size.toLong() == limit) }
    }

    suspend fun downloadToFile(
        id: String,
        limit: Long,
        destinationFile: File,
    ): Long = downloadToFileInternal(
        id = id,
        limit = limit,
        destinationFile = destinationFile,
        client = defaultClient,
        root = DEFAULT_CLOUDKIT_ROOT,
        isDebugBuild = BuildConfig.DEBUG,
        devToken = BuildConfig.CLOUDKIT_TOKEN,
        prodToken = BuildConfig.CLOUDKIT_PRODUCTION_TOKEN,
        urlValidator = ::isAllowedAppleAssetUrl,
    )

    internal suspend fun downloadToFileInternal(
        id: String,
        limit: Long,
        destinationFile: File,
        client: OkHttpClient = defaultClient,
        root: String = DEFAULT_CLOUDKIT_ROOT,
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        devToken: String = BuildConfig.CLOUDKIT_TOKEN,
        prodToken: String = BuildConfig.CLOUDKIT_PRODUCTION_TOKEN,
        urlValidator: (HttpUrl) -> Boolean = ::isAllowedAppleAssetUrl,
    ): Long = withContext(Dispatchers.IO) {
        require(limit in 1L..MAX_DOWNLOAD_BYTES) { "CloudKit download limit exceeds maximum ($MAX_DOWNLOAD_BYTES bytes)." }
        val assetRequest = resolveAssetRequest(
            id = id,
            limit = limit,
            client = client,
            root = root,
            isDebugBuild = isDebugBuild,
            devToken = devToken,
            prodToken = prodToken,
            urlValidator = urlValidator,
        )
        coroutineContext.ensureActive()
        readToFile(
            client = client,
            request = assetRequest,
            limit = limit,
            destinationFile = destinationFile,
            allowRedirects = true,
            urlValidator = urlValidator,
        )
    }
}
