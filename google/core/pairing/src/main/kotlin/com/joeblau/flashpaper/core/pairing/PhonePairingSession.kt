package com.joeblau.flashpaper.core.pairing

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.tasks.Task
import com.joeblau.flashpaper.core.model.NearbyPairingOffer
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhonePairingIdentity
import com.joeblau.flashpaper.core.model.ReceivedPairingOffer
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface PhonePairingState {
    data object Searching : PhonePairingState
    data object Discovering : PhonePairingState
    data class Verify(val code: String) : PhonePairingState
    data object Exchanging : PhonePairingState
    data class Paired(
        val membership: PhoneMembership?,
        val failed: Boolean = false,
        val connecting: Boolean = false,
    ) : PhonePairingState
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
        require(PhonePairingIdentity.isValidPublicKey(key))
        return hello + key
    }

    fun readIdentity(data: ByteArray, own: ByteArray): ByteArray? {
        if (data.size != 36 || !data.copyOfRange(0, 4).contentEquals(hello)) return null
        return data.copyOfRange(4, 36).takeIf { key ->
            PhonePairingIdentity.isValidPublicKey(key) && !key.contentEquals(own)
        }
    }

    fun receipt(key: ByteArray) = receipt + key
}

internal data class PhonePairingSend(
    val payloadId: Long,
    val completion: Task<Void>,
)

internal interface PhonePairingOperations {
    fun startDiscovery(callback: EndpointDiscoveryCallback): Task<Void>
    fun startAdvertising(callback: ConnectionLifecycleCallback): Task<Void>
    fun requestConnection(endpointId: String, callback: ConnectionLifecycleCallback): Task<Void>
    fun acceptConnection(endpointId: String, callback: PayloadCallback): Task<Void>
    fun rejectConnection(endpointId: String)
    fun disconnectFromEndpoint(endpointId: String)
    fun stopDiscovery()
    fun stopAdvertising()
    fun sendPayload(endpointId: String, bytes: ByteArray): PhonePairingSend
}

internal interface PhonePairingRecordStore {
    fun contains(entry: String): Boolean
    fun put(entry: String): Boolean
    fun remove(entry: String)
}

private class NearbyPhonePairingOperations(context: Context) : PhonePairingOperations {
    private val client = Nearby.getConnectionsClient(context.applicationContext)

    override fun startDiscovery(callback: EndpointDiscoveryCallback): Task<Void> = client.startDiscovery(
        PhonePairingWire.SERVICE,
        callback,
        DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build(),
    )

    override fun startAdvertising(callback: ConnectionLifecycleCallback): Task<Void> = client.startAdvertising(
        PhonePairingWire.ANDROID,
        PhonePairingWire.SERVICE,
        callback,
        AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build(),
    )

    override fun requestConnection(endpointId: String, callback: ConnectionLifecycleCallback): Task<Void> =
        client.requestConnection(PhonePairingWire.ANDROID, endpointId, callback)

    override fun acceptConnection(endpointId: String, callback: PayloadCallback): Task<Void> =
        client.acceptConnection(endpointId, callback)

    override fun rejectConnection(endpointId: String) {
        client.rejectConnection(endpointId)
    }

    override fun disconnectFromEndpoint(endpointId: String) {
        client.disconnectFromEndpoint(endpointId)
    }

    override fun stopDiscovery() = client.stopDiscovery()
    override fun stopAdvertising() = client.stopAdvertising()

    override fun sendPayload(endpointId: String, bytes: ByteArray): PhonePairingSend {
        val payload = Payload.fromBytes(bytes)
        return PhonePairingSend(payload.id, client.sendPayload(endpointId, payload))
    }
}

private class SharedPreferencesPairingRecords(context: Context) : PhonePairingRecordStore {
    private val preferences = context.getSharedPreferences("paired_phones", Context.MODE_PRIVATE)
    override fun contains(entry: String): Boolean = preferences.getBoolean(entry, false)
    override fun put(entry: String): Boolean = preferences.edit().putBoolean(entry, true).commit()
    override fun remove(entry: String) {
        preferences.edit().remove(entry).commit()
    }
}

interface PhonePairingDevice {
    fun start()
    fun confirm()
    fun stop()
}

fun interface PhonePairingDeviceFactory {
    fun create(
        scope: CoroutineScope,
        ownKey: ByteArray,
        discover: Boolean,
        offer: suspend (ByteArray) -> NearbyPairingOffer,
        receiveOffer: suspend (ByteArray, ByteArray) -> PhoneMembership,
        withdrawOffer: suspend (PhoneMembership) -> Unit,
        update: (PhonePairingState) -> Unit,
    ): PhonePairingDevice
}

/** One phone advertises while the other discovers. Play services uses the main thread. */
class PhonePairingSession internal constructor(
    private val operations: PhonePairingOperations,
    private val records: PhonePairingRecordStore,
    private val scope: CoroutineScope,
    ownKey: ByteArray,
    private val discover: Boolean,
    private val offer: suspend (ByteArray) -> NearbyPairingOffer,
    private val receiveOffer: suspend (ByteArray, ByteArray) -> PhoneMembership,
    private val withdrawOffer: suspend (PhoneMembership) -> Unit,
    private val update: (PhonePairingState) -> Unit,
    private val connectionTimeoutMs: Long = 60_000L,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val receiveNearbyOffer: (suspend (ByteArray, ByteArray) -> ReceivedPairingOffer)? = null,
    private val discardJoinerOffer: suspend (PhoneMembership) -> Unit = {},
) : PhonePairingDevice {
    constructor(
        context: Context,
        scope: CoroutineScope,
        ownKey: ByteArray,
        discover: Boolean,
        offer: suspend (ByteArray) -> NearbyPairingOffer,
        receiveOffer: suspend (ByteArray, ByteArray) -> PhoneMembership,
        withdrawOffer: suspend (PhoneMembership) -> Unit = {},
        receiveNearbyOffer: (suspend (ByteArray, ByteArray) -> ReceivedPairingOffer)? = null,
        discardJoinerOffer: suspend (PhoneMembership) -> Unit = {},
        update: (PhonePairingState) -> Unit,
    ) : this(
        NearbyPhonePairingOperations(context),
        SharedPreferencesPairingRecords(context),
        scope,
        ownKey,
        discover,
        offer,
        receiveOffer,
        withdrawOffer,
        update,
        receiveNearbyOffer = receiveNearbyOffer,
        discardJoinerOffer = discardJoinerOffer,
    )

    private val ownKey = ownKey.copyOf()
    private var endpoint: String? = null
    private var requested: String? = null
    private var started = false
    private var stopped = false
    private var finished = false
    private var confirmed = false
    private var connected = false
    var peerKey: ByteArray? = null
        private set
    private var receiptReceived = false
    private var invitation: ByteArray? = null
    private var completing = false
    private var awaitingFinalReceiptDelivery = false
    var membership: PhoneMembership? = null
        private set
    private var known: Boolean? = null
    private var newlyPersistedEntry: String? = null
    private var pendingHostOffer: PhoneMembership? = null
    private var pendingJoinerOffer: PhoneMembership? = null
    private var timeout: Job? = null
    private val deliveredCallbacks = mutableMapOf<Long, () -> Unit>()
    private val payloadEndpoints = mutableMapOf<Long, String>()

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            onPayload(id, payload.asBytes())
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            when (update.status) {
                PayloadTransferUpdate.Status.SUCCESS -> onPayloadDelivered(update.payloadId)
                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED,
                -> if (!finished && id == endpoint) onPayloadDeliveryFailed(update.payloadId)
                else -> Unit
            }
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            onConnectionInitiated(id, info.endpointName, info.isIncomingConnection, info.rawAuthenticationToken)
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            onConnectionResult(id, result.status.isSuccess)
        }

        override fun onDisconnected(id: String) {
            this@PhonePairingSession.onDisconnected(id)
        }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            onEndpointFound(id, info.serviceId, info.endpointName)
        }

        override fun onEndpointLost(id: String) = Unit
    }

    internal fun onConnectionInitiated(id: String, endpointName: String, isIncoming: Boolean, rawToken: ByteArray?) {
        if (finished || endpoint != null || !PhonePairingWire.supports(endpointName) ||
            (discover && id != requested) || isIncoming == discover
        ) {
            operations.rejectConnection(id)
            return
        }
        val code = PhonePairingWire.verificationCode(rawToken)
        if (code == null) {
            operations.rejectConnection(id)
            return fail(stage = "verificationCode")
        }
        endpoint = id
        update(PhonePairingState.Verify(code))
        beginTimeout()
    }

    internal fun onConnectionResult(id: String, successful: Boolean) {
        if (finished || id != endpoint) return
        if (!confirmed || !successful) return fail(stage = "connectionResult")
        connected = true
        send(id, PhonePairingWire.identity(ownKey))
    }

    internal fun onDisconnected(id: String) {
        if (finished || id != endpoint) return
        // Match iOS PhonePairingSession: the host can finish and close the link as soon as it
        // receives the final receipt, before Play Services reports PayloadTransferUpdate.SUCCESS.
        // Let the payload transfer callback (or timeout) decide the outcome instead.
        if (awaitingFinalReceiptDelivery) return
        fail(stage = "disconnected")
    }

    internal fun onEndpointFound(id: String, serviceId: String, endpointName: String) {
        if (finished || requested != null || serviceId != PhonePairingWire.SERVICE ||
            !PhonePairingWire.supports(endpointName)
        ) return
        requested = id
        beginTimeout()
        try {
            operations.requestConnection(id, lifecycle).addOnFailureListener {
                fail(stage = "requestConnection", cause = it)
            }
        } catch (error: SecurityException) {
            fail(stage = "requestConnection", cause = error)
        }
    }

    internal fun onPayload(id: String, bytes: ByteArray?) {
        if (finished || id != endpoint || !connected || !confirmed) return
        if (bytes == null) return fail(stage = "payloadNull")
        if (bytes.size >= 36 && bytes.copyOfRange(0, 36).contentEquals(PhonePairingWire.receipt(ownKey))) {
            if (receiptReceived || (if (discover) bytes.size !in 90..199 else bytes.size != 36)) {
                return fail(stage = "receiptFormat")
            }
            invitation = bytes.copyOfRange(36, bytes.size)
            receiptReceived = true
            completeIfReady()
            return
        }
        val key = PhonePairingWire.readIdentity(bytes, ownKey) ?: return fail(stage = "peerIdentity")
        if (peerKey != null) return fail(stage = "duplicateIdentity")
        peerKey = key
        scope.launch {
            try {
                exchangeIdentity(id, key)
            } catch (cancelled: CancellationException) {
                // The owner's scope can be cancelled (and stop() can run) while the record write or the
                // offer is in flight; withContext then throws on resume, so undo provisional state here.
                rollbackPendingPair()
                withdrawPendingHostOffer()
                throw cancelled
            }
        }
    }

    private suspend fun exchangeIdentity(id: String, key: ByteArray) {
        val alreadyPaired = withContext(NonCancellable + ioDispatcher) {
            val encoder = Base64.getEncoder()
            val keyEntry = encoder.encodeToString(ownKey) + "." + encoder.encodeToString(key)
            val exists = records.contains(keyEntry)
            val stored = exists || records.put(keyEntry)
            if (stored && !exists) newlyPersistedEntry = keyEntry
            if (stored) exists else null
        }
        if (finished) {
            rollbackPendingPair()
            return
        }
        val extra = if (discover) {
            byteArrayOf()
        } else {
            val offerResult = withContext(NonCancellable) {
                runCatching { offer(key) }.onSuccess { created ->
                    // Track newly created INVITED offers before resuming (even when already paired, F091/F092)
                    // so cancelling or aborting never withdraws a pre-existing legitimate invitation.
                    pendingHostOffer = created.membership.takeIf {
                        created.newlyCreated && it.owned && it.state == PhoneMembership.State.INVITED
                    }
                }
            }
            val nearbyOffer = offerResult.getOrElse { error ->
                return fail(
                    reason = SHARE_FAILURE_REASON,
                    stage = "offer",
                    cause = error,
                )
            }
            if (finished) {
                rollbackPendingPair()
                withdrawPendingHostOffer()
                return
            }
            nearbyOffer.payload
        }
        if (finished) {
            rollbackPendingPair()
            withdrawPendingHostOffer()
            return
        }
        known = alreadyPaired ?: return fail(stage = "persistPair")
        if (!discover) send(id, PhonePairingWire.receipt(key) + extra)
        completeIfReady()
    }

    override fun start() {
        if (started || finished) return
        started = true
        if (!PhonePairingIdentity.isValidPublicKey(ownKey)) {
            finished = true
            update(PhonePairingState.Failed("Unlock your account to load your encryption key, then try again."))
            return
        }
        // Keep BLE active through the receipt. Stopping earlier can sever the GATT connection.
        update(if (discover) PhonePairingState.Discovering else PhonePairingState.Searching)
        beginTimeout()
        try {
            if (discover) {
                operations.startDiscovery(discovery).addOnFailureListener {
                    fail(stage = "startDiscovery", cause = it)
                }
                return
            }
            operations.startAdvertising(lifecycle).addOnFailureListener {
                fail(stage = "startAdvertising", cause = it)
            }
        } catch (error: SecurityException) {
            fail(stage = "startRadio", cause = error)
        }
    }

    override fun confirm() {
        val id = endpoint ?: return
        if (finished || confirmed) return
        confirmed = true
        update(PhonePairingState.Exchanging)
        operations.acceptConnection(id, payloads).addOnFailureListener {
            fail(stage = "acceptConnection", cause = it)
        }
    }

    private fun send(id: String, bytes: ByteArray, onDelivered: (() -> Unit)? = null) {
        val outgoing = try {
            operations.sendPayload(id, bytes)
        } catch (t: Throwable) {
            fail(stage = "sendPayload", cause = t)
            return
        }
        payloadEndpoints[outgoing.payloadId] = id
        if (onDelivered != null) deliveredCallbacks[outgoing.payloadId] = onDelivered
        outgoing.completion.addOnFailureListener {
            payloadEndpoints.remove(outgoing.payloadId)
            deliveredCallbacks.remove(outgoing.payloadId)
            fail(stage = "sendCompletion", cause = it)
        }
    }

    internal fun onPayloadDelivered(payloadId: Long) {
        payloadEndpoints.remove(payloadId)
        val callback = deliveredCallbacks.remove(payloadId) ?: return
        if (!finished) callback()
    }

    internal fun onPayloadDeliveryFailed(payloadId: Long) {
        payloadEndpoints.remove(payloadId) ?: return
        deliveredCallbacks.remove(payloadId)
        fail(stage = "payloadDeliveryFailed")
    }

    private fun completeIfReady() {
        if (known == null || !receiptReceived || finished || completing) return
        completing = true
        if (!discover) {
            finishSuccessfully()
            return
        }
        scope.launch {
            try {
                val offerResult = withContext(NonCancellable) {
                    runCatching {
                        val inv = requireNotNull(invitation)
                        val remote = requireNotNull(peerKey)
                        receiveNearbyOffer?.invoke(inv, remote)
                            ?: ReceivedPairingOffer(receiveOffer(inv, remote), newlyCreated = true)
                    }.onSuccess { received ->
                        // Track newly created joiner INVITED offers before resuming (independent of
                        // newlyPersistedEntry so already-paired retries also roll back cleanly; F090/F091).
                        pendingJoinerOffer = received.membership.takeIf {
                            received.newlyCreated &&
                                !it.owned &&
                                it.state == PhoneMembership.State.INVITED &&
                                !it.viaLink
                        }
                    }
                }
                val receivedOffer = offerResult.getOrElse { error ->
                    return@launch fail(
                        reason = RECEIVE_FAILURE_REASON,
                        stage = "receiveOffer",
                        cause = error,
                    )
                }
                membership = receivedOffer.membership
                if (finished) {
                    rollbackPendingPair()
                    discardPendingJoinerOffer()
                    return@launch
                }
                awaitingFinalReceiptDelivery = true
                send(requireNotNull(endpoint), PhonePairingWire.receipt(requireNotNull(peerKey))) {
                    finishSuccessfully()
                }
            } catch (cancelled: CancellationException) {
                rollbackPendingPair()
                discardPendingJoinerOffer()
                throw cancelled
            }
        }
    }

    private fun finishSuccessfully() {
        if (finished) return
        awaitingFinalReceiptDelivery = false
        pendingHostOffer = null
        pendingJoinerOffer = null
        newlyPersistedEntry = null
        timeout?.cancel()
        finished = true
        update(PhonePairingState.Paired(membership))
    }

    private fun rollbackPendingPair() {
        val pending = newlyPersistedEntry ?: return
        newlyPersistedEntry = null
        records.remove(pending)
    }

    private fun launchRollback(block: suspend () -> Unit) {
        val targetScope = if (scope.isActive) scope else CoroutineScope(SupervisorJob() + ioDispatcher)
        targetScope.launch(NonCancellable) {
            runCatching { block() }
        }
    }

    private fun withdrawPendingHostOffer() {
        val pending = pendingHostOffer ?: return
        pendingHostOffer = null
        launchRollback { withdrawOffer(pending) }
    }

    private fun discardPendingJoinerOffer() {
        val pending = pendingJoinerOffer ?: return
        pendingJoinerOffer = null
        launchRollback { discardJoinerOffer(pending) }
    }

    private fun beginTimeout() {
        timeout?.cancel()
        timeout = scope.launch {
            delay(connectionTimeoutMs)
            fail(stage = "timeout")
        }
    }

    private fun fail(
        reason: String = DEFAULT_FAILURE_REASON,
        stage: String? = null,
        cause: Throwable? = null,
    ) {
        if (finished) return
        runCatching {
            val suffix = stage?.let { " ($it)" }.orEmpty()
            android.util.Log.w("PhonePairingSession", "Pairing failed$suffix", cause)
        }
        stop()
        update(PhonePairingState.Failed(reason))
    }

    override fun stop() {
        finished = true
        awaitingFinalReceiptDelivery = false
        if (stopped) return
        stopped = true
        rollbackPendingPair()
        withdrawPendingHostOffer()
        discardPendingJoinerOffer()
        timeout?.cancel()
        deliveredCallbacks.clear()
        payloadEndpoints.clear()
        if (discover) operations.stopDiscovery() else operations.stopAdvertising()
        if (endpoint == null) requested?.let { operations.disconnectFromEndpoint(it) }
        requested = null
        endpoint?.let {
            if (confirmed) operations.disconnectFromEndpoint(it) else operations.rejectConnection(it)
        }
        endpoint = null
    }

    private companion object {
        const val DEFAULT_FAILURE_REASON = "Check Bluetooth and Wi-Fi on both phones and try again."
        const val SHARE_FAILURE_REASON = "Couldn’t share this group. Check that you own it and try again."
        const val RECEIVE_FAILURE_REASON = "Couldn’t read the invitation. Check both apps are up to date and try again."
    }
}
