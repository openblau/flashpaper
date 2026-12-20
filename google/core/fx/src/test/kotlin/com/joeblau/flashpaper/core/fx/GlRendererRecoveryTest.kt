package com.joeblau.flashpaper.core.fx

import android.app.Activity
import android.graphics.Bitmap
import android.opengl.GLES30
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class GlRendererRecoveryTest {

    // -------------------------------------------------------------------------
    // C0419: texture upload failures delete the texture and fall back
    // -------------------------------------------------------------------------

    @Test
    fun uploadErrorDeletesTextureAndReturnsZero() {
        val api = FakeTextureApi(uploadErrors = mutableListOf(GLES30.GL_OUT_OF_MEMORY))
        val id = uploadGlTexture(api, bitmap(), GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_CLAMP_TO_EDGE)
        assertEquals(0, id)
        assertEquals(listOf(1), api.deleted)
    }

    @Test
    fun uploadExceptionDeletesTextureAndReturnsZero() {
        val api = FakeTextureApi(throwOnUpload = true)
        val id = uploadGlTexture(api, bitmap(), GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_CLAMP_TO_EDGE)
        assertEquals(0, id)
        assertEquals(listOf(1), api.deleted)
    }

    @Test
    fun staleErrorFromEarlierCallIsDrainedBeforeUpload() {
        val api = FakeTextureApi().apply { pendingErrors += GLES30.GL_INVALID_ENUM }
        val id = uploadGlTexture(api, bitmap(), GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_CLAMP_TO_EDGE)
        assertEquals(1, id)
        assertTrue(api.deleted.isEmpty())
    }

    @Test
    fun rendererReportsGlFailureAndReleasesEverythingWhenFireUploadFails() {
        // Paper upload succeeds (id 1); fire upload (id 2) reports GL_OUT_OF_MEMORY.
        val api = FakeTextureApi(uploadErrors = mutableListOf(GLES30.GL_NO_ERROR, GLES30.GL_OUT_OF_MEMORY))
        var failures = 0
        var firstFrames = 0
        val renderer = FlashpaperGlRenderer(
            paperBitmap = bitmap(),
            fireBitmap = bitmap(),
            cardSeed = null,
            onFirstFrameRendered = { firstFrames += 1 },
            onGlFailure = { failures += 1 },
            textureApi = api,
            programLinker = linkerReturningValidPrograms(),
        )

        renderer.onSurfaceCreated(null, null)
        renderer.onDrawFrame(null)

        assertEquals(1, failures)
        assertEquals("failed fire texture and the paper texture are both deleted", listOf(2, 1), api.deleted)
        assertEquals("an uninitialized renderer never reports a first frame", 0, firstFrames)
    }

    @Test
    fun rendererInitializesAndDrawsWhenUploadsSucceed() {
        val api = FakeTextureApi()
        var failures = 0
        var firstFrames = 0
        val renderer = FlashpaperGlRenderer(
            paperBitmap = null,
            fireBitmap = bitmap(),
            cardSeed = 42f,
            onFirstFrameRendered = { firstFrames += 1 },
            onGlFailure = { failures += 1 },
            textureApi = api,
            programLinker = linkerReturningValidPrograms(),
        )

        renderer.onSurfaceCreated(null, null)
        renderer.onDrawFrame(null)
        renderer.onDrawFrame(null)

        assertEquals(0, failures)
        assertEquals(1, firstFrames)
        assertTrue(api.deleted.isEmpty())
        renderer.release()
        assertEquals(listOf(1), api.deleted)
    }

    // -------------------------------------------------------------------------
    // C0422: release runs on the GL thread before the context is destroyed on detach
    // -------------------------------------------------------------------------

    @Test
    fun detachReleasesOnGlThreadBeforeContextDestruction() {
        val glThread = FakeGlThread()
        val releaseThreads = CopyOnWriteArrayList<Thread>()

        val completed = releaseOnGlThreadThenDetach(
            queueEvent = glThread::queueEvent,
            release = {
                releaseThreads += Thread.currentThread()
                glThread.log += "release"
            },
            detachGlThread = glThread::requestExitAndWait,
        )

        assertTrue(completed)
        assertEquals(listOf("release", "destroyContext"), glThread.log)
        assertEquals(listOf(glThread.thread), releaseThreads)
    }

    @Test
    fun eventQueuedAfterDetachStartsNeverRunsOnTheGlThread() {
        // Models why release cannot wait for DisposableEffect.onDispose: once the GL thread is
        // asked to exit it drops queued events, matching GLSurfaceView.GLThread.guardedRun.
        val glThread = FakeGlThread()
        glThread.requestExitAndWait()
        glThread.queueEvent(Runnable { glThread.log += "release" })
        Thread.sleep(20)
        assertEquals(listOf("destroyContext"), glThread.log)
    }

    @Test
    fun deadGlThreadStillDetachesAfterBoundedWait() {
        var detached = false
        val completed = releaseOnGlThreadThenDetach(
            queueEvent = { /* GL thread gone: event is never run */ },
            release = { error("must not run") },
            detachGlThread = { detached = true },
            awaitMillis = 20,
        )
        assertFalse(completed)
        assertTrue(detached)
    }

    @Test
    fun surfaceViewDetachReleasesRendererOnItsGlThreadBeforeExitingIt() {
        // Drives the real FlashpaperGlSurfaceView.onDetachedFromWindow override (not only the
        // helper): removing the view must delete the renderer's GL objects on the view's own
        // GL thread, and finish doing so before the super call exits that thread.
        val api = FakeTextureApi()
        val renderer = FlashpaperGlRenderer(
            paperBitmap = null,
            fireBitmap = bitmap(),
            cardSeed = 42f,
            onFirstFrameRendered = null,
            onGlFailure = null,
            textureApi = api,
            programLinker = linkerReturningValidPrograms(),
        )
        renderer.onSurfaceCreated(null, null)
        assertTrue(api.deleted.isEmpty())

        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        activity.setContentView(container)
        val view = FlashpaperGlSurfaceView(
            context = activity,
            burnRenderer = renderer,
            maxDrawableEdgePx = BurnChoreography.CARD_MAX_DRAWABLE_EDGE_PX,
        )
        container.addView(view)
        assertTrue(view.isAttachedToWindow)

        container.removeView(view)

        assertEquals("fire texture released by the detach itself", listOf(1), api.deleted)
        val releaseThread = api.deleteThreads.single()
        assertNotSame("release must run on the GL thread", Thread.currentThread(), releaseThread)
        assertTrue(releaseThread.name, releaseThread.name.startsWith("GLThread"))
        assertFalse("super.onDetachedFromWindow exits the GL thread after release", releaseThread.isAlive)
    }

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    private fun bitmap(): Bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    private fun linkerReturningValidPrograms(): (String, String) -> Int {
        var next = 100
        return { _, _ -> next++ }
    }

    private class FakeTextureApi(
        private val uploadErrors: MutableList<Int> = mutableListOf(),
        private val throwOnUpload: Boolean = false,
    ) : GlTextureApi {
        private var nextId = 1
        val pendingErrors = ArrayDeque<Int>()
        val deleted = CopyOnWriteArrayList<Int>()
        val deleteThreads = CopyOnWriteArrayList<Thread>()

        override fun genTexture(): Int = nextId++
        override fun bindTexture(textureId: Int) = Unit
        override fun texParameter(name: Int, value: Int) = Unit
        override fun texImage2D(bitmap: Bitmap) {
            if (throwOnUpload) throw IllegalArgumentException("synthetic upload failure")
            val error = uploadErrors.removeFirstOrNull() ?: GLES30.GL_NO_ERROR
            if (error != GLES30.GL_NO_ERROR) pendingErrors += error
        }
        override fun getError(): Int = pendingErrors.removeFirstOrNull() ?: GLES30.GL_NO_ERROR
        override fun deleteTexture(textureId: Int) {
            deleteThreads += Thread.currentThread()
            deleted += textureId
        }
    }

    /**
     * Mirrors `GLSurfaceView.GLThread`: the loop checks its exit flag before draining queued
     * events, and destroys the EGL context on the way out.
     */
    private class FakeGlThread {
        private val lock = Object()
        private val queue = ArrayDeque<Runnable>()
        private var shouldExit = false
        val log = CopyOnWriteArrayList<String>()
        val thread = Thread(::loop, "FakeGLThread").apply { start() }

        private fun loop() {
            while (true) {
                val event = synchronized(lock) {
                    var next: Runnable? = null
                    while (next == null) {
                        if (shouldExit) break
                        next = queue.removeFirstOrNull()
                        if (next == null) lock.wait()
                    }
                    next
                }
                if (event == null) {
                    log += "destroyContext"
                    return
                }
                event.run()
            }
        }

        fun queueEvent(event: Runnable) {
            synchronized(lock) {
                queue += event
                lock.notifyAll()
            }
        }

        fun requestExitAndWait() {
            synchronized(lock) {
                shouldExit = true
                lock.notifyAll()
            }
            thread.join(2_000)
        }
    }
}
