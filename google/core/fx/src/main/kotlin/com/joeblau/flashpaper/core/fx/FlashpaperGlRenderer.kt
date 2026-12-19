package com.joeblau.flashpaper.core.fx

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

internal fun isGlEs3VersionSupported(reqGlEsVersion: Int): Boolean = reqGlEsVersion >= 0x0003_0000

internal fun deviceSupportsGlEs3(context: Context): Boolean = runCatching {
    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return@runCatching false
    isGlEs3VersionSupported(activityManager.deviceConfigurationInfo.reqGlEsVersion)
}.getOrDefault(false)

internal fun isTextureUploadSuccessful(textureId: Int, glError: Int): Boolean =
    textureId != 0 && glError == GLES30.GL_NO_ERROR

/** Minimal GL texture surface used by [uploadGlTexture], so upload failures can be faked in tests. */
internal interface GlTextureApi {
    fun genTexture(): Int
    fun bindTexture(textureId: Int)
    fun texParameter(name: Int, value: Int)
    fun texImage2D(bitmap: Bitmap)
    fun getError(): Int
    fun deleteTexture(textureId: Int)
}

internal object Gles30TextureApi : GlTextureApi {
    override fun genTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        return ids[0]
    }

    override fun bindTexture(textureId: Int) = GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)

    override fun texParameter(name: Int, value: Int) =
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, name, value)

    // GL_RGBA linear upload (no sRGB decode) matches Metal's `.SRGB = false`.
    override fun texImage2D(bitmap: Bitmap) = GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)

    override fun getError(): Int = GLES30.glGetError()

    override fun deleteTexture(textureId: Int) =
        GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
}

/** Upper bound on stale errors drained before an upload (a lost context can report forever). */
private const val MAX_STALE_GL_ERRORS: Int = 16

/**
 * Uploads [bitmap] into a new 2D texture. Returns `0` (after deleting the texture) when the upload
 * throws or reports a GL error. Errors left over from earlier calls are drained first so they are
 * not mistaken for an upload failure.
 */
internal fun uploadGlTexture(api: GlTextureApi, bitmap: Bitmap, wrapS: Int, wrapT: Int): Int {
    var drained = 0
    while (drained < MAX_STALE_GL_ERRORS && api.getError() != GLES30.GL_NO_ERROR) drained++
    val id = api.genTexture()
    if (id == 0) return 0
    api.bindTexture(id)
    api.texParameter(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
    api.texParameter(GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
    api.texParameter(GLES30.GL_TEXTURE_WRAP_S, wrapS)
    api.texParameter(GLES30.GL_TEXTURE_WRAP_T, wrapT)
    val uploadError = runCatching {
        api.texImage2D(bitmap)
        api.getError()
    }.getOrDefault(GLES30.GL_INVALID_OPERATION)
    api.bindTexture(0)
    if (!isTextureUploadSuccessful(id, uploadError)) {
        api.deleteTexture(id)
        return 0
    }
    return id
}

/**
 * Runs [release] on the GL thread and waits for it before [detachGlThread] (which, in
 * `GLSurfaceView.onDetachedFromWindow`, exits the GL thread and destroys the EGL context).
 * `GLThread` checks its exit flag before draining queued events, so anything queued after the
 * detach starts would never run; releasing first keeps the context current for the deletes.
 */
internal fun releaseOnGlThreadThenDetach(
    queueEvent: (Runnable) -> Unit,
    release: () -> Unit,
    detachGlThread: () -> Unit,
    awaitMillis: Long = GL_RELEASE_AWAIT_MILLIS,
): Boolean {
    val released = CountDownLatch(1)
    val queued = runCatching {
        queueEvent(
            Runnable {
                try {
                    release()
                } finally {
                    released.countDown()
                }
            },
        )
    }.isSuccess
    val completed = queued &&
        runCatching { released.await(awaitMillis, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    detachGlThread()
    return completed
}

internal const val GL_RELEASE_AWAIT_MILLIS: Long = 250L

internal fun applyGlDrawableSize(
    width: Int,
    height: Int,
    maxDrawableEdgePx: Int,
    setFixedSize: (Int, Int) -> Unit,
    setSizeFromLayout: () -> Unit,
) {
    if (width <= 0 || height <= 0) {
        setSizeFromLayout()
        return
    }
    val (scaledWidth, scaledHeight) = BurnChoreography.scaledDrawableSize(
        width,
        height,
        maxDrawableEdgePx,
    )
    if (scaledWidth != width || scaledHeight != height) {
        setFixedSize(scaledWidth, scaledHeight)
    } else {
        setSizeFromLayout()
    }
}

internal fun teardownGlRenderer(
    resume: () -> Unit,
    queueEvent: (() -> Unit) -> Unit,
    release: () -> Unit,
    post: (() -> Unit) -> Unit,
    pause: () -> Unit,
) {
    resume()
    queueEvent {
        release()
        post(pause)
    }
}

/**
 * OpenGL ES 3.0 hardware renderer matching `FlashpaperRenderer` in `FlashpaperLaunchView.swift`.
 *
 * Supports two modes:
 * 1. **Launch Sheet Burn** (`paperBitmap != null`, `cardSeed == null`):
 *    - Pass 1: fullscreen triangle (`BURN_VERTEX_GLSL` + `BURN_FRAGMENT_GLSL`), blending disabled.
 *    - Pass 2: 156 instanced ember billboards (`EMBER_VERTEX_GLSL` + `EMBER_FRAGMENT_GLSL`),
 *      premultiplied alpha blending (`GL_ONE`, `GL_ONE_MINUS_SRC_ALPHA`).
 * 2. **Card Dissolve Luminous Overlay** (`paperBitmap == null`, `cardSeed != null`):
 *    - Pass 1: fullscreen triangle (`BURN_VERTEX_GLSL` + `CARD_OVERLAY_FRAGMENT_GLSL`).
 *    - Pass 2: 156 instanced card-seeded embers (`EMBER_VERTEX_GLSL` + `EMBER_FRAGMENT_GLSL`).
 *
 * Also exposes [renderCardMrtPass] for offscreen FBO MRT rendering (`color(0)` = light,
 * `color(1)` = remaining mask, with Pass 2 writing only to `GL_COLOR_ATTACHMENT0`).
 */
class FlashpaperGlRenderer internal constructor(
    private val paperBitmap: Bitmap?,
    private val fireBitmap: Bitmap,
    private val cardSeed: Float?,
    private val onFirstFrameRendered: (() -> Unit)?,
    private val onGlFailure: (() -> Unit)?,
    private val textureApi: GlTextureApi,
    private val programLinker: (vertexSource: String, fragmentSource: String) -> Int,
) : GLSurfaceView.Renderer {

    constructor(
        paperBitmap: Bitmap?,
        fireBitmap: Bitmap,
        cardSeed: Float? = null,
        onFirstFrameRendered: (() -> Unit)? = null,
        onGlFailure: (() -> Unit)? = null,
    ) : this(
        paperBitmap = paperBitmap,
        fireBitmap = fireBitmap,
        cardSeed = cardSeed,
        onFirstFrameRendered = onFirstFrameRendered,
        onGlFailure = onGlFailure,
        textureApi = Gles30TextureApi,
        programLinker = ::linkProgram,
    )

    @Volatile
    private var currentTimeSec: Float = 0f
    private val firstFrameDispatched = AtomicBoolean(false)

    private val aspectOrSeed: Float = if (paperBitmap != null && cardSeed == null) {
        paperBitmap.width.toFloat() / paperBitmap.height.coerceAtLeast(1).toFloat()
    } else {
        -(cardSeed ?: BurnChoreography.CARD_SEED_MIN).coerceIn(
            BurnChoreography.CARD_SEED_MIN,
            BurnChoreography.CARD_SEED_MAX,
        )
    }

    private var burnProgram: Int = 0
    private var emberProgram: Int = 0
    private var paperTextureId: Int = 0
    private var fireTextureId: Int = 0
    private var emptyVaoId: Int = 0

    private var burnFrameLoc: Int = -1
    private var burnPaperLoc: Int = -1
    private var burnFireLoc: Int = -1
    private var emberFrameLoc: Int = -1

    // Cached MRT draw-buffer arrays and uniform locations (zero per-frame allocations/queries).
    private val mrtBothTargets = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1)
    private val mrtLightOnlyTarget = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private var cachedMrtProgram: Int = 0
    private var cachedMrtFrameLoc: Int = -1
    private var cachedMrtFireLoc: Int = -1

    private var viewportWidth: Int = 1
    private var viewportHeight: Int = 1
    private var initialized: Boolean = false

    val isLaunchMode: Boolean
        get() = paperBitmap != null && cardSeed == null

    fun setBurnTimeSeconds(timeSec: Float) {
        currentTimeSec = timeSec.coerceAtLeast(0f)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        release()
        firstFrameDispatched.set(false)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        val fragmentSource = if (isLaunchMode) {
            BurnShaderSource.BURN_FRAGMENT_GLSL
        } else {
            BurnShaderSource.CARD_OVERLAY_FRAGMENT_GLSL
        }

        burnProgram = programLinker(BurnShaderSource.BURN_VERTEX_GLSL, fragmentSource)
        emberProgram = programLinker(
            BurnShaderSource.EMBER_VERTEX_GLSL,
            BurnShaderSource.EMBER_FRAGMENT_GLSL,
        )
        if (burnProgram == 0 || emberProgram == 0) {
            release()
            onGlFailure?.invoke()
            return
        }

        burnFrameLoc = GLES30.glGetUniformLocation(burnProgram, "uFrame")
        burnPaperLoc = GLES30.glGetUniformLocation(burnProgram, "uPaper")
        burnFireLoc = GLES30.glGetUniformLocation(burnProgram, "uFire")
        emberFrameLoc = GLES30.glGetUniformLocation(emberProgram, "uFrame")

        // Hoist static sampler unit bindings once per program lifetime.
        GLES30.glUseProgram(burnProgram)
        if (isLaunchMode && burnPaperLoc >= 0) {
            GLES30.glUniform1i(burnPaperLoc, 0)
        }
        if (burnFireLoc >= 0) {
            GLES30.glUniform1i(burnFireLoc, 1)
        }
        GLES30.glUseProgram(0)

        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        emptyVaoId = vaos[0]

        paperBitmap?.let { bmp ->
            paperTextureId = uploadGlTexture(
                api = textureApi,
                bitmap = bmp,
                wrapS = GLES30.GL_CLAMP_TO_EDGE,
                wrapT = GLES30.GL_CLAMP_TO_EDGE,
            )
        }
        fireTextureId = uploadGlTexture(
            api = textureApi,
            bitmap = fireBitmap,
            wrapS = GLES30.GL_MIRRORED_REPEAT,
            wrapT = GLES30.GL_CLAMP_TO_EDGE,
        )

        initialized = fireTextureId != 0 && (!isLaunchMode || paperTextureId != 0)
        if (!initialized) {
            release()
            onGlFailure?.invoke()
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        // Explicit clear at frame start avoids TBDR tile-load memory reads on mobile GPUs.
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (!initialized) {
            return
        }

        val timeSec = currentTimeSec

        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES30.glBindVertexArray(emptyVaoId)

        // Pass 1: fullscreen triangle burn sheet or card flame trail (blending disabled).
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(burnProgram)
        GLES30.glUniform4f(
            burnFrameLoc,
            viewportWidth.toFloat(),
            viewportHeight.toFloat(),
            timeSec,
            aspectOrSeed,
        )
        if (isLaunchMode && paperTextureId != 0 && burnPaperLoc >= 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, paperTextureId)
        }
        if (burnFireLoc >= 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fireTextureId)
        }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Pass 2: 156 hardware-instanced ember billboards with premultiplied alpha blending.
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(emberProgram)
        GLES30.glUniform4f(
            emberFrameLoc,
            viewportWidth.toFloat(),
            viewportHeight.toFloat(),
            timeSec,
            aspectOrSeed,
        )
        GLES30.glDrawArraysInstanced(
            GLES30.GL_TRIANGLE_STRIP,
            0,
            4,
            BurnChoreography.EMBER_INSTANCE_COUNT,
        )

        GLES30.glBindVertexArray(0)

        if (firstFrameDispatched.compareAndSet(false, true)) {
            onFirstFrameRendered?.invoke()
        }
    }

    /**
     * Executes a single-pass MRT card dissolve into an active FBO with `GL_COLOR_ATTACHMENT0`
     * (luminous flame overlay) and `GL_COLOR_ATTACHMENT1` (remaining alpha mask), then restricts
     * Pass 2 (`embers`) to `GL_COLOR_ATTACHMENT0` only so embers never alter the live mask.
     */
    fun renderCardMrtPass(
        mrtProgram: Int,
        width: Int,
        height: Int,
        timeSec: Float,
        seed: Float,
    ) {
        if (!initialized || mrtProgram == 0) return
        val safeSeed = seed.coerceIn(BurnChoreography.CARD_SEED_MIN, BurnChoreography.CARD_SEED_MAX)
        GLES30.glViewport(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
        GLES30.glBindVertexArray(emptyVaoId)

        GLES30.glDrawBuffers(2, mrtBothTargets, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(mrtProgram)
        if (mrtProgram != cachedMrtProgram) {
            cachedMrtProgram = mrtProgram
            cachedMrtFrameLoc = GLES30.glGetUniformLocation(mrtProgram, "uFrame")
            cachedMrtFireLoc = GLES30.glGetUniformLocation(mrtProgram, "uFire")
            if (cachedMrtFireLoc >= 0) {
                GLES30.glUniform1i(cachedMrtFireLoc, 1)
            }
        }
        GLES30.glUniform4f(
            cachedMrtFrameLoc,
            width.toFloat(),
            height.toFloat(),
            timeSec,
            -safeSeed,
        )
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fireTextureId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Embers write ONLY to light target (color(0)), leaving mask (color(1)) untouched.
        GLES30.glDrawBuffers(1, mrtLightOnlyTarget, 0)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(emberProgram)
        GLES30.glUniform4f(
            emberFrameLoc,
            width.toFloat(),
            height.toFloat(),
            timeSec,
            -safeSeed,
        )
        GLES30.glDrawArraysInstanced(
            GLES30.GL_TRIANGLE_STRIP,
            0,
            4,
            BurnChoreography.EMBER_INSTANCE_COUNT,
        )
        GLES30.glBindVertexArray(0)
    }

    fun release() {
        initialized = false
        cachedMrtProgram = 0
        cachedMrtFrameLoc = -1
        cachedMrtFireLoc = -1
        if (burnProgram != 0) {
            GLES30.glDeleteProgram(burnProgram)
            burnProgram = 0
        }
        if (emberProgram != 0) {
            GLES30.glDeleteProgram(emberProgram)
            emberProgram = 0
        }
        if (paperTextureId != 0) {
            textureApi.deleteTexture(paperTextureId)
            paperTextureId = 0
        }
        if (fireTextureId != 0) {
            textureApi.deleteTexture(fireTextureId)
            fireTextureId = 0
        }
        if (emptyVaoId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(emptyVaoId), 0)
            emptyVaoId = 0
        }
    }

    companion object {
        fun compileShader(type: Int, source: String): Int {
            val shader = GLES30.glCreateShader(type)
            if (shader == 0) return 0
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val status = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                GLES30.glDeleteShader(shader)
                return 0
            }
            return shader
        }

        fun linkProgram(vertexSource: String, fragmentSource: String): Int {
            val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
            if (vertexShader == 0) return 0
            val fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
            if (fragmentShader == 0) {
                GLES30.glDeleteShader(vertexShader)
                return 0
            }
            val program = GLES30.glCreateProgram()
            if (program == 0) {
                GLES30.glDeleteShader(vertexShader)
                GLES30.glDeleteShader(fragmentShader)
                return 0
            }
            GLES30.glAttachShader(program, vertexShader)
            GLES30.glAttachShader(program, fragmentShader)
            GLES30.glLinkProgram(program)
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)

            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                GLES30.glDeleteProgram(program)
                return 0
            }
            return program
        }
    }
}

/**
 * Translucent OpenGL ES 3.0 `GLSurfaceView` used on Android 10-12 (API 29-32) to render
 * `Flashpaper.metal` shaders with hardware-instanced 156-spark ember billboards cleanly over
 * live Compose content.
 */
class FlashpaperGlSurfaceView internal constructor(
    context: Context,
    val burnRenderer: FlashpaperGlRenderer,
    private val maxDrawableEdgePx: Int,
) : GLSurfaceView(context) {

    constructor(
        context: Context,
        paperBitmap: Bitmap?,
        fireBitmap: Bitmap,
        cardSeed: Float? = null,
        maxDrawableEdgePx: Int = if (paperBitmap != null) {
            BurnChoreography.LAUNCH_MAX_DRAWABLE_EDGE_PX
        } else {
            BurnChoreography.CARD_MAX_DRAWABLE_EDGE_PX
        },
        onFirstFrameRendered: (() -> Unit)? = null,
        onGlFailure: (() -> Unit)? = null,
    ) : this(
        context = context,
        burnRenderer = FlashpaperGlRenderer(
            paperBitmap = paperBitmap,
            fireBitmap = fireBitmap,
            cardSeed = cardSeed,
            onFirstFrameRendered = onFirstFrameRendered,
            onGlFailure = onGlFailure,
        ),
        maxDrawableEdgePx = maxDrawableEdgePx,
    )

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setZOrderOnTop(true)
        setRenderer(burnRenderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyGlDrawableSize(
            width = w,
            height = h,
            maxDrawableEdgePx = maxDrawableEdgePx,
            setFixedSize = holder::setFixedSize,
            setSizeFromLayout = holder::setSizeFromLayout,
        )
    }

    fun renderAt(burnTimeSec: Float) {
        burnRenderer.setBurnTimeSeconds(burnTimeSec)
        requestRender()
    }

    override fun onDetachedFromWindow() {
        // Delete programs, textures, and the VAO on the GL thread while its context is still
        // current; the super call then exits the GL thread and destroys the context.
        releaseOnGlThreadThenDetach(
            queueEvent = ::queueEvent,
            release = burnRenderer::release,
            detachGlThread = { super.onDetachedFromWindow() },
        )
    }

    fun releaseRenderer() {
        teardownGlRenderer(
            resume = ::onResume,
            queueEvent = { event -> queueEvent { event() } },
            release = burnRenderer::release,
            post = { action -> post { action() } },
            pause = ::onPause,
        )
    }
}
