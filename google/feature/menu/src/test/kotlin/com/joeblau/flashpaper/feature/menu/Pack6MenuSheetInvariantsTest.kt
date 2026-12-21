package com.joeblau.flashpaper.feature.menu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pack 6 Menu sheet invariants covering F067:
 * - Single-commit lock prevents double-tapping rows or Cancel during sheet hide animation.
 * - Cancelling hide() via external dismiss (scrim/Back/drag) never commits the previously tapped row.
 * - Interrupted hide() that leaves the sheet open (dragged back up) unlocks cleanly without committing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Pack6MenuSheetInvariantsTest {

    @Test
    fun singleCommitSheetController_blocksSecondRowAndCancelDuringHide() = runTest {
        val controller = SingleCommitSheetController()
        val hideGate = CompletableDeferred<Unit>()
        val committed = mutableListOf<String>()

        assertFalse(controller.isLocked)
        val firstAccepted = controller.commit(
            scope = this,
            hide = { hideGate.await() },
            isHidden = { true },
            onCommitted = { committed += "ALL" },
        )
        assertTrue(firstAccepted)
        assertTrue(controller.isLocked)

        // Rapid second row tap and Cancel tap while hiding must be rejected.
        val secondAccepted = controller.commit(
            scope = this,
            hide = {},
            onCommitted = { committed += "ONE_WEEK" },
        )
        val cancelAccepted = controller.commit(
            scope = this,
            hide = {},
            onCommitted = { committed += "CANCEL" },
        )
        assertFalse(secondAccepted)
        assertFalse(cancelAccepted)

        runCurrent()
        assertTrue("Callback must wait until hide() completes", committed.isEmpty())

        hideGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("ALL"), committed)
        assertEquals(SingleCommitSheetController.State.COMMITTED, controller.state)
    }

    @Test
    fun singleCommitSheetController_externalDismissMidHideCancelsAndNeverCommits() = runTest {
        val controller = SingleCommitSheetController()
        val hideGate = CompletableDeferred<Unit>()
        var flushCalls = 0
        var dismissCalls = 0

        assertTrue(
            controller.commit(
                scope = this,
                hide = { hideGate.await() },
                isHidden = { true },
                onCommitted = { flushCalls += 1 },
            ),
        )
        runCurrent()

        // Scrim tap / Back press / swipe-dismiss during hide animation.
        controller.dismissFromOutside { dismissCalls += 1 }
        hideGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("Cancelled row tap must never commit destructive flush", 0, flushCalls)
        assertEquals("External dismiss fires exactly once", 1, dismissCalls)
        assertEquals(SingleCommitSheetController.State.DISMISSED, controller.state)

        // Duplicate dismiss call is a no-op.
        controller.dismissFromOutside { dismissCalls += 1 }
        assertEquals(1, dismissCalls)
    }

    @Test
    fun singleCommitSheetController_dragBackOpenUnlocksWithoutCommitting() = runTest {
        val controller = SingleCommitSheetController()
        var committed = 0

        assertTrue(
            controller.commit(
                scope = this,
                hide = { throw CancellationException("User dragged sheet back open") },
                isHidden = { false },
                onCommitted = { committed += 1 },
            ),
        )
        advanceUntilIdle()

        assertEquals(0, committed)
        assertFalse("Sheet remaining visible after cancelled hide must unlock", controller.isLocked)
        assertEquals(SingleCommitSheetController.State.IDLE, controller.state)

        // Subsequent tap commits cleanly once hide completes normally.
        assertTrue(
            controller.commit(
                scope = this,
                hide = {},
                isHidden = { true },
                onCommitted = { committed += 1 },
            ),
        )
        advanceUntilIdle()
        assertEquals(1, committed)
        assertEquals(SingleCommitSheetController.State.COMMITTED, controller.state)
    }
}
