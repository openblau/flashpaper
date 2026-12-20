package com.joeblau.flashpaper.core.camera

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * #104 (C0436): restarting the Messages camera session hands the preview a new session key. The
 * preview must unbind the old session and bind again, even though the controller, lifecycle owner
 * and preview view are unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraSessionBindingEffectTest {

    @Test
    fun newSessionKeyUnbindsAndBindsAgain() = runTest {
        val controller = Any()
        val owner = Any()
        val target = Any()
        var sessionKey by mutableStateOf<UUID?>(UUID.randomUUID())
        val events = mutableListOf<String>()

        withComposition(
            content = {
                CameraSessionBindingEffect(
                    controller = controller,
                    owner = owner,
                    target = target,
                    sessionKey = sessionKey,
                    bind = { _, _ -> events += "bind" },
                    unbind = { events += "unbind" },
                )
            },
        ) { settle ->
            settle()
            assertEquals(listOf("bind"), events)

            sessionKey = UUID.randomUUID()
            settle()
            assertEquals(listOf("bind", "unbind", "bind"), events)

            sessionKey = UUID.randomUUID()
            settle()
            assertEquals(listOf("bind", "unbind", "bind", "unbind", "bind"), events)
        }
        assertEquals(listOf("bind", "unbind", "bind", "unbind", "bind", "unbind"), events)
    }

    @Test
    fun bindWaitsForOwnerAndTargetAndIgnoresUnrelatedRecomposition() = runTest {
        var target by mutableStateOf<Any?>(null)
        var unrelated by mutableStateOf(0)
        var binds = 0

        withComposition(
            content = {
                @Suppress("UNUSED_EXPRESSION")
                unrelated
                CameraSessionBindingEffect(
                    controller = Unit,
                    owner = Unit,
                    target = target,
                    sessionKey = "session",
                    bind = { _, _ -> binds += 1 },
                    unbind = {},
                )
            },
        ) { settle ->
            settle()
            assertEquals(0, binds)

            target = Any()
            settle()
            assertEquals(1, binds)

            unrelated += 1
            settle()
            assertEquals(1, binds)
        }
    }

    /** Runs [content] in a bare composition (no UI) so effect keys can be observed directly. */
    private suspend fun TestScope.withComposition(
        content: @androidx.compose.runtime.Composable () -> Unit,
        block: suspend (settle: suspend () -> Unit) -> Unit,
    ) {
        val clock = BroadcastFrameClock()
        withContext(clock) {
            val recomposer = Recomposer(coroutineContext)
            val recomposeJob = launch { recomposer.runRecomposeAndApplyChanges() }
            val composition = Composition(UnitApplier(), recomposer)
            var frame = 0L
            val settle: suspend () -> Unit = {
                Snapshot.sendApplyNotifications()
                advanceUntilIdle()
                frame += 16_000_000L
                clock.sendFrame(frame)
                advanceUntilIdle()
            }
            try {
                composition.setContent(content)
                block(settle)
            } finally {
                composition.dispose()
                recomposer.cancel()
                recomposeJob.cancel()
            }
        }
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}
