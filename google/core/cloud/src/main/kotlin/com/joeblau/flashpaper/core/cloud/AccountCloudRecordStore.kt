package com.joeblau.flashpaper.core.cloud

import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import kotlinx.coroutines.tasks.await

/**
 * Firestore records owned by one account that account deletion removes and then re-reads from
 * the server to confirm they are gone. The Firebase implementation is the production path;
 * tests inject an in-memory store so every delete and verification step is exercised.
 */
internal interface AccountCloudRecordStore {
    /** IDs of `users/{uid}/devices/{deviceId}` registrations, read from the server. */
    suspend fun deviceRegistrationIds(uid: String): List<String>

    suspend fun deleteDeviceRegistration(uid: String, deviceId: String)

    /**
     * IDs of public messages the account sent (except shared `movie-` records) or received,
     * read from the server.
     */
    suspend fun publicMessageIds(uid: String): Set<String>

    suspend fun deletePublicMessage(messageId: String)

    suspend fun deleteUserRecord(uid: String)

    /** Whether `users/{uid}` still exists on the server. */
    suspend fun userRecordExists(uid: String): Boolean
}

internal class FirestoreAccountCloudRecordStore : AccountCloudRecordStore {
    private val db: FirebaseFirestore
        get() = FirebaseFirestore.getInstance()

    private fun userRef(uid: String) = db.collection(CloudSchema.COLLECTION_USERS).document(uid)

    private fun devicesRef(uid: String) = userRef(uid).collection(CloudSchema.SUBCOLLECTION_DEVICES)

    override suspend fun deviceRegistrationIds(uid: String): List<String> =
        devicesRef(uid).get(Source.SERVER).await().documents.map { it.id }

    override suspend fun deleteDeviceRegistration(uid: String, deviceId: String) {
        devicesRef(uid).document(deviceId).delete().await()
    }

    override suspend fun publicMessageIds(uid: String): Set<String> {
        val publicMessages = db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES)
        val ids = LinkedHashSet<String>()
        publicMessages.whereEqualTo("creatorUid", uid).get(Source.SERVER).await().documents
            .mapNotNullTo(ids) { doc -> doc.id.takeUnless { it.startsWith("movie-") } }
        publicMessages.whereEqualTo(CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue, uid)
            .get(Source.SERVER).await().documents
            .mapTo(ids) { it.id }
        publicMessages.whereEqualTo("recipientUid", uid).get(Source.SERVER).await().documents
            .mapTo(ids) { it.id }
        return ids
    }

    override suspend fun deletePublicMessage(messageId: String) {
        try {
            db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES).document(messageId).delete().await()
        } catch (error: FirebaseFirestoreException) {
            // If the message was concurrently consumed/deleted, the subsequent server re-read
            // in deleteRemoteAccountRecords confirms it is gone (and still fails if it remains).
            if (error.code != FirebaseFirestoreException.Code.NOT_FOUND &&
                error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                throw error
            }
        }
    }

    override suspend fun deleteUserRecord(uid: String) {
        userRef(uid).delete().await()
    }

    override suspend fun userRecordExists(uid: String): Boolean =
        userRef(uid).get(Source.SERVER).await().exists()
}
