package com.joeblau.flashpaper.core.cloud

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Resolve read-only shares anonymously. Never log the response, which contains owner metadata. */
internal object CloudKitDelivery {
    private val client = OkHttpClient.Builder().followRedirects(false)
        .callTimeout(90, TimeUnit.SECONDS).build()
    private val uuid = "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"
    private val record = Regex("ck1_$uuid")

    private val share = Regex("cks_($uuid)_([A-Za-z0-9_-]{1,87})")

    internal fun lookup(id: String, token: String, development: Boolean): Request {
        val parts = share.matchEntire(id)
        require((parts != null || record.matches(id)) && token.isNotBlank())
        val action = if (parts != null) "resolve" else "lookup"
        val env = if (development) "development" else "production"
        val root = "https://api.apple-cloudkit.com/database/1/iCloud.com.joeblau.flashpaper"
        val url = "$root/$env/public/records/$action".toHttpUrl().newBuilder()
            .addQueryParameter("ckAPIToken", token).build()
        val body = if (parts != null) {
            """{"shortGUIDs":[{"value":"${parts.groupValues[2]}","shouldFetchRootRecord":true}]}"""
        } else {
            """{"records":[{"recordName":"$id"}],"desiredKeys":["payload"]}"""
        }
        return Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())).build()
    }

    internal fun asset(json: String, id: String, size: Long): Request {
        val parts = share.matchEntire(id)
        require(parts != null || record.matches(id))
        val key = if (parts == null) "records" else "results"
        val result = Json.parseToJsonElement(json).jsonObject.getValue(key).jsonArray.single().jsonObject
        if (result["serverErrorCode"]?.jsonPrimitive?.content == "NOT_FOUND") {
            throw DriveFileNotFoundException("Delivery expired")
        }
        val row = if (parts == null) result else result.getValue("rootRecord").jsonObject
        val expectedName = parts?.groupValues?.get(1) ?: id
        require(row["recordName"]?.jsonPrimitive?.content == expectedName && row["recordType"]?.jsonPrimitive?.content == "PhoneDelivery")
        val value = row.getValue("fields").jsonObject.getValue("payload").jsonObject.getValue("value").jsonObject
        require(value.getValue("size").jsonPrimitive.long == size)
        val url = value.getValue("downloadURL").jsonPrimitive.content.replace("\${f}", "payload.bin").toHttpUrl()
        require(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty())
        require(url.host.endsWith(".icloud.com") || url.host.endsWith(".icloud-content.com") || url.host.endsWith(".apple.com"))
        return Request.Builder().url(url).build()
    }

    private fun read(request: Request, limit: Long): ByteArray =
        client.newCall(request).execute().use { response ->
            if (response.code != 200) throw IOException("CloudKit HTTP ${response.code}")
            val source = requireNotNull(response.body).source()
            if (source.request(limit + 1)) throw IOException("Oversized response")
            source.readByteArray()
        }

    suspend fun download(id: String, limit: Long): ByteArray = withContext(Dispatchers.IO) {
        val request = lookup(id, BuildConfig.CLOUDKIT_TOKEN, BuildConfig.DEBUG)
        val json = read(request, 64 * 1024L).decodeToString()
        read(asset(json, id, limit), limit).also { require(it.size.toLong() == limit) }
    }
}
