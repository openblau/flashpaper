package com.joeblau.flashpaper.core.haptics

import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thread-safe test double implementing [HapticsEngine] for JVM unit tests and Compose UI tests.
 *
 * Mirrors [AndroidHapticsEngine]'s enabled-state gating while recording all played cues,
 * burn-sequence triggers, and cancellations for deterministic assertions.
 */
class RecordingHapticsEngine(
    initiallyEnabled: Boolean = true,
) : HapticsEngine {

    private val _enabled = MutableStateFlow(initiallyEnabled)
    override val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val lock = Any()
    private val _playedCues = mutableListOf<HapticCue>()
    private val _burnDurationsMs = mutableListOf<Long>()
    private var _cancelBurnCount: Int = 0
    private var _isBurnActive: Boolean = false

    val playedCues: List<HapticCue>
        get() = synchronized(lock) { _playedCues.toList() }

    val lastCue: HapticCue?
        get() = synchronized(lock) { _playedCues.lastOrNull() }

    val burnDurationsMs: List<Long>
        get() = synchronized(lock) { _burnDurationsMs.toList() }

    val cancelBurnCount: Int
        get() = synchronized(lock) { _cancelBurnCount }

    val isBurnActive: Boolean
        get() = synchronized(lock) { _isBurnActive }

    override fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        if (!enabled) {
            synchronized(lock) {
                if (_isBurnActive) {
                    _isBurnActive = false
                    _cancelBurnCount += 1
                }
            }
        }
    }

    override fun play(cue: HapticCue) {
        if (!_enabled.value) return
        synchronized(lock) {
            _playedCues.add(cue)
        }
    }

    override fun playBurnSequence(durationMs: Long) {
        if (!_enabled.value || durationMs <= 0L) return
        synchronized(lock) {
            _burnDurationsMs.add(durationMs)
            _isBurnActive = true
        }
    }

    override fun cancelBurnSequence() {
        synchronized(lock) {
            _isBurnActive = false
            _cancelBurnCount += 1
        }
    }

    fun countOf(cue: HapticCue): Int = synchronized(lock) {
        _playedCues.count { it == cue }
    }

    fun clear() {
        synchronized(lock) {
            _playedCues.clear()
            _burnDurationsMs.clear()
            _cancelBurnCount = 0
            _isBurnActive = false
        }
    }
}
