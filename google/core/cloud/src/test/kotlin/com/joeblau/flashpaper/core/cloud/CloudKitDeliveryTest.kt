package com.joeblau.flashpaper.core.cloud

import org.junit.Assert.*
import org.junit.Test

class CloudKitDeliveryTest {
    private val id = "ck1_00000000-1234-1234-1234-123456789abc"

    @Test fun environmentAndIdentity() {
        for (debug in listOf(true, false)) {
            val request = CloudKitDelivery.lookup(id, "fixture", debug)
            val environment = if (debug) "development" else "production"
            assertTrue(request.url.encodedPath.endsWith("/$environment/public/records/lookup"))
            assertNull(request.header("Authorization"))
            assertEquals("fixture", request.url.queryParameter("ckAPIToken"))
        }
        assertTrue(runCatching { CloudKitDelivery.lookup("../bad", "fixture", true) }.isFailure)
    }

    @Test fun validateCloudKitAsset() {
        val json = """{"records":[{"recordName":"$id","recordType":"PhoneDelivery","fields":{"payload":{"value":{"size":30,"downloadURL":"https://p01.icloud-content.com/file"}}}}]}"""
        assertEquals("p01.icloud-content.com", CloudKitDelivery.asset(json, id, 30).url.host)
        assertTrue(runCatching { CloudKitDelivery.asset(json, id, 29) }.isFailure)
        assertTrue(runCatching { CloudKitDelivery.asset(json, id + "x", 30) }.isFailure)
        assertTrue(runCatching { CloudKitDelivery.asset(json.replace("icloud-content.com","example.org"), id, 30) }.isFailure)
    }
}
