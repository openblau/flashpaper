package com.joeblau.flashpaper.core.pairing

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.uwb.RangingParameters
import androidx.core.uwb.RangingResult
import androidx.core.uwb.UwbAddress as AndroidUwbAddress
import androidx.core.uwb.UwbClientSessionScope
import androidx.core.uwb.UwbComplexChannel
import androidx.core.uwb.UwbDevice
import androidx.core.uwb.UwbManager
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Callbacks emitted by an encrypted local proximity transport (Google Nearby Connections).
 */
interface PairingTransportListener {
    fun onFoundHost(peerKey: String, hostName: String?, groupName: String?)
    fun onPeerConnected(peerKey: String)
    fun onPeerDisconnected(peerKey: String)
    fun onDeliveryFailed(peerKey: String)
    fun onReceiveMessage(message: PairingWireMessage, peerKey: String)
    fun onTransportError(message: String)
}

/**
 * Abstraction over local P2P encrypted discovery & message exchange so [ProximityPairingCoordinator]
 * runs on Google Nearby Connections in production and deterministic fakes in JVM unit tests.
 */
interface PairingTransport {
    fun startAdvertising(hostName: String, groupName: String)
    fun startBrowsing(joinerName: String)
    fun send(message: PairingWireMessage, peerKey: String)
    fun stop()
}

/**
 * Google Nearby Connections transport (`Strategy.P2P_POINT_TO_POINT`, serviceId = [Constants.NEARBY_SERVICE_ID]).
 *
 * Uses Nearby Connections' built-in UKEY2 encryption over BLE + Wi-Fi Direct and generates a fresh
 * ephemeral peer ID per instance (mirroring Apple's `TS-<uuid8>` strategy to prevent stale endpoint caches).
 */
class NearbyConnectionsTransport(
    context: Context,
    private val listener: PairingTransportListener,
    private val serviceId: String = Constants.NEARBY_SERVICE_ID,
    private val connectionsClient: ConnectionsClient = Nearby.getConnectionsClient(context.applicationContext),
) : PairingTransport {

    private val ephemeralId: String = "TS-${UUID.randomUUID().toString().replace("-", "").take(8).uppercase()}"
    private val connectedEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val requestedEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val payloadEndpoints = ConcurrentHashMap<Long, String>()

    @Volatile
    private var localEndpointName: String = EndpointMetadataCodec.encode(ephemeralId, null, null)

    @Volatile
    private var isStopped: Boolean = false

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (isStopped || payload.type != Payload.Type.BYTES) return
            val bytes = payload.asBytes() ?: return
            runCatching { PairingWireCodec.decode(bytes) }
                .onSuccess { message -> listener.onReceiveMessage(message, endpointId) }
                .onFailure { error ->
                    Log.w(TAG, "Failed decoding pairing wire message from $endpointId: ${error.localizedMessage}")
                }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            when (update.status) {
                PayloadTransferUpdate.Status.SUCCESS -> payloadEndpoints.remove(update.payloadId)
                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED,
                -> {
                    payloadEndpoints.remove(update.payloadId)
                    if (!isStopped) listener.onDeliveryFailed(endpointId)
                }
                else -> Unit
            }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            if (isStopped) return
            val meta = EndpointMetadataCodec.decode(connectionInfo.endpointName)
            if (!meta.ephemeralId.startsWith("TS-")) {
                runCatching { connectionsClient.rejectConnection(endpointId) }
                return
            }
            // Accept encrypted UKEY2 transport link only for Flashpaper pairing endpoints;
            // group invite URL is strictly withheld until physical UWB proximity (<= 0.35m)
            // is measured locally or the Host explicitly taps "Send Invite Now".
            try {
                connectionsClient.acceptConnection(endpointId, payloadCallback)
                    .addOnFailureListener { error ->
                        requestedEndpoints.remove(endpointId)
                        Log.w(TAG, "Failed accepting Nearby connection from $endpointId: ${error.localizedMessage}")
                    }
            } catch (se: SecurityException) {
                requestedEndpoints.remove(endpointId)
                listener.onTransportError(PERMISSIONS_ERROR_MESSAGE)
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (isStopped) return
            if (result.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                connectedEndpoints.add(endpointId)
                listener.onPeerConnected(endpointId)
            } else {
                requestedEndpoints.remove(endpointId)
                connectedEndpoints.remove(endpointId)
            }
        }

        override fun onDisconnected(endpointId: String) {
            requestedEndpoints.remove(endpointId)
            connectedEndpoints.remove(endpointId)
            if (!isStopped) {
                listener.onPeerDisconnected(endpointId)
            }
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (isStopped) return
            val meta = EndpointMetadataCodec.decode(info.endpointName)
            listener.onFoundHost(endpointId, meta.hostName, meta.groupName)
            if (requestedEndpoints.add(endpointId)) {
                try {
                    connectionsClient.requestConnection(localEndpointName, endpointId, connectionLifecycleCallback)
                        .addOnFailureListener { error ->
                            requestedEndpoints.remove(endpointId)
                            Log.w(TAG, "Failed requesting Nearby connection to $endpointId: ${error.localizedMessage}")
                        }
                } catch (se: SecurityException) {
                    requestedEndpoints.remove(endpointId)
                    listener.onTransportError(PERMISSIONS_ERROR_MESSAGE)
                }
            }
        }

        override fun onEndpointLost(endpointId: String) {
            requestedEndpoints.remove(endpointId)
        }
    }

    override fun startAdvertising(hostName: String, groupName: String) {
        isStopped = false
        stopDiscoveryAndAdvertising()
        // Never broadcast plaintext user display names or group titles over unauthenticated BLE/Wi-Fi Direct.
        localEndpointName = EndpointMetadataCodec.encode(
            ephemeralId = ephemeralId,
            hostName = null,
            groupName = null,
        )
        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT)
            .build()
        try {
            connectionsClient.startAdvertising(
                localEndpointName,
                serviceId,
                connectionLifecycleCallback,
                options,
            ).addOnFailureListener { error ->
                if (!isStopped) {
                    val detail = error.localizedMessage ?: "Unknown error"
                    Log.e(TAG, "Failed starting Nearby pairing advertiser: $detail")
                    listener.onTransportError("Could not advertise nearby pairing: $detail")
                }
            }
        } catch (se: SecurityException) {
            listener.onTransportError(PERMISSIONS_ERROR_MESSAGE)
        }
    }

    override fun startBrowsing(joinerName: String) {
        isStopped = false
        stopDiscoveryAndAdvertising()
        // Never broadcast plaintext joiner display names over unauthenticated BLE/Wi-Fi Direct.
        localEndpointName = EndpointMetadataCodec.encode(
            ephemeralId = ephemeralId,
            hostName = null,
            groupName = null,
        )
        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT)
            .build()
        try {
            connectionsClient.startDiscovery(
                serviceId,
                endpointDiscoveryCallback,
                options,
            ).addOnFailureListener { error ->
                if (!isStopped) {
                    val detail = error.localizedMessage ?: "Unknown error"
                    Log.e(TAG, "Failed starting Nearby pairing discovery: $detail")
                    listener.onTransportError("Could not search for nearby phones: $detail")
                }
            }
        } catch (se: SecurityException) {
            listener.onTransportError(PERMISSIONS_ERROR_MESSAGE)
        }
    }

    override fun send(message: PairingWireMessage, peerKey: String) {
        if (isStopped) return
        if (peerKey !in connectedEndpoints) {
            listener.onDeliveryFailed(peerKey)
            return
        }
        val bytes = try {
            PairingWireCodec.encode(message)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed encoding pairing message for $peerKey: ${t.localizedMessage}")
            listener.onDeliveryFailed(peerKey)
            return
        }
        try {
            val payload = Payload.fromBytes(bytes)
            payloadEndpoints[payload.id] = peerKey
            connectionsClient.sendPayload(peerKey, payload)
                .addOnFailureListener { error ->
                    payloadEndpoints.remove(payload.id)
                    Log.w(TAG, "Failed sending pairing payload to $peerKey: ${error.localizedMessage}")
                    if (!isStopped) listener.onDeliveryFailed(peerKey)
                }
        } catch (t: Throwable) {
            Log.w(TAG, "Exception sending pairing payload to $peerKey: ${t.localizedMessage}")
            if (!isStopped) listener.onDeliveryFailed(peerKey)
        }
    }

    override fun stop() {
        isStopped = true
        stopDiscoveryAndAdvertising()
        runCatching { connectionsClient.stopAllEndpoints() }
        connectedEndpoints.clear()
        requestedEndpoints.clear()
        payloadEndpoints.clear()
    }

    private fun stopDiscoveryAndAdvertising() {
        runCatching { connectionsClient.stopAdvertising() }
        runCatching { connectionsClient.stopDiscovery() }
    }

    companion object {
        private const val TAG = "FlashpaperNearby"
        private const val PERMISSIONS_ERROR_MESSAGE =
            "Bluetooth and Nearby Devices permissions are required for Tap to Pair."
    }
}

/**
 * Local UWB session parameters advertised out-of-band over Nearby Connections.
 */
data class UwbLocalCredentials(
    val addressBytes: ByteArray,
    val channel: Int? = null,
    val preambleIndex: Int? = null,
    val sessionId: Int? = null,
    val sessionKeyInfo: ByteArray? = null,
    val isController: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UwbLocalCredentials) return false
        return addressBytes.contentEquals(other.addressBytes) &&
            channel == other.channel &&
            preambleIndex == other.preambleIndex &&
            sessionId == other.sessionId &&
            ((sessionKeyInfo == null && other.sessionKeyInfo == null) ||
                (sessionKeyInfo != null && other.sessionKeyInfo != null && sessionKeyInfo.contentEquals(other.sessionKeyInfo))) &&
            isController == other.isController
    }

    override fun hashCode(): Int {
        var result = addressBytes.contentHashCode()
        result = 31 * result + (channel ?: 0)
        result = 31 * result + (preambleIndex ?: 0)
        result = 31 * result + (sessionId ?: 0)
        result = 31 * result + (sessionKeyInfo?.contentHashCode() ?: 0)
        result = 31 * result + isController.hashCode()
        return result
    }
}

/**
 * Remote peer's UWB session parameters received out-of-band over Nearby Connections.
 */
data class UwbRemoteCredentials(
    val addressBytes: ByteArray,
    val channel: Int? = null,
    val preambleIndex: Int? = null,
    val sessionId: Int? = null,
    val sessionKeyInfo: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UwbRemoteCredentials) return false
        return addressBytes.contentEquals(other.addressBytes) &&
            channel == other.channel &&
            preambleIndex == other.preambleIndex &&
            sessionId == other.sessionId &&
            ((sessionKeyInfo == null && other.sessionKeyInfo == null) ||
                (sessionKeyInfo != null && other.sessionKeyInfo != null && sessionKeyInfo.contentEquals(other.sessionKeyInfo)))
    }

    override fun hashCode(): Int {
        var result = addressBytes.contentHashCode()
        result = 31 * result + (channel ?: 0)
        result = 31 * result + (preambleIndex ?: 0)
        result = 31 * result + (sessionId ?: 0)
        result = 31 * result + (sessionKeyInfo?.contentHashCode() ?: 0)
        return result
    }
}

internal fun validateUwbRangingCredentials(
    local: UwbLocalCredentials,
    remote: UwbRemoteCredentials,
): String? {
    if (local.addressBytes.size !in setOf(2, 8) || remote.addressBytes.size !in setOf(2, 8)) {
        return "UWB addresses must contain 2 or 8 bytes"
    }
    if (local.addressBytes.contentEquals(remote.addressBytes)) return "UWB peer address matches the local address"
    val channel = if (local.isController) local.channel else remote.channel
    val preambleIndex = if (local.isController) local.preambleIndex else remote.preambleIndex
    val sessionId = if (local.isController) local.sessionId else remote.sessionId
    val sessionKeyInfo = if (local.isController) local.sessionKeyInfo else remote.sessionKeyInfo
    if (channel == null || channel <= 0 || preambleIndex == null || preambleIndex <= 0 || sessionId == null || sessionId == 0) {
        return "Incomplete UWB complex channel or session ID"
    }
    if (sessionKeyInfo?.size != 8) return "UWB session key must contain 8 bytes"
    return null
}

/**
 * Distance and lifecycle events emitted by an active UWB ranging session.
 */
sealed interface UwbRangingEvent {
    data class Distance(val meters: Float) : UwbRangingEvent
    data object PeerDisconnected : UwbRangingEvent
    data class Unavailable(val reason: String) : UwbRangingEvent
}

interface UwbRangingSessionHandle {
    val localCredentials: UwbLocalCredentials
    fun startRanging(remote: UwbRemoteCredentials): Flow<UwbRangingEvent>
    fun close()
}

interface UwbRangingEngine {
    fun isHardwareSupported(): Boolean
    suspend fun openSession(isController: Boolean): UwbRangingSessionHandle?
}

/**
 * Production Android Jetpack Core UWB (`androidx.core.uwb`) ranging engine.
 * Gracefully returns `null` when the device lacks UWB hardware, UWB is disabled in settings,
 * or `UWB_RANGING` permission has not been granted.
 */
class AndroidUwbRangingEngine(
    private val context: Context,
) : UwbRangingEngine {

    private val secureRandom = SecureRandom()

    override fun isHardwareSupported(): Boolean {
        val featureName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            PackageManager.FEATURE_UWB
        } else {
            FEATURE_UWB_COMPAT
        }
        return runCatching { context.packageManager.hasSystemFeature(featureName) }.getOrDefault(false)
    }

    override suspend fun openSession(isController: Boolean): UwbRangingSessionHandle? {
        if (!isHardwareSupported()) return null
        val manager = runCatching { UwbManager.createInstance(context.applicationContext) }.getOrNull()
            ?: return null

        return if (isController) {
            val controllerScope = try {
                manager.controllerSessionScope()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.i(TAG, "UWB controller session unavailable, falling back to non-UWB pairing: ${t.localizedMessage}")
                return null
            }

            val sessionId = generateSessionId()
            val sessionKeyInfo = ByteArray(STATIC_STS_KEY_LENGTH).also { secureRandom.nextBytes(it) }
            val complexChannel = controllerScope.uwbComplexChannel
            val credentials = UwbLocalCredentials(
                addressBytes = controllerScope.localAddress.address,
                channel = complexChannel.channel,
                preambleIndex = complexChannel.preambleIndex,
                sessionId = sessionId,
                sessionKeyInfo = sessionKeyInfo,
                isController = true,
            )
            AndroidUwbSessionHandle(
                sessionScope = controllerScope,
                localCredentials = credentials,
            )
        } else {
            val controleeScope = try {
                manager.controleeSessionScope()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.i(TAG, "UWB controlee session unavailable, falling back to non-UWB pairing: ${t.localizedMessage}")
                return null
            }

            val credentials = UwbLocalCredentials(
                addressBytes = controleeScope.localAddress.address,
                isController = false,
            )
            AndroidUwbSessionHandle(
                sessionScope = controleeScope,
                localCredentials = credentials,
            )
        }
    }

    private fun generateSessionId(): Int {
        var id = secureRandom.nextInt()
        if (id == 0) id = 1
        return id
    }

    private class AndroidUwbSessionHandle(
        private val sessionScope: UwbClientSessionScope,
        override val localCredentials: UwbLocalCredentials,
    ) : UwbRangingSessionHandle {

        override fun startRanging(remote: UwbRemoteCredentials): Flow<UwbRangingEvent> {
            validateUwbRangingCredentials(localCredentials, remote)?.let { reason ->
                return flowOf(UwbRangingEvent.Unavailable(reason))
            }

            val channel = requireNotNull(if (localCredentials.isController) localCredentials.channel else remote.channel)
            val preambleIndex = requireNotNull(if (localCredentials.isController) localCredentials.preambleIndex else remote.preambleIndex)
            val sessionId = requireNotNull(if (localCredentials.isController) localCredentials.sessionId else remote.sessionId)
            val sessionKeyInfo = if (localCredentials.isController) localCredentials.sessionKeyInfo else remote.sessionKeyInfo

            val parameters = RangingParameters(
                uwbConfigType = RangingParameters.CONFIG_UNICAST_DS_TWR,
                sessionId = sessionId,
                subSessionId = 0,
                sessionKeyInfo = sessionKeyInfo,
                subSessionKeyInfo = null,
                complexChannel = UwbComplexChannel(channel = channel, preambleIndex = preambleIndex),
                peerDevices = listOf(UwbDevice(AndroidUwbAddress(remote.addressBytes))),
                updateRateType = RangingParameters.RANGING_UPDATE_RATE_FREQUENT,
            )

            return sessionScope.prepareSession(parameters)
                .mapNotNull { result ->
                    when (result) {
                        is RangingResult.RangingResultPosition -> {
                            val meters = result.position.distance?.value
                            if (meters != null) UwbRangingEvent.Distance(meters) else null
                        }
                        is RangingResult.RangingResultPeerDisconnected -> UwbRangingEvent.PeerDisconnected
                        else -> null
                    }
                }
                .catch { throwable ->
                    if (throwable is CancellationException) throw throwable
                    Log.i(TAG, "UWB ranging invalidated, degrading to manual fallback: ${throwable.localizedMessage}")
                    emit(UwbRangingEvent.Unavailable(throwable.localizedMessage ?: "UWB session invalidated"))
                }
        }

        override fun close() = Unit
    }

    companion object {
        private const val TAG = "FlashpaperUwb"
        private const val FEATURE_UWB_COMPAT = "android.hardware.uwb"
        private const val STATIC_STS_KEY_LENGTH = 8
    }
}

/**
 * Full-featured Tap-to-Pair coordinator mirroring Apple's `ProximityPairingCoordinator`.
 *
 * Orchestrates:
 * - Encrypted local discovery & wire exchange via Google Nearby Connections (`Strategy.P2P_POINT_TO_POINT`)
 * - Centimeter-accurate distance ranging via Jetpack Core UWB (`androidx.core.uwb`) with graceful non-UWB fallback
 * - Deterministic [ProximityTapDetector] state machine emitting [PairingUiSnapshot] with radar bloom & multi-zone haptics
 * - Cloud group invite preparation, E2EE key bootstrapping, and post-join groups/friends/inbox sync
 * - Simultaneous NFC HCE publishing (Host) and unified NFC/QR invite acceptance (Joiner)
 */
class ProximityPairingCoordinator(
    private val pairingCloudRepository: PairingCloudRepository,
    private val transportFactory: (PairingTransportListener) -> PairingTransport,
    private val uwbEngine: UwbRangingEngine,
    private val haptics: HapticsEngine? = null,
    private val pkiRepository: PkiRepository? = null,
    private val groupRepository: GroupRepository? = null,
    private val userRepository: UserRepository? = null,
    private val messageRepository: MessageRepository? = null,
    private val localDisplayNameProvider: () -> String = {
        userRepository?.currentUser?.value?.displayName?.trim()?.ifEmpty { null } ?: DEFAULT_DISPLAY_NAME
    },
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val elapsedMs: () -> Long = { monotonicElapsedMs() },
    private val epochMs: () -> Long = { System.currentTimeMillis() },
) {

    /**
     * Production Android constructor wiring [NearbyConnectionsTransport] and [AndroidUwbRangingEngine].
     */
    constructor(
        context: Context,
        pairingCloudRepository: PairingCloudRepository,
        haptics: HapticsEngine? = null,
        pkiRepository: PkiRepository? = null,
        groupRepository: GroupRepository? = null,
        userRepository: UserRepository? = null,
        messageRepository: MessageRepository? = null,
        localDisplayNameProvider: () -> String = {
            userRepository?.currentUser?.value?.displayName?.trim()?.ifEmpty { null } ?: DEFAULT_DISPLAY_NAME
        },
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(
        pairingCloudRepository = pairingCloudRepository,
        transportFactory = { listener ->
            NearbyConnectionsTransport(
                context = context.applicationContext,
                listener = listener,
                serviceId = Constants.NEARBY_SERVICE_ID,
            )
        },
        uwbEngine = AndroidUwbRangingEngine(context.applicationContext),
        haptics = haptics,
        pkiRepository = pkiRepository,
        groupRepository = groupRepository,
        userRepository = userRepository,
        messageRepository = messageRepository,
        localDisplayNameProvider = localDisplayNameProvider,
        dispatcher = dispatcher,
        elapsedMs = { monotonicElapsedMs() },
        epochMs = { System.currentTimeMillis() },
    )

    private val coordinatorScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val stateMutex = Mutex()
    private val resourceLock = Any()
    private val isClosed = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _uiState = MutableStateFlow(PairingUiSnapshot())
    val uiState: StateFlow<PairingUiSnapshot> = _uiState.asStateFlow()

    private val _pairedMembers = MutableStateFlow<List<PairedMemberEvent>>(emptyList())
    val pairedMembers: StateFlow<List<PairedMemberEvent>> = _pairedMembers.asStateFlow()

    val isUwbSupported: Boolean
        get() = uwbEngine.isHardwareSupported()

    private var sessionGeneration: Long = 0L
    private var mode: PairingMode = PairingMode.JOIN
    private var activeGroupId: String? = null
    private var activeGroupName: String? = null
    private var activeShareUrl: String? = null

    private var transport: PairingTransport? = null
    private var prepareJob: Job? = null
    private var acceptJob: Job? = null

    // Per-peer UWB, detector, and display state (supports hosting multiple friends sequentially in one session).
    private val uwbHandlesByPeer = mutableMapOf<String, UwbRangingSessionHandle>()
    private val uwbSetupJobsByPeer = mutableMapOf<String, Job>()
    private val uwbRangingJobsByPeer = mutableMapOf<String, Job>()
    private val pendingRemoteUwbByPeer = mutableMapOf<String, UwbRemoteCredentials>()
    private val detectorsByPeer = mutableMapOf<String, ProximityTapDetector>()
    private val peerNames = mutableMapOf<String, String>()
    private val peerGroups = mutableMapOf<String, String>()
    private val peerUwbAvailable = mutableMapOf<String, Boolean>()
    private val peerDistances = mutableMapOf<String, Float>()
    private val peerDistanceTimestamps = mutableMapOf<String, Long>()
    private val peerCloseness = mutableMapOf<String, Float>()
    private val peerZones = mutableMapOf<String, PairingZone>()
    private val peerSessionIds = mutableMapOf<String, Long>()
    private var nextPeerSessionId = 0L
    private val sentInvitePeers = mutableSetOf<String>()
    private val acknowledgedInvitePeers = mutableSetOf<String>()
    private var acceptanceInFlightKey: String? = null
    private val completedAcceptanceKeys = mutableSetOf<String>()
    private var externalInviteUrl: String? = null
    private var primaryConnectedPeerKey: String? = null

    private val resolvedLocalDisplayName: String
        get() = localDisplayNameProvider().trim().ifEmpty { DEFAULT_DISPLAY_NAME }

    val currentConnectedPeerKey: String?
        get() = primaryConnectedPeerKey

    /**
     * Starts Share Group (Host) mode:
     * 1. Bootstraps local E2EE keys if needed.
     * 2. Generates/ensures the read-write cloud invite URL for [group].
     * 3. Publishes the active invite to [FlashpaperNfcHceRegistry] for non-UWB NFC tap fallback.
     * 4. Begins Nearby Connections advertising (`Strategy.P2P_POINT_TO_POINT`).
     */
    fun startHosting(group: FlashGroup, advertiseNearby: Boolean = true) {
        if (isClosed.get()) return
        coordinatorScope.launch {
            val job = stateMutex.withLock {
                if (isClosed.get()) return@withLock null
                resetSessionLocked(keepMode = PairingMode.SHARE)
                val gen = sessionGeneration
                val groupName = group.name.trim().ifEmpty { DEFAULT_GROUP_NAME }
                activeGroupId = group.id
                activeGroupName = groupName
                _uiState.value = PairingUiSnapshot(
                    mode = PairingMode.SHARE,
                    state = PairingState.PREPARING_SHARE,
                    groupName = groupName,
                    uwbAvailable = uwbEngine.isHardwareSupported(),
                    pairedMembers = _pairedMembers.value,
                )

                val hostName = resolvedLocalDisplayName
                coordinatorScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        pkiRepository?.ensureKeysBootstrapped()
                        val inviteUrl = pairingCloudRepository.generateInviteUrl(group.id).getOrThrow()
                        if (!PairingQrCodec.isValidInviteUrl(inviteUrl)) {
                            error("Server returned an invalid Flashpaper invite URL.")
                        }

                        stateMutex.withLock {
                            if (isClosed.get() || gen != sessionGeneration) return@withLock
                            val resolvedGroupName = activeGroupName ?: DEFAULT_GROUP_NAME
                            activeShareUrl = inviteUrl

                            val published = synchronized(resourceLock) {
                                if (isClosed.get() || gen != sessionGeneration) return@synchronized false
                                FlashpaperNfcHceRegistry.publishActiveOffer(
                                    inviteUrl = inviteUrl,
                                    groupName = resolvedGroupName,
                                    hostName = hostName,
                                    onServed = {
                                        haptics?.play(HapticCue.PAIRING_PROXIMITY_PULSE)
                                    },
                                )

                                // QR and NFC can still share a prepared invite without radio access.
                                if (advertiseNearby) {
                                    val newTransport = createTransportLocked(gen)
                                    transport = newTransport
                                    newTransport.startAdvertising(hostName = hostName, groupName = resolvedGroupName)
                                }
                                true
                            }
                            if (!published) return@withLock

                            _uiState.value = PairingUiSnapshot(
                                mode = PairingMode.SHARE,
                                state = PairingState.SEARCHING,
                                zone = PairingZone.FAR,
                                proximityBloom = 0f,
                                groupName = resolvedGroupName,
                                uwbAvailable = uwbEngine.isHardwareSupported(),
                                shareUrl = inviteUrl,
                                pairedMembers = _pairedMembers.value,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        stateMutex.withLock {
                            if (isClosed.get() || gen != sessionGeneration) return@withLock
                            haptics?.play(HapticCue.ERROR)
                            _uiState.value = PairingUiSnapshot(
                                mode = PairingMode.SHARE,
                                state = PairingState.FAILED,
                                groupName = activeGroupName,
                                errorMessage = t.localizedMessage ?: "Failed to prepare group invite link.",
                                pairedMembers = _pairedMembers.value,
                            )
                        }
                    }
                }.also { prepareJob = it }
            }
            job?.start()
        }
    }

    /**
     * Starts Join Group mode: discovers nearby advertising Host phones via Nearby Connections.
     */
    fun startJoining() {
        if (isClosed.get()) return
        coordinatorScope.launch {
            stateMutex.withLock {
                if (isClosed.get()) return@withLock
                resetSessionLocked(keepMode = PairingMode.JOIN)
                val gen = sessionGeneration
                val started = synchronized(resourceLock) {
                    if (isClosed.get() || gen != sessionGeneration) return@synchronized false
                    val newTransport = createTransportLocked(gen)
                    transport = newTransport
                    newTransport.startBrowsing(joinerName = resolvedLocalDisplayName)
                    true
                }
                if (!started) return@withLock

                _uiState.value = PairingUiSnapshot(
                    mode = PairingMode.JOIN,
                    state = PairingState.SEARCHING,
                    zone = PairingZone.FAR,
                    proximityBloom = 0f,
                    uwbAvailable = uwbEngine.isHardwareSupported(),
                    pairedMembers = _pairedMembers.value,
                )
            }
        }
    }

    /**
     * Manual fallback when UWB is unavailable/denied or the Host taps "Send Invite Now".
     * Exact 1:1 parity with Apple's `sendInviteManually(to:)`.
     */
    fun sendInviteManually(peerKey: String? = null) {
        if (isClosed.get()) return
        coordinatorScope.launch {
            stateMutex.withLock {
                if (isClosed.get() || mode != PairingMode.SHARE) return@withLock
                val targetKey = peerKey ?: primaryConnectedPeerKey ?: return@withLock
                deliverInviteLocked(targetKey)
            }
        }
    }

    /**
     * Feeds a distance sample (in meters) into the peer's [ProximityTapDetector].
     * Used by UWB callbacks and also supports RSSI/non-UWB proximity estimation or manual QA triggers.
     */
    fun submitProximitySample(distanceMeters: Float, peerKey: String? = null) {
        if (isClosed.get()) return
        coordinatorScope.launch {
            stateMutex.withLock {
                if (isClosed.get()) return@withLock
                val targetKey = peerKey ?: primaryConnectedPeerKey ?: return@withLock
                processDistanceSampleLocked(targetKey, distanceMeters)
            }
        }
    }

    /**
     * Unified acceptance entry point for NFC HCE tap-to-pair and QR code fallbacks.
     * Routes directly through the exact same cloud acceptance pipeline, UI states, and haptics as UWB tap.
     */
    fun acceptExternalInvite(
        inviteUrl: String,
        groupNameHint: String? = null,
        hostNameHint: String? = null,
    ) {
        if (isClosed.get()) return
        val normalizedUrl = PairingQrCodec.parseScannedPayload(inviteUrl)
        if (normalizedUrl == null) {
            coordinatorScope.launch {
                stateMutex.withLock {
                    haptics?.play(HapticCue.ERROR)
                    _uiState.value = _uiState.value.copy(
                        state = PairingState.FAILED,
                        zone = PairingZone.FAR,
                        proximityBloom = 0f,
                        errorMessage = "Invalid Flashpaper group invite link.",
                    )
                }
            }
            return
        }

        coordinatorScope.launch {
            val job = stateMutex.withLock {
                if (isClosed.get()) return@withLock null
                if (mode == PairingMode.JOIN && externalInviteUrl == normalizedUrl &&
                    _uiState.value.state in setOf(PairingState.EXCHANGING, PairingState.JOINED)
                ) {
                    return@withLock null
                }
                resetSessionLocked(keepMode = PairingMode.JOIN)
                prepareAcceptIncomingInviteLocked(
                    expectedGen = sessionGeneration,
                    inviteUrl = normalizedUrl,
                    groupName = groupNameHint?.trim()?.ifEmpty { null } ?: DEFAULT_GROUP_NAME,
                    hostName = hostNameHint?.trim()?.ifEmpty { null } ?: DEFAULT_FRIEND_NAME,
                    fromPeerKey = null,
                )
            }
            job?.start()
        }
    }

    /**
     * Convenience entry point accepting an [NfcInvitePayload] read via [NfcPairingReader].
     */
    fun acceptNfcPayload(payload: NfcInvitePayload) {
        acceptExternalInvite(
            inviteUrl = payload.inviteUrl,
            groupNameHint = payload.groupName,
            hostNameHint = payload.hostName,
        )
    }

    /**
     * Gracefully notifies any connected peer with [PairingWireMessage.Cancel], plays [HapticCue.CANCEL],
     * and stops the active session.
     */
    fun cancelActiveSession(reason: String? = null) {
        if (isClosed.get()) return
        coordinatorScope.launch {
            stateMutex.withLock {
                if (isClosed.get()) return@withLock
                primaryConnectedPeerKey?.let { peerKey ->
                    transport?.send(PairingWireMessage.Cancel(reason), peerKey)
                }
                haptics?.play(HapticCue.CANCEL)
                resetSessionLocked(keepMode = mode)
                _uiState.value = PairingUiSnapshot(
                    mode = mode,
                    state = PairingState.IDLE,
                    uwbAvailable = uwbEngine.isHardwareSupported(),
                    pairedMembers = _pairedMembers.value,
                )
            }
        }
    }

    /**
     * Stops discovery, advertising, UWB ranging, and NFC HCE publishing, returning to [PairingState.IDLE].
     */
    fun stop() {
        coordinatorScope.launch { stopAndAwait() }
    }

    // The Nearby client is shared by the app. Finish teardown before changing services.
    suspend fun stopAndAwait() {
        stateMutex.withLock {
            resetSessionLocked(keepMode = mode)
            _uiState.value = PairingUiSnapshot(
                mode = mode,
                state = PairingState.IDLE,
                uwbAvailable = uwbEngine.isHardwareSupported(),
                pairedMembers = _pairedMembers.value,
            )
        }
    }

    /**
     * Permanently tears down the coordinator and cancels its coroutine scope (call from ViewModel `onCleared`).
     */
    fun close() {
        isClosed.set(true)
        coordinatorScope.cancel()
        synchronized(resourceLock) {
            sessionGeneration += 1L
            prepareJob?.cancel()
            prepareJob = null
            acceptJob?.cancel()
            acceptJob = null
            FlashpaperNfcHceRegistry.clearActiveOffer()
            transport?.stop()
            transport = null
            uwbSetupJobsByPeer.values.forEach { it.cancel() }
            uwbSetupJobsByPeer.clear()
            uwbRangingJobsByPeer.values.forEach { it.cancel() }
            uwbRangingJobsByPeer.clear()
            uwbHandlesByPeer.values.forEach { runCatching { it.close() } }
            uwbHandlesByPeer.clear()
        }
    }

    // MARK: - Internal Transport & UWB Orchestration

    private fun resetSessionLocked(keepMode: PairingMode) {
        synchronized(resourceLock) {
            sessionGeneration += 1L
            mode = keepMode

            prepareJob?.cancel()
            prepareJob = null
            acceptJob?.cancel()
            acceptJob = null

            transport?.stop()
            transport = null
            FlashpaperNfcHceRegistry.clearActiveOffer()

            uwbSetupJobsByPeer.values.forEach { it.cancel() }
            uwbSetupJobsByPeer.clear()
            uwbRangingJobsByPeer.values.forEach { it.cancel() }
            uwbRangingJobsByPeer.clear()
            uwbHandlesByPeer.values.forEach { runCatching { it.close() } }
            uwbHandlesByPeer.clear()
        }
        pendingRemoteUwbByPeer.clear()

        detectorsByPeer.clear()
        peerNames.clear()
        peerGroups.clear()
        peerUwbAvailable.clear()
        peerDistances.clear()
        peerDistanceTimestamps.clear()
        peerCloseness.clear()
        peerZones.clear()
        peerSessionIds.clear()
        sentInvitePeers.clear()
        acknowledgedInvitePeers.clear()
        acceptanceInFlightKey = null
        completedAcceptanceKeys.clear()
        externalInviteUrl = null
        _pairedMembers.value = emptyList()

        primaryConnectedPeerKey = null
        activeGroupId = null
        activeGroupName = null
        activeShareUrl = null
    }

    private fun createTransportLocked(gen: Long): PairingTransport {
        val listener = object : PairingTransportListener {
            override fun onFoundHost(peerKey: String, hostName: String?, groupName: String?) {
                coordinatorScope.launch {
                    stateMutex.withLock {
                        if (gen != sessionGeneration) return@withLock
                        if (!hostName.isNullOrBlank()) peerNames[peerKey] = hostName
                        if (!groupName.isNullOrBlank()) peerGroups[peerKey] = groupName

                        if (_uiState.value.state == PairingState.SEARCHING) {
                            _uiState.value = _uiState.value.copy(
                                state = PairingState.NEARBY,
                                isPeerConnected = false,
                                peerName = peerNames[peerKey] ?: DEFAULT_NEARBY_DEVICE_NAME,
                                groupName = activeGroupName ?: peerGroups[peerKey],
                            )
                        }
                    }
                }
            }

            override fun onPeerConnected(peerKey: String) {
                coordinatorScope.launch {
                    handlePeerConnected(gen, peerKey)
                }
            }

            override fun onPeerDisconnected(peerKey: String) {
                coordinatorScope.launch {
                    stateMutex.withLock {
                        if (gen != sessionGeneration) return@withLock
                        handlePeerDisconnectedLocked(peerKey)
                    }
                }
            }

            override fun onDeliveryFailed(peerKey: String) {
                coordinatorScope.launch {
                    stateMutex.withLock {
                        if (gen != sessionGeneration) return@withLock
                        handlePeerDisconnectedLocked(peerKey)
                    }
                }
            }

            override fun onReceiveMessage(message: PairingWireMessage, peerKey: String) {
                coordinatorScope.launch {
                    handleMessage(gen, message, peerKey)
                }
            }

            override fun onTransportError(message: String) {
                coordinatorScope.launch {
                    stateMutex.withLock {
                        if (gen != sessionGeneration) return@withLock
                        haptics?.play(HapticCue.ERROR)
                        _uiState.value = _uiState.value.copy(
                            state = PairingState.FAILED,
                            zone = PairingZone.FAR,
                            proximityBloom = 0f,
                            errorMessage = message,
                        )
                    }
                }
            }
        }
        return transportFactory(listener)
    }

    private suspend fun handlePeerConnected(gen: Long, peerKey: String) {
        val setupJobToStart = stateMutex.withLock {
            if (gen != sessionGeneration || peerKey in detectorsByPeer) return@withLock null
            val peerSessionId = ++nextPeerSessionId
            peerSessionIds[peerKey] = peerSessionId
            primaryConnectedPeerKey = peerKey
            detectorsByPeer[peerKey] = ProximityTapDetector()
            val supported = uwbEngine.isHardwareSupported()
            peerUwbAvailable[peerKey] = supported
            peerZones[peerKey] = PairingZone.FAR

            val isHostMode = mode.isHost
            val localName = resolvedLocalDisplayName
            transport?.send(
                PairingWireMessage.Hello(
                    displayName = localName,
                    mode = mode,
                    uwbSupported = supported,
                    groupName = activeGroupName,
                ),
                peerKey,
            )

            emitConnectedStateLocked(peerKey)

            if (!supported) {
                transport?.send(
                    PairingWireMessage.UwbAddress(
                        addressBytes = ByteArray(0),
                        displayName = localName,
                        isController = isHostMode,
                        uwbUnavailable = true,
                    ),
                    peerKey,
                )
                return@withLock null
            }

            val setupJob = coordinatorScope.launch(start = CoroutineStart.LAZY) {
                val handle = try {
                    uwbEngine.openSession(isController = isHostMode)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }

                val rangingJobToStart = stateMutex.withLock {
                    if (isClosed.get() || gen != sessionGeneration || peerSessionIds[peerKey] != peerSessionId) {
                        handle?.close()
                        return@withLock null
                    }
                    if (handle == null) {
                        peerUwbAvailable[peerKey] = false
                        pendingRemoteUwbByPeer.remove(peerKey)
                        transport?.send(
                            PairingWireMessage.UwbAddress(
                                addressBytes = ByteArray(0),
                                displayName = localName,
                                isController = isHostMode,
                                uwbUnavailable = true,
                            ),
                            peerKey,
                        )
                        emitConnectedStateLocked(peerKey)
                        return@withLock null
                    }

                    val storedHandle = synchronized(resourceLock) {
                        if (isClosed.get() || gen != sessionGeneration) {
                            runCatching { handle.close() }
                            false
                        } else {
                            uwbHandlesByPeer[peerKey] = handle
                            true
                        }
                    }
                    if (!storedHandle) return@withLock null
                    val creds = handle.localCredentials
                    transport?.send(
                        PairingWireMessage.UwbAddress(
                            addressBytes = creds.addressBytes,
                            displayName = localName,
                            channel = creds.channel,
                            preambleIndex = creds.preambleIndex,
                            sessionId = creds.sessionId,
                            sessionKeyInfo = creds.sessionKeyInfo,
                            isController = creds.isController,
                            uwbUnavailable = false,
                        ),
                        peerKey,
                    )

                    val pendingRemote = pendingRemoteUwbByPeer.remove(peerKey)
                    if (pendingRemote != null && peerUwbAvailable[peerKey] == true) {
                        prepareUwbRangingLocked(gen, peerSessionId, peerKey, handle, pendingRemote)
                    } else {
                        null
                    }
                }
                rangingJobToStart?.start()
            }
            uwbSetupJobsByPeer.put(peerKey, setupJob)?.cancel()
            setupJob
        }
        setupJobToStart?.start()
    }

    private fun handlePeerDisconnectedLocked(peerKey: String) {
        uwbSetupJobsByPeer.remove(peerKey)?.cancel()
        uwbRangingJobsByPeer.remove(peerKey)?.cancel()
        uwbHandlesByPeer.remove(peerKey)?.let { runCatching { it.close() } }
        pendingRemoteUwbByPeer.remove(peerKey)
        detectorsByPeer.remove(peerKey)
        peerDistances.remove(peerKey)
        peerDistanceTimestamps.remove(peerKey)
        peerCloseness.remove(peerKey)
        peerZones.remove(peerKey)
        peerUwbAvailable.remove(peerKey)
        peerSessionIds.remove(peerKey)
        peerNames.remove(peerKey)
        peerGroups.remove(peerKey)
        sentInvitePeers.remove(peerKey)
        acknowledgedInvitePeers.remove(peerKey)

        if (primaryConnectedPeerKey == peerKey) {
            primaryConnectedPeerKey = detectorsByPeer.keys.firstOrNull()
        }

        when (_uiState.value.state) {
            PairingState.JOINED,
            PairingState.IDLE,
            -> return
            PairingState.EXCHANGING -> if (mode == PairingMode.JOIN) return
            else -> Unit
        }

        val remaining = primaryConnectedPeerKey
        if (remaining != null) {
            emitConnectedStateLocked(remaining)
        } else {
            _uiState.value = PairingUiSnapshot(
                mode = mode,
                state = PairingState.SEARCHING,
                zone = PairingZone.FAR,
                proximityBloom = 0f,
                groupName = activeGroupName,
                uwbAvailable = uwbEngine.isHardwareSupported(),
                shareUrl = activeShareUrl,
                pairedMembers = _pairedMembers.value,
            )
        }
    }

    private suspend fun handleMessage(gen: Long, message: PairingWireMessage, peerKey: String) {
        when (message) {
            is PairingWireMessage.Hello -> {
                stateMutex.withLock {
                    if (gen != sessionGeneration || peerKey !in detectorsByPeer || message.mode == mode) return@withLock
                    if (message.displayName.isNotBlank()) {
                        peerNames[peerKey] = message.displayName.trim()
                    }
                    if (!message.groupName.isNullOrBlank()) {
                        peerGroups[peerKey] = message.groupName.trim()
                    }
                    if (!message.uwbSupported) {
                        peerUwbAvailable[peerKey] = false
                    }
                    emitConnectedStateLocked(peerKey)
                }
            }

            is PairingWireMessage.UwbAddress -> {
                val rangingJobToStart = stateMutex.withLock {
                    if (gen != sessionGeneration || peerKey !in detectorsByPeer) return@withLock null
                    if (message.isController != mode.isJoin) {
                        markPeerUwbUnavailableLocked(peerKey)
                        return@withLock null
                    }
                    if (message.displayName.isNotBlank()) {
                        peerNames[peerKey] = message.displayName.trim()
                    }
                    if (message.uwbUnavailable || message.addressBytes.isEmpty()) {
                        markPeerUwbUnavailableLocked(peerKey)
                        return@withLock null
                    }

                    val remote = UwbRemoteCredentials(
                        addressBytes = message.addressBytes,
                        channel = message.channel,
                        preambleIndex = message.preambleIndex,
                        sessionId = message.sessionId,
                        sessionKeyInfo = message.sessionKeyInfo,
                    )

                    val handle = uwbHandlesByPeer[peerKey]
                    val peerSessionId = peerSessionIds[peerKey]
                    val job = if (handle != null && peerSessionId != null && peerUwbAvailable[peerKey] == true) {
                        prepareUwbRangingLocked(gen, peerSessionId, peerKey, handle, remote)
                    } else {
                        if (peerUwbAvailable[peerKey] != false) {
                            pendingRemoteUwbByPeer[peerKey] = remote
                        }
                        null
                    }
                    emitConnectedStateLocked(peerKey)
                    job
                }
                rangingJobToStart?.start()
            }

            is PairingWireMessage.TapDetected -> {
                stateMutex.withLock {
                    if (gen != sessionGeneration || mode != PairingMode.SHARE || peerKey !in detectorsByPeer) return@withLock
                    // Require locally verified UWB proximity (<= 0.35m). When UWB is unavailable,
                    // never auto-deliver an invite from an unverified remote TapDetected packet —
                    // the host must explicitly confirm via sendInviteManually().
                    val localDistance = peerDistances[peerKey]
                    val measuredAt = peerDistanceTimestamps[peerKey]
                    val measurementAge = measuredAt?.let { elapsedMs() - it }
                    val localUwb = peerUwbAvailable[peerKey] ?: false
                    if (localUwb && localDistance != null && localDistance <= HOST_TAP_CONFIRM_MAX_METERS &&
                        measurementAge != null && measurementAge in 0L..HOST_TAP_CONFIRM_MAX_AGE_MS
                    ) {
                        _uiState.value = _uiState.value.copy(
                            state = PairingState.TAPPED,
                            zone = PairingZone.TAP_THRESHOLD,
                            proximityBloom = 1.0f,
                        )
                        deliverInviteLocked(peerKey)
                    }
                }
            }

            is PairingWireMessage.GroupOffer -> {
                val acceptJobToStart = stateMutex.withLock {
                    if (gen != sessionGeneration || mode != PairingMode.JOIN || peerKey !in detectorsByPeer) return@withLock null
                    prepareAcceptIncomingInviteLocked(
                        expectedGen = gen,
                        inviteUrl = message.inviteUrl,
                        groupName = message.groupName,
                        hostName = message.hostName,
                        fromPeerKey = peerKey,
                    )
                }
                acceptJobToStart?.start()
            }

            is PairingWireMessage.AcceptAck -> {
                val shouldRefreshCloud = stateMutex.withLock {
                    if (gen != sessionGeneration || mode != PairingMode.SHARE ||
                        peerKey !in sentInvitePeers || peerKey in acknowledgedInvitePeers
                    ) return@withLock false
                    when (message.outcome) {
                        is PairingJoinResult.Joined,
                        is PairingJoinResult.AlreadyMember,
                        -> {
                            acknowledgedInvitePeers.add(peerKey)
                            haptics?.play(HapticCue.SUCCESS)
                        }
                        is PairingJoinResult.Failed -> {
                            sentInvitePeers.remove(peerKey)
                            detectorsByPeer[peerKey]?.reset()
                            haptics?.play(HapticCue.ERROR)
                        }
                    }
                    val event = PairedMemberEvent(
                        displayName = message.displayName.ifBlank { peerNames[peerKey] ?: DEFAULT_FRIEND_NAME },
                        outcome = message.outcome,
                        timestampEpochMs = epochMs(),
                    )
                    val updatedMembers = listOf(event) + _pairedMembers.value
                    _pairedMembers.value = updatedMembers

                    _uiState.value = PairingUiSnapshot(
                        mode = PairingMode.SHARE,
                        state = PairingState.SEARCHING,
                        zone = PairingZone.FAR,
                        proximityBloom = 0f,
                        groupName = activeGroupName,
                        uwbAvailable = uwbEngine.isHardwareSupported(),
                        shareUrl = activeShareUrl,
                        pairedMembers = updatedMembers,
                    )
                    if (message.outcome is PairingJoinResult.Failed && peerKey in detectorsByPeer) {
                        emitConnectedStateLocked(peerKey)
                    }

                    message.outcome is PairingJoinResult.Joined
                }

                if (shouldRefreshCloud) {
                    coordinatorScope.launch {
                        runCatching { groupRepository?.fetchAllGroups() }
                        runCatching { userRepository?.refreshFriends() }
                    }
                }
            }

            is PairingWireMessage.Cancel -> {
                stateMutex.withLock {
                    if (gen != sessionGeneration || peerKey !in detectorsByPeer) return@withLock
                    handlePeerDisconnectedLocked(peerKey)
                }
            }
        }
    }

    private fun prepareUwbRangingLocked(
        gen: Long,
        peerSessionId: Long,
        peerKey: String,
        handle: UwbRangingSessionHandle,
        remote: UwbRemoteCredentials,
    ): Job? {
        validateUwbRangingCredentials(handle.localCredentials, remote)?.let {
            markPeerUwbUnavailableLocked(peerKey)
            return null
        }
        uwbRangingJobsByPeer[peerKey]?.cancel()
        val job = coordinatorScope.launch(start = CoroutineStart.LAZY) {
            handle.startRanging(remote).collect { event ->
                stateMutex.withLock {
                    if (gen != sessionGeneration || peerSessionIds[peerKey] != peerSessionId) return@withLock
                    when (event) {
                        is UwbRangingEvent.Distance -> {
                            processDistanceSampleLocked(peerKey, event.meters)
                        }
                        UwbRangingEvent.PeerDisconnected -> {
                            markPeerUwbUnavailableLocked(peerKey)
                        }
                        is UwbRangingEvent.Unavailable -> {
                            markPeerUwbUnavailableLocked(peerKey)
                        }
                    }
                }
            }
        }
        uwbRangingJobsByPeer[peerKey] = job
        return job
    }

    private fun markPeerUwbUnavailableLocked(peerKey: String) {
        uwbRangingJobsByPeer.remove(peerKey)?.cancel()
        pendingRemoteUwbByPeer.remove(peerKey)
        peerUwbAvailable[peerKey] = false
        peerDistances.remove(peerKey)
        peerDistanceTimestamps.remove(peerKey)
        peerCloseness[peerKey] = 0f
        peerZones[peerKey] = PairingZone.FAR
        detectorsByPeer[peerKey]?.reset()
        emitConnectedStateLocked(peerKey)
    }

    private fun processDistanceSampleLocked(peerKey: String, distanceMeters: Float) {
        val detector = detectorsByPeer[peerKey] ?: return
        if (!distanceMeters.isFinite() || distanceMeters <= 0f) {
            peerDistances.remove(peerKey)
            peerDistanceTimestamps.remove(peerKey)
            return
        }
        val measuredAt = elapsedMs()
        val reading = detector.record(distanceMeters = distanceMeters, timestampMs = measuredAt)

        peerDistances[peerKey] = reading.distanceMeters
        peerDistanceTimestamps[peerKey] = measuredAt
        peerCloseness[peerKey] = reading.closeness
        peerZones[peerKey] = reading.zone
        primaryConnectedPeerKey = peerKey

        if (reading.didStepUpHapticZone && !reading.didTriggerTap) {
            haptics?.play(HapticCue.PAIRING_PROXIMITY_PULSE)
        }

        emitConnectedStateLocked(peerKey)

        if (reading.didTriggerTap) {
            _uiState.value = _uiState.value.copy(
                state = PairingState.TAPPED,
                zone = PairingZone.TAP_THRESHOLD,
                distanceMeters = reading.distanceMeters,
                proximityBloom = 1.0f,
            )
            when (mode) {
                PairingMode.SHARE -> deliverInviteLocked(peerKey)
                PairingMode.JOIN -> {
                    haptics?.play(HapticCue.PAIRING_PROXIMITY_PULSE)
                    transport?.send(
                        PairingWireMessage.TapDetected(distanceMeters = reading.distanceMeters),
                        peerKey,
                    )
                }
            }
        }
    }

    private fun deliverInviteLocked(peerKey: String) {
        if (mode != PairingMode.SHARE || peerKey !in detectorsByPeer) return
        if (peerKey in sentInvitePeers) return
        val shareUrl = activeShareUrl ?: return
        val groupName = activeGroupName ?: return

        sentInvitePeers.add(peerKey)
        val peerName = peerNames[peerKey] ?: DEFAULT_FRIEND_NAME
        haptics?.play(HapticCue.TAP)

        _uiState.value = PairingUiSnapshot(
            mode = PairingMode.SHARE,
            state = PairingState.EXCHANGING,
            zone = PairingZone.TAP_THRESHOLD,
            distanceMeters = peerDistances[peerKey],
            proximityBloom = 1.0f,
            peerName = peerName,
            groupName = groupName,
            peer = buildPeerSummaryLocked(peerKey),
            uwbAvailable = peerUwbAvailable[peerKey] ?: false,
            isPeerConnected = true,
            shareUrl = shareUrl,
            pairedMembers = _pairedMembers.value,
        )

        transport?.send(
            PairingWireMessage.GroupOffer(
                inviteUrl = shareUrl,
                groupName = groupName,
                hostName = resolvedLocalDisplayName,
                groupId = activeGroupId,
                appNamespace = Constants.APP_PACKAGE,
            ),
            peerKey,
        )
    }

    private fun prepareAcceptIncomingInviteLocked(
        expectedGen: Long,
        inviteUrl: String,
        groupName: String,
        hostName: String,
        fromPeerKey: String?,
    ): Job? {
        val acceptanceKey = "${fromPeerKey ?: "external"}:${PairingQrCodec.extractInviteToken(inviteUrl) ?: inviteUrl}"
        if (acceptanceInFlightKey != null || acceptanceKey in completedAcceptanceKeys ||
            _uiState.value.state == PairingState.JOINED
        ) return null
        acceptanceInFlightKey = acceptanceKey
        if (fromPeerKey == null) externalInviteUrl = inviteUrl
        acceptJob?.cancel()
        haptics?.play(HapticCue.TAP)
        _uiState.value = PairingUiSnapshot(
            mode = PairingMode.JOIN,
            state = PairingState.EXCHANGING,
            zone = PairingZone.TAP_THRESHOLD,
            proximityBloom = 1.0f,
            peerName = hostName,
            groupName = groupName,
            uwbAvailable = fromPeerKey?.let { peerUwbAvailable[it] } ?: uwbEngine.isHardwareSupported(),
            isPeerConnected = fromPeerKey != null,
            pairedMembers = _pairedMembers.value,
        )
        val existingGroupIds = groupRepository?.groups?.value?.mapTo(HashSet()) { it.id }.orEmpty()

        val job = coordinatorScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!PairingQrCodec.isValidInviteUrl(inviteUrl)) {
                    error("Invalid Flashpaper group invite URL.")
                }

                val joinedGroup = pairingCloudRepository.acceptTapToPairInvite(inviteUrl).getOrThrow()
                val alreadyMember = joinedGroup.id in existingGroupIds
                val finalGroupName = joinedGroup.name.trim().ifEmpty { groupName }

                // Mirror Apple CKContainer+Groups.swift post-join sync pipeline:
                runCatching { pkiRepository?.ensureKeysBootstrapped() }
                runCatching { groupRepository?.fetchAllGroups() }
                if (!alreadyMember) {
                    runCatching { userRepository?.refreshFriends() }
                    runCatching { messageRepository?.syncInbox() }
                }

                stateMutex.withLock {
                    if (isClosed.get() || expectedGen != sessionGeneration) return@withLock
                    acceptanceInFlightKey = null
                    completedAcceptanceKeys.add(acceptanceKey)
                    val outcome = if (alreadyMember) PairingJoinResult.AlreadyMember else PairingJoinResult.Joined
                    if (fromPeerKey != null) {
                        transport?.send(
                            PairingWireMessage.AcceptAck(
                                displayName = resolvedLocalDisplayName,
                                outcome = outcome,
                                groupName = finalGroupName,
                            ),
                            fromPeerKey,
                        )
                    }
                    haptics?.play(HapticCue.SUCCESS)
                    _uiState.value = PairingUiSnapshot(
                        mode = PairingMode.JOIN,
                        state = PairingState.JOINED,
                        zone = PairingZone.TAP_THRESHOLD,
                        proximityBloom = 1.0f,
                        peerName = hostName,
                        groupName = finalGroupName,
                        uwbAvailable = fromPeerKey?.let { peerUwbAvailable[it] } ?: uwbEngine.isHardwareSupported(),
                        isPeerConnected = fromPeerKey != null,
                        alreadyMember = alreadyMember,
                        pairedMembers = _pairedMembers.value,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val message = t.localizedMessage ?: "Failed accepting group invite."
                stateMutex.withLock {
                    if (isClosed.get() || expectedGen != sessionGeneration) return@withLock
                    acceptanceInFlightKey = null
                    if (fromPeerKey != null) {
                        transport?.send(
                            PairingWireMessage.AcceptAck(
                                displayName = resolvedLocalDisplayName,
                                outcome = PairingJoinResult.Failed(message),
                                groupName = groupName,
                            ),
                            fromPeerKey,
                        )
                    }
                    haptics?.play(HapticCue.ERROR)
                    _uiState.value = PairingUiSnapshot(
                        mode = PairingMode.JOIN,
                        state = PairingState.FAILED,
                        zone = PairingZone.FAR,
                        proximityBloom = 0f,
                        peerName = hostName,
                        groupName = groupName,
                        errorMessage = message,
                        pairedMembers = _pairedMembers.value,
                    )
                }
            }
        }
        acceptJob = job
        return job
    }

    private fun emitConnectedStateLocked(peerKey: String) {
        when (_uiState.value.state) {
            PairingState.EXCHANGING,
            PairingState.JOINED,
            -> return
            PairingState.TAPPED -> {
                if (detectorsByPeer[peerKey]?.hasTriggered == true) return
            }
            else -> Unit
        }

        val summary = buildPeerSummaryLocked(peerKey)
        val groupName = activeGroupName ?: peerGroups[peerKey]
        _uiState.value = PairingUiSnapshot(
            mode = mode,
            state = PairingState.NEARBY,
            zone = peerZones[peerKey] ?: PairingZone.FAR,
            distanceMeters = summary.distanceMeters,
            proximityBloom = summary.closeness,
            peerName = summary.displayName,
            groupName = groupName,
            peer = summary,
            uwbAvailable = summary.uwbAvailable,
            isPeerConnected = true,
            shareUrl = activeShareUrl,
            pairedMembers = _pairedMembers.value,
        )
    }

    private fun buildPeerSummaryLocked(peerKey: String): PairingPeerSummary =
        PairingPeerSummary(
            peerKey = peerKey,
            displayName = peerNames[peerKey] ?: DEFAULT_NEARBY_DEVICE_NAME,
            distanceMeters = peerDistances[peerKey],
            closeness = peerCloseness[peerKey] ?: 0f,
            uwbAvailable = peerUwbAvailable[peerKey] ?: false,
        )

    companion object {
        const val HOST_TAP_CONFIRM_MAX_METERS: Float = 0.35f
        const val HOST_TAP_CONFIRM_MAX_AGE_MS: Long = 1_200L
        const val DEFAULT_DISPLAY_NAME: String = "Flashpaper User"
        const val DEFAULT_GROUP_NAME: String = "Flashpaper Group"
        const val DEFAULT_FRIEND_NAME: String = "Friend"
        const val DEFAULT_NEARBY_DEVICE_NAME: String = "Nearby Phone"
    }
}
