package com.joeblau.flashpaper.core.pairing

import android.content.Context
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface PhonePairingState {
    data object Searching : PhonePairingState
    data object Discovering : PhonePairingState
    data class Verify(val code: String) : PhonePairingState
    data object Exchanging : PhonePairingState
    data class Paired(val membership: PhoneMembership?, val failed: Boolean = false) : PhonePairingState
    data class Failed(val reason: String) : PhonePairingState
}

/** No account IDs, group tokens or private keys go on the wire. */
internal object PhonePairingWire {
    const val SERVICE = "com.joeblau.flashpaper.device.v1"
    const val ANDROID = "FP-Android-1"
    const val IOS = "FP-iOS-1"
    fun supports(name: String) = name == IOS || name == ANDROID
    private val hello = "FPD1".encodeToByteArray()
    private val receipt = "FPA1".encodeToByteArray()

    // Match Nearby for iOS (encryption_runner.cc, ToHumanReadableString).
    // Android's authenticationDigits is a different, four-digit rendering of this token.
    fun verificationCode(rawToken: ByteArray?): String? {
        if (rawToken == null || rawToken.size != 32) return null
        return Base64.getUrlEncoder().withoutPadding().encodeToString(rawToken).take(5).uppercase()
    }

    fun identity(key: ByteArray): ByteArray {
        require(key.size == 32 && key.any { it != 0.toByte() })
        return hello + key
    }

    fun readIdentity(data: ByteArray, own: ByteArray): ByteArray? {
        if (data.size != 36 || !data.copyOfRange(0, 4).contentEquals(hello)) return null
        return data.copyOfRange(4, 36).takeIf { key ->
            !key.contentEquals(own) && key.any { it != 0.toByte() }
        }
    }

    fun receipt(key: ByteArray) = receipt + key
}

/** One phone advertises while the other discovers. Play services uses the main thread. */
class PhonePairingSession(
    context: Context,
    private val scope: CoroutineScope,
    private val ownKey: ByteArray,
    private val discover: Boolean,
    private val offer: suspend (ByteArray) -> ByteArray,
    private val receiveOffer: suspend (ByteArray, ByteArray) -> PhoneMembership,
    private val update: (PhonePairingState) -> Unit,
) {
    private val client = Nearby.getConnectionsClient(context.applicationContext)
    private val preferences = context.getSharedPreferences("paired_phones", Context.MODE_PRIVATE)
    private var endpoint: String? = null
    private var requested: String? = null
    private var finished = false
    private var confirmed = false
    private var connected = false
    var peerKey: ByteArray? = null
        private set
    private var receiptReceived = false
    private var invitation: ByteArray? = null
    private var completing = false
    var membership: PhoneMembership? = null
        private set
    private var known: Boolean? = null
    private var newlyPersistedEntry: String? = null
    private var timeout: Job? = null
    private var save: Job? = null

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (finished || id != endpoint || !connected || !confirmed) return
            val bytes = payload.asBytes() ?: return fail()
            if (bytes.size >= 36 && bytes.copyOfRange(0, 36).contentEquals(PhonePairingWire.receipt(ownKey))) {
                if (receiptReceived || (if (discover) bytes.size !in 90..199 else bytes.size != 36)) return fail()
                invitation = bytes.copyOfRange(36, bytes.size)
                receiptReceived = true
                completeIfReady()
                return
            }
            val key = PhonePairingWire.readIdentity(bytes, ownKey) ?: return fail()
            if (peerKey != null) return fail()
            peerKey = key
            save = scope.launch {
                val (alreadyPaired, entry) = withContext(Dispatchers.IO) {
                    val encoder = Base64.getEncoder()
                    val keyEntry = encoder.encodeToString(ownKey) + "." + encoder.encodeToString(key)
                    val exists = preferences.contains(keyEntry)
                    val ok = exists || preferences.edit().putBoolean(keyEntry, true).commit()
                    (if (ok) exists else null) to keyEntry
                }
                if (alreadyPaired == false) newlyPersistedEntry = entry
                if (finished) {
                    rollbackPendingPair()
                    return@launch
                }
                val extra = if (discover) byteArrayOf() else runCatching { offer(key) }.getOrNull() ?: return@launch fail()
                if (finished) {
                    rollbackPendingPair()
                    return@launch
                }
                known = alreadyPaired ?: return@launch fail()
                if (!discover) send(id, PhonePairingWire.receipt(key) + extra)
                completeIfReady()
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            if (!finished && id == endpoint && (update.status == PayloadTransferUpdate.Status.FAILURE ||
                    update.status == PayloadTransferUpdate.Status.CANCELED)) fail()
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            if (finished || endpoint != null || !PhonePairingWire.supports(info.endpointName) ||
                (discover && id != requested) || info.isIncomingConnection == discover) {
                client.rejectConnection(id)
                return
            }
            val code = PhonePairingWire.verificationCode(info.rawAuthenticationToken)
            if (code == null) {
                client.rejectConnection(id)
                return fail()
            }
            endpoint = id
            update(PhonePairingState.Verify(code))
            timeout = scope.launch {
                delay(60_000)
                fail()
            }
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (finished || id != endpoint) return
            if (!confirmed || !result.status.isSuccess) return fail()
            connected = true
            send(id, PhonePairingWire.identity(ownKey))
        }

        override fun onDisconnected(id: String) {
            if (!finished && id == endpoint) fail()
        }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (finished || requested != null || info.serviceId != PhonePairingWire.SERVICE ||
                !PhonePairingWire.supports(info.endpointName)) return
            requested = id
            try {
                client.requestConnection(PhonePairingWire.ANDROID, id, lifecycle).addOnFailureListener { fail() }
            } catch (_: SecurityException) {
                fail()
            }
        }

        override fun onEndpointLost(id: String) = Unit
    }

    fun start() {
        // Keep BLE active through the receipt. Stopping earlier can sever the GATT connection.
        update(if (discover) PhonePairingState.Discovering else PhonePairingState.Searching)
        try {
            if (discover) {
                client.startDiscovery(
                    PhonePairingWire.SERVICE, discovery,
                    DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build(),
                ).addOnFailureListener { fail() }
                return
            }
            client.startAdvertising(
                PhonePairingWire.ANDROID, PhonePairingWire.SERVICE, lifecycle,
                AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build(),
            ).addOnFailureListener { fail() }
        } catch (_: SecurityException) {
            fail()
        }
    }

    fun confirm() {
        val id = endpoint ?: return
        if (finished || confirmed) return
        confirmed = true
        update(PhonePairingState.Exchanging)
        client.acceptConnection(id, payloads).addOnFailureListener { fail() }
    }

    private fun send(id: String, bytes: ByteArray) {
        client.sendPayload(id, Payload.fromBytes(bytes)).addOnFailureListener { fail() }
    }

    private fun completeIfReady() {
        if (known == null) return
        if (!receiptReceived || finished || completing) return
        completing = true
        save = scope.launch {
            if (discover) {
                membership = runCatching { receiveOffer(requireNotNull(invitation), requireNotNull(peerKey)) }
                    .getOrNull() ?: return@launch fail()
            }
            if (finished) return@launch
            // The host can safely dismiss once the invitation is saved on this phone.
            if (discover) send(requireNotNull(endpoint), PhonePairingWire.receipt(requireNotNull(peerKey)))
            newlyPersistedEntry = null
            timeout?.cancel()
            finished = true
            update(PhonePairingState.Paired(membership))
        }
    }

    private fun rollbackPendingPair() {
        val pending = newlyPersistedEntry ?: return
        newlyPersistedEntry = null
        preferences.edit().remove(pending).apply()
    }

    private fun fail() {
        if (finished) return
        rollbackPendingPair()
        stop()
        update(PhonePairingState.Failed("Check Bluetooth and Wi-Fi on both phones and try again."))
    }

    fun stop() {
        finished = true
        rollbackPendingPair()
        timeout?.cancel()
        save?.cancel()
        if (discover) client.stopDiscovery() else client.stopAdvertising()
        if (endpoint == null) requested?.let { client.disconnectFromEndpoint(it) }
        requested = null
        endpoint?.let {
            if (confirmed) client.disconnectFromEndpoint(it) else client.rejectConnection(it)
        }
        endpoint = null
    }
}
