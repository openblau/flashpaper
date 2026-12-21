package com.joeblau.flashpaper.core.pairing

import android.os.SystemClock
import com.joeblau.flashpaper.core.model.Constants
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pairing session role / mode matching Apple's `PairingRole` (`.join` / `.host`)
 * and `ProximityPairingViewController`'s Join Group / Share Group segmented control.
 */
@Serializable
enum class PairingMode {
    @SerialName("join")
    JOIN,

    @SerialName("share")
    SHARE;

    val isHost: Boolean
        get() = this == SHARE

    val isJoin: Boolean
        get() = this == JOIN
}

/**
 * Alias matching Apple's `PairingRole` naming for parity with cross-platform specs.
 */
typealias PairingRole = PairingMode

/**
 * Discrete lifecycle states for Tap-to-Pair sessions, driving UI copy, accent color,
 * radar pulse animations, and haptics.
 */
@Serializable
enum class PairingState {
    IDLE,
    PREPARING_SHARE,
    SEARCHING,
    NEARBY,
    TAPPED,
    EXCHANGING,
    JOINED,
    FAILED,
}

/**
 * Multi-zone proximity bands mirroring `ProximityPairingViewController.triggerProximityHapticsIfNeeded`
 * (`closeness >= 0.45` -> zone 1, `closeness >= 0.78` -> zone 2, physical tap -> zone 3).
 */
@Serializable
enum class PairingZone(
    val hapticTier: Int,
    val minCloseness: Float,
) {
    FAR(hapticTier = 0, minCloseness = 0f),
    APPROACHING(hapticTier = 1, minCloseness = 0.45f),
    CLOSE(hapticTier = 2, minCloseness = 0.78f),
    TAP_THRESHOLD(hapticTier = 3, minCloseness = 1.0f),
    ;

    companion object {
        fun fromCloseness(closeness: Float, isAtTapThreshold: Boolean = false): PairingZone = when {
            isAtTapThreshold -> TAP_THRESHOLD
            closeness >= CLOSE.minCloseness -> CLOSE
            closeness >= APPROACHING.minCloseness -> APPROACHING
            else -> FAR
        }
    }
}

/**
 * Outcome reported by the Joiner back to the Host after accepting a cloud group invite.
 * Exact 1:1 mirror of Apple's `PairingJoinResult`.
 */
@Serializable
sealed interface PairingJoinResult {
    @Serializable
    @SerialName("joined")
    data object Joined : PairingJoinResult

    @Serializable
    @SerialName("already_member")
    data object AlreadyMember : PairingJoinResult

    @Serializable
    @SerialName("failed")
    data class Failed(val reason: String) : PairingJoinResult
}

/**
 * Snapshot emitted by [ProximityTapDetector.record] for a single distance sample.
 */
@Serializable
data class ProximityReading(
    val distanceMeters: Float,
    val closeness: Float,
    val zone: PairingZone,
    val didTriggerTap: Boolean,
    val didStepUpHapticZone: Boolean = false,
)

internal fun monotonicElapsedMs(): Long =
    runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L).takeIf { it > 0L }
        ?: (System.nanoTime() / 1_000_000L)

/**
 * Pure, deterministic proximity state machine translating UWB distance samples into
 * continuous closeness (`0f..1f`), multi-zone haptic step-ups, and a debounced physical
 * phone-to-phone tap trigger with hysteresis release.
 *
 * Exact 1:1 threshold parity with `apple/Flashpaper/Types/World/Pairing/ProximityPairingSession.swift`:
 * - [NEAR_RANGE_METERS] = `0.65f` (65 cm outer bloom boundary)
 * - [TAP_THRESHOLD_METERS] = `0.18f` (18 cm debounced tap boundary requiring 2 consecutive readings within 1200 ms)
 * - [INSTANT_TAP_METERS] = `0.13f` (13 cm immediate physical tap trigger, capturing `<= 0.12m` touches instantly)
 * - [RELEASE_HYSTERESIS_METERS] = `0.35f` (35 cm hysteresis release distance to re-arm after backing away)
 */
class ProximityTapDetector(
    val nearRangeMeters: Float = NEAR_RANGE_METERS,
    val tapThresholdMeters: Float = TAP_THRESHOLD_METERS,
    val instantTapMeters: Float = INSTANT_TAP_METERS,
    val releaseHysteresisMeters: Float = RELEASE_HYSTERESIS_METERS,
    val maxConsecutiveGapMs: Long = MAX_CONSECUTIVE_GAP_MS,
    val requiredConsecutiveReadings: Int = REQUIRED_CONSECUTIVE_READINGS,
) {
    init {
        require(nearRangeMeters > tapThresholdMeters) {
            "nearRangeMeters ($nearRangeMeters) must be greater than tapThresholdMeters ($tapThresholdMeters)"
        }
        require(instantTapMeters in 0f..tapThresholdMeters) {
            "instantTapMeters ($instantTapMeters) must be in 0..$tapThresholdMeters"
        }
        require(releaseHysteresisMeters >= tapThresholdMeters) {
            "releaseHysteresisMeters ($releaseHysteresisMeters) must be >= tapThresholdMeters ($tapThresholdMeters)"
        }
        require(requiredConsecutiveReadings >= 1) {
            "requiredConsecutiveReadings ($requiredConsecutiveReadings) must be >= 1"
        }
        require(maxConsecutiveGapMs >= 0L) {
            "maxConsecutiveGapMs ($maxConsecutiveGapMs) must be >= 0"
        }
    }

    var hasTriggered: Boolean = false
        private set

    var currentZone: PairingZone = PairingZone.FAR
        private set

    private var consecutiveNearCount: Int = 0
    private var lastNearTimestampMs: Long? = null

    /**
     * Records a distance sample in meters at [timestampMs] (monotonic elapsed milliseconds,
     * immune to wall-clock NTP/NITZ jumps; F194) and returns the updated [ProximityReading].
     */
    fun record(distanceMeters: Float, timestampMs: Long = monotonicElapsedMs()): ProximityReading {
        if (!distanceMeters.isFinite() || distanceMeters <= 0f) {
            return ProximityReading(
                distanceMeters = 0f,
                closeness = 0f,
                zone = PairingZone.FAR,
                didTriggerTap = false,
                didStepUpHapticZone = false,
            )
        }

        val span = max(0.01f, nearRangeMeters - tapThresholdMeters)
        val rawCloseness = (nearRangeMeters - distanceMeters) / span
        val closeness = rawCloseness.coerceIn(0f, 1f)

        if (hasTriggered) {
            if (distanceMeters > releaseHysteresisMeters) {
                // Hysteresis release: phones moved clearly apart, safely re-arm detector.
                hasTriggered = false
                consecutiveNearCount = 0
                lastNearTimestampMs = null
                val nextZone = PairingZone.fromCloseness(closeness, isAtTapThreshold = false)
                currentZone = nextZone
                return ProximityReading(
                    distanceMeters = distanceMeters,
                    closeness = closeness,
                    zone = nextZone,
                    didTriggerTap = false,
                    didStepUpHapticZone = false,
                )
            }
            val latchedZone = PairingZone.fromCloseness(
                closeness = closeness,
                isAtTapThreshold = distanceMeters <= tapThresholdMeters,
            )
            return ProximityReading(
                distanceMeters = distanceMeters,
                closeness = closeness,
                zone = latchedZone,
                didTriggerTap = false,
                didStepUpHapticZone = false,
            )
        }

        if (distanceMeters <= instantTapMeters) {
            hasTriggered = true
            consecutiveNearCount = requiredConsecutiveReadings
            lastNearTimestampMs = timestampMs
            val nextZone = PairingZone.TAP_THRESHOLD
            val steppedUp = nextZone.hapticTier > currentZone.hapticTier
            currentZone = nextZone
            return ProximityReading(
                distanceMeters = distanceMeters,
                closeness = 1.0f,
                zone = nextZone,
                didTriggerTap = true,
                didStepUpHapticZone = steppedUp,
            )
        }

        if (distanceMeters <= tapThresholdMeters) {
            val previousTimestamp = lastNearTimestampMs
            if (previousTimestamp != null && (timestampMs - previousTimestamp) in 0L..maxConsecutiveGapMs) {
                consecutiveNearCount += 1
            } else {
                consecutiveNearCount = 1
            }
            lastNearTimestampMs = timestampMs

            if (consecutiveNearCount >= requiredConsecutiveReadings) {
                hasTriggered = true
                val nextZone = PairingZone.TAP_THRESHOLD
                val steppedUp = nextZone.hapticTier > currentZone.hapticTier
                currentZone = nextZone
                return ProximityReading(
                    distanceMeters = distanceMeters,
                    closeness = 1.0f,
                    zone = nextZone,
                    didTriggerTap = true,
                    didStepUpHapticZone = steppedUp,
                )
            }

            val nextZone = PairingZone.CLOSE
            val steppedUp = nextZone.hapticTier > currentZone.hapticTier
            currentZone = nextZone
            return ProximityReading(
                distanceMeters = distanceMeters,
                closeness = closeness,
                zone = nextZone,
                didTriggerTap = false,
                didStepUpHapticZone = steppedUp,
            )
        }

        consecutiveNearCount = 0
        lastNearTimestampMs = null
        val nextZone = PairingZone.fromCloseness(closeness, isAtTapThreshold = false)
        val steppedUp = nextZone.hapticTier > currentZone.hapticTier
        currentZone = nextZone
        return ProximityReading(
            distanceMeters = distanceMeters,
            closeness = closeness,
            zone = nextZone,
            didTriggerTap = false,
            didStepUpHapticZone = steppedUp,
        )
    }

    /**
     * Clears latch, debounce counters, and haptic zone tracking back to initial state.
     */
    fun reset() {
        hasTriggered = false
        consecutiveNearCount = 0
        lastNearTimestampMs = null
        currentZone = PairingZone.FAR
    }

    companion object {
        const val NEAR_RANGE_METERS: Float = 0.65f
        const val TAP_THRESHOLD_METERS: Float = 0.18f
        const val INSTANT_TAP_METERS: Float = 0.13f
        const val RELEASE_HYSTERESIS_METERS: Float = 0.35f
        const val MAX_CONSECUTIVE_GAP_MS: Long = 1_200L
        const val REQUIRED_CONSECUTIVE_READINGS: Int = 2
    }
}

/**
 * Connected peer metadata & live UWB reading displayed in the pairing UI.
 * Mirrors Apple's `PairingPeerSummary`.
 */
@Serializable
data class PairingPeerSummary(
    val peerKey: String,
    val displayName: String,
    val distanceMeters: Float? = null,
    val closeness: Float = 0f,
    val uwbAvailable: Boolean = false,
)

/**
 * Historical log entry for friends who joined during an active Host session.
 * Mirrors Apple's `PairedMemberEvent`.
 */
@Serializable
data class PairedMemberEvent(
    val displayName: String,
    val outcome: PairingJoinResult,
    val timestampEpochMs: Long = System.currentTimeMillis(),
)

/**
 * Immutable UI snapshot emitted by [ProximityPairingCoordinator.uiState].
 * Consumed by Compose Tap-to-Pair screens for top proximity bloom, dual-ring radar,
 * distance pill, status copy, QR fallback, and paired-member history.
 */
@Serializable
data class PairingUiSnapshot(
    val mode: PairingMode = PairingMode.JOIN,
    val state: PairingState = PairingState.IDLE,
    val zone: PairingZone = PairingZone.FAR,
    val distanceMeters: Float? = null,
    val proximityBloom: Float = 0f,
    val peerName: String? = null,
    val groupName: String? = null,
    val peer: PairingPeerSummary? = null,
    val uwbAvailable: Boolean = false,
    val isPeerConnected: Boolean = false,
    val alreadyMember: Boolean = false,
    val shareUrl: String? = null,
    val errorMessage: String? = null,
    val pairedMembers: List<PairedMemberEvent> = emptyList(),
) {
    /**
     * Exact Apple `TopProximityGlowView` alpha curve (`0.20 + 0.80 * closeness`).
     */
    val topGlowAlpha: Float
        get() = 0.20f + (0.80f * proximityBloom.coerceIn(0f, 1f))

    /**
     * Exact Apple `TopProximityGlowView` scale curve (`1.0 + 0.35 * closeness`).
     */
    val topGlowScale: Float
        get() = 1.0f + (0.35f * proximityBloom.coerceIn(0f, 1f))

    /**
     * Exact Apple `iconBadgeView` scale curve (`1.0 + 0.14 * closeness`).
     */
    val iconBadgeScale: Float
        get() = 1.0f + (0.14f * proximityBloom.coerceIn(0f, 1f))

    /**
     * Live distance readout matching Apple's `distancePillLabel` formatting.
     */
    val distancePillText: String?
        get() = when {
            state != PairingState.NEARBY || !isPeerConnected -> null
            uwbAvailable && distanceMeters != null -> {
                val cm = max(1, (distanceMeters * 100f).roundToInt())
                "$cm cm — bring tops together"
            }
            uwbAvailable -> "Connected — tap tops together"
            else -> "Connected nearby"
        }
}

/**
 * Encrypted JSON wire protocol exchanged over Google Nearby Connections (UKEY2).
 * Mirrors Apple's `PairingWireMessage` adapted for Android UWB Controller/Controlee
 * out-of-band handshake + Tap-to-Pair group invitation exchange.
 */
@Serializable
sealed interface PairingWireMessage {
    /**
     * Initial handshake introducing peer display name, pairing role, and UWB capability.
     */
    @Serializable
    @SerialName("hello")
    data class Hello(
        val displayName: String,
        val mode: PairingMode,
        val uwbSupported: Boolean,
        val groupName: String? = null,
        val protocolVersion: Int = PROTOCOL_VERSION,
    ) : PairingWireMessage

    /**
     * Out-of-band UWB address and session parameters exchanged over Nearby Connections.
     * - Host (UWB Controller) populates [channel], [preambleIndex], [sessionId], [sessionKeyInfo], and `isController = true`.
     * - Joiner (UWB Controlee) populates [addressBytes] and `isController = false`.
     * - Non-UWB or UWB-error peers set `uwbUnavailable = true` to degrade gracefully to manual send / NFC / QR.
     */
    @Serializable
    @SerialName("uwb_address")
    data class UwbAddress(
        val addressBytes: ByteArray,
        val displayName: String,
        val channel: Int? = null,
        val preambleIndex: Int? = null,
        val sessionId: Int? = null,
        val sessionKeyInfo: ByteArray? = null,
        val isController: Boolean = false,
        val uwbUnavailable: Boolean = false,
    ) : PairingWireMessage {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UwbAddress) return false
            return addressBytes.contentEquals(other.addressBytes) &&
                displayName == other.displayName &&
                channel == other.channel &&
                preambleIndex == other.preambleIndex &&
                sessionId == other.sessionId &&
                ((sessionKeyInfo == null && other.sessionKeyInfo == null) ||
                    (sessionKeyInfo != null && other.sessionKeyInfo != null && sessionKeyInfo.contentEquals(other.sessionKeyInfo))) &&
                isController == other.isController &&
                uwbUnavailable == other.uwbUnavailable
        }

        override fun hashCode(): Int {
            var result = addressBytes.contentHashCode()
            result = 31 * result + displayName.hashCode()
            result = 31 * result + (channel ?: 0)
            result = 31 * result + (preambleIndex ?: 0)
            result = 31 * result + (sessionId ?: 0)
            result = 31 * result + (sessionKeyInfo?.contentHashCode() ?: 0)
            result = 31 * result + isController.hashCode()
            result = 31 * result + uwbUnavailable.hashCode()
            return result
        }
    }

    /**
     * Sent by Joiner to Host when Joiner's [ProximityTapDetector] triggers a physical tap.
     * Mirrors Apple's `PairingWireMessage.tapDetected`.
     */
    @Serializable
    @SerialName("tap_detected")
    data class TapDetected(
        val distanceMeters: Float? = null,
    ) : PairingWireMessage

    /**
     * Sent by Host to Joiner once UWB tap triggers (or Host manually confirms send).
     * Mirrors Apple's `PairingWireMessage.groupInvite`.
     */
    @Serializable
    @SerialName("group_offer")
    data class GroupOffer(
        val inviteUrl: String,
        val groupName: String,
        val hostName: String,
        val groupId: String? = null,
        val appNamespace: String = Constants.APP_PACKAGE,
    ) : PairingWireMessage

    /**
     * Sent by Joiner back to Host once cloud invite acceptance completes.
     * Mirrors Apple's `PairingWireMessage.joinResult`.
     */
    @Serializable
    @SerialName("accept_ack")
    data class AcceptAck(
        val displayName: String,
        val outcome: PairingJoinResult,
        val groupName: String? = null,
    ) : PairingWireMessage

    /**
     * Sent by either peer to gracefully cancel an in-flight pairing exchange.
     */
    @Serializable
    @SerialName("cancel")
    data class Cancel(
        val reason: String? = null,
    ) : PairingWireMessage

    companion object {
        const val PROTOCOL_VERSION: Int = 1
    }
}

/**
 * Deterministic UTF-8 JSON codec for [PairingWireMessage].
 */
object PairingWireCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "type"
    }

    fun encode(message: PairingWireMessage): ByteArray =
        json.encodeToString(PairingWireMessage.serializer(), message).encodeToByteArray()

    fun encodeToString(message: PairingWireMessage): String =
        json.encodeToString(PairingWireMessage.serializer(), message)

    fun decode(bytes: ByteArray): PairingWireMessage =
        json.decodeFromString(PairingWireMessage.serializer(), bytes.decodeToString())

    fun decodeFromString(raw: String): PairingWireMessage =
        json.decodeFromString(PairingWireMessage.serializer(), raw)
}

/**
 * Compact discovery metadata packed into Nearby Connections' `endpointName` string
 * (mirroring Apple's MultipeerConnectivity `discoveryInfo = ["h": ..., "g": ...]`).
 */
data class EndpointMetadata(
    val ephemeralId: String,
    val hostName: String?,
    val groupName: String?,
)

object EndpointMetadataCodec {
    private const val PREFIX = "FP1"
    private const val DELIMITER = "|"
    private const val MAX_FIELD_CHARS = 32

    fun encode(ephemeralId: String, hostName: String?, groupName: String?): String {
        val cleanId = sanitize(ephemeralId).take(12).ifEmpty { "TS-00000000" }
        val cleanHost = sanitize(hostName.orEmpty()).take(MAX_FIELD_CHARS)
        val cleanGroup = sanitize(groupName.orEmpty()).take(MAX_FIELD_CHARS)
        return listOf(PREFIX, cleanId, cleanHost, cleanGroup).joinToString(DELIMITER)
    }

    fun decode(endpointName: String): EndpointMetadata {
        val parts = endpointName.split(DELIMITER, limit = 4)
        if (parts.size == 4 && parts[0] == PREFIX) {
            return EndpointMetadata(
                ephemeralId = parts[1].ifBlank { endpointName },
                hostName = parts[2].ifBlank { null },
                groupName = parts[3].ifBlank { null },
            )
        }
        return EndpointMetadata(
            ephemeralId = endpointName,
            hostName = endpointName.ifBlank { null },
            groupName = null,
        )
    }

    private fun sanitize(value: String): String =
        value
            .replace(DELIMITER, " ")
            .replace("\r", " ")
            .replace("\n", " ")
            .trim()
}
