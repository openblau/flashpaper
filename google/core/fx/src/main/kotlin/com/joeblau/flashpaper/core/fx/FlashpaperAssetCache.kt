package com.joeblau.flashpaper.core.fx

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Process-scoped cache shared across launch burn and Playback card dissolve sessions:
 * - Decodes `textures/Fire.png` once per process off the main thread.
 * - Reuses the `Fire.png` [BitmapShader] and pre-compiles AGSL [RuntimeShader] instances with
 *   static texture/size uniforms (`uFire`, `uFireSize`, `uPaper`, `uPaperSize`) bound once
 *   off-frame-0 so frame 0 never stalls on SkSL parsing or asset decode.
 * - Pre-bakes a 32×32 soft radial ember glow bitmap sprite for zero-allocation spark rendering.
 */
internal object FlashpaperAssetCache {
    private const val EMBER_SPRITE_SIZE: Int = 32

    private val assetLock = Any()
    private val shaderLock = Any()

    @Volatile
    var cachedFireBitmap: Bitmap? = null
        private set

    private var cachedFireShaderBitmap: Bitmap? = null
    private var cachedFireShader: BitmapShader? = null

    private var cachedCardFireBitmap: Bitmap? = null
    private var cachedCardShader: RuntimeShader? = null

    private var cachedLaunchPaperBitmap: Bitmap? = null
    private var cachedLaunchFireBitmap: Bitmap? = null
    private var cachedLaunchShader: RuntimeShader? = null

    @Volatile
    private var cachedEmberSprite: Bitmap? = null

    @Volatile
    private var emberSpriteAttempted: Boolean = false

    suspend fun getOrLoadFireBitmap(context: Context): Bitmap? {
        cachedFireBitmap?.takeIf { !it.isRecycled }?.let { return it }
        val decoded = loadAssetBitmap(context.applicationContext ?: context, FlashpaperAssetPaths.FIRE_TEXTURE)
            ?: return null
        synchronized(assetLock) {
            val existing = cachedFireBitmap
            if (existing != null && !existing.isRecycled) {
                return existing
            }
            cachedFireBitmap = decoded
            return decoded
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun getOrCreateFireShader(fireBitmap: Bitmap): BitmapShader = synchronized(shaderLock) {
        val existing = cachedFireShader
        if (existing != null && cachedFireShaderBitmap === fireBitmap) {
            return existing
        }
        val created = BitmapShader(fireBitmap, Shader.TileMode.MIRROR, Shader.TileMode.CLAMP).apply {
            filterMode = BitmapShader.FILTER_MODE_LINEAR
        }
        cachedFireShaderBitmap = fireBitmap
        cachedFireShader = created
        created
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    suspend fun warmCardDissolveShader(fireBitmap: Bitmap): RuntimeShader? =
        withContext(Dispatchers.Default) {
            runCatching { getOrCreateCardDissolveShader(fireBitmap) }.getOrNull()
        }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun getOrCreateCardDissolveShader(fireBitmap: Bitmap): RuntimeShader = synchronized(shaderLock) {
        val existing = cachedCardShader
        if (existing != null && cachedCardFireBitmap === fireBitmap) {
            return existing
        }
        val fireShader = getOrCreateFireShader(fireBitmap)
        val created = RuntimeShader(BurnShaderSource.CARD_DISSOLVE_AGSL).apply {
            setInputShader("uFire", fireShader)
            setFloatUniform("uFireSize", fireBitmap.width.toFloat(), fireBitmap.height.toFloat())
        }
        cachedCardFireBitmap = fireBitmap
        cachedCardShader = created
        created
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    suspend fun prepareLaunchBurnShader(
        paperBitmap: Bitmap,
        fireBitmap: Bitmap,
    ): RuntimeShader? = withContext(Dispatchers.Default) {
        runCatching { getOrCreateLaunchBurnShader(paperBitmap, fireBitmap) }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun getOrCreateLaunchBurnShader(
        paperBitmap: Bitmap,
        fireBitmap: Bitmap,
    ): RuntimeShader = synchronized(shaderLock) {
        val existing = cachedLaunchShader
        if (existing != null &&
            cachedLaunchPaperBitmap === paperBitmap &&
            cachedLaunchFireBitmap === fireBitmap
        ) {
            return existing
        }
        val paperShader = BitmapShader(paperBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            filterMode = BitmapShader.FILTER_MODE_LINEAR
        }
        val fireShader = getOrCreateFireShader(fireBitmap)
        val created = RuntimeShader(BurnShaderSource.LAUNCH_BURN_AGSL).apply {
            setInputShader("uPaper", paperShader)
            setInputShader("uFire", fireShader)
            setFloatUniform("uPaperSize", paperBitmap.width.toFloat(), paperBitmap.height.toFloat())
            setFloatUniform("uFireSize", fireBitmap.width.toFloat(), fireBitmap.height.toFloat())
        }
        cachedLaunchPaperBitmap = paperBitmap
        cachedLaunchFireBitmap = fireBitmap
        cachedLaunchShader = created
        created
    }

    /**
     * Returns a pre-baked 32×32 ARGB_8888 radial ember glow bitmap matching `EMBER_FRAGMENT_GLSL`
     * (`exp(-r2 * 90)` hot white-gold core + `exp(-r2 * 10) * 0.48` crimson-orange halo).
     */
    fun getEmberGlowSprite(): Bitmap? {
        cachedEmberSprite?.takeIf { !it.isRecycled }?.let { return it }
        if (emberSpriteAttempted) return null
        synchronized(assetLock) {
            cachedEmberSprite?.takeIf { !it.isRecycled }?.let { return it }
            if (emberSpriteAttempted) return null
            emberSpriteAttempted = true
            val created = runCatching { buildEmberGlowSprite(EMBER_SPRITE_SIZE) }.getOrNull()
            cachedEmberSprite = created
            return created
        }
    }

    private fun buildEmberGlowSprite(size: Int): Bitmap {
        val pixels = IntArray(size * size)
        val invHalf = 2.0 / size.toDouble()
        for (py in 0 until size) {
            val ny = (py + 0.5) * invHalf - 1.0
            val ny2 = ny * ny
            val rowOffset = py * size
            for (px in 0 until size) {
                val nx = (px + 0.5) * invHalf - 1.0
                val r2 = nx * nx + ny2
                if (r2 >= 1.0) {
                    pixels[rowOffset + px] = 0
                    continue
                }
                val core = exp(-r2 * 90.0)
                val glow = exp(-r2 * 10.0) * 0.48
                val alpha = (core * 1.8 + glow * 0.6).coerceIn(0.0, 1.0)
                if (alpha <= 1e-4) {
                    pixels[rowOffset + px] = 0
                    continue
                }
                val premulR = (2.1 * core + 1.0 * glow).coerceIn(0.0, 1.0)
                val premulG = (1.12 * core + 0.18 * glow).coerceIn(0.0, 1.0)
                val premulB = (0.31 * core + 0.014 * glow).coerceIn(0.0, 1.0)
                val r = ((premulR / alpha).coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
                val g = ((premulG / alpha).coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
                val b = ((premulB / alpha).coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
                val a = (alpha * 255.0).roundToInt().coerceIn(0, 255)
                pixels[rowOffset + px] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}

/**
 * Caches a precomputed [EmberField] keyed by aspect ratio so draw frames incur zero rebuilds or
 * allocations when viewport dimensions remain constant.
 */
internal class EmberFieldHolder(
    private val seed: Float,
    private val count: Int = BurnChoreography.EMBER_INSTANCE_COUNT,
    private val cardMode: Boolean,
) {
    private var cachedAspect: Float = Float.NaN
    private var cachedField: EmberField? = null

    fun getOrBuild(aspect: Float): EmberField {
        val existing = cachedField
        if (existing != null && abs(cachedAspect - aspect) < 1e-4f) {
            return existing
        }
        val built = EmberField(seed = seed, count = count, aspect = aspect, cardMode = cardMode)
        cachedAspect = aspect
        cachedField = built
        return built
    }
}

/**
 * Zero-allocation ember renderer backed by [EmberField.forEachActive] and a pre-baked 32×32
 * soft radial glow sprite bitmap (with a single pre-allocated native [Paint] and [RectF]).
 */
internal class EmberSpriteDrawer {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect(0, 0, 32, 32)
    private val dstRect = RectF()

    fun draw(
        drawScope: DrawScope,
        field: EmberField,
        progress: Float,
    ) {
        val width = drawScope.size.width
        val height = drawScope.size.height
        if (width <= 0f || height <= 0f) return
        val nativeCanvas = drawScope.drawContext.canvas.nativeCanvas
        val sprite = FlashpaperAssetCache.getEmberGlowSprite()

        field.forEachActive(progress = progress, widthPx = width, heightPx = height) { x, y, radiusPx, stretch, angleDeg, alpha, _ ->
            val halfW = radiusPx * 1.55f
            val halfH = radiusPx * 2.30f * stretch
            nativeCanvas.save()
            nativeCanvas.translate(x, y)
            nativeCanvas.rotate(angleDeg)
            if (sprite != null) {
                paint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
                dstRect.set(-halfW, -halfH, halfW, halfH)
                nativeCanvas.drawBitmap(sprite, srcRect, dstRect, paint)
            } else {
                paint.color = 0xFFFF7A12.toInt()
                paint.alpha = (alpha * 220f).roundToInt().coerceIn(0, 255)
                dstRect.set(-halfW * 0.6f, -halfH * 0.6f, halfW * 0.6f, halfH * 0.6f)
                nativeCanvas.drawOval(dstRect, paint)
            }
            nativeCanvas.restore()
        }
    }
}

/** Non-snapshot reference holder for [FlashpaperGlSurfaceView] to prevent Compose invalidations. */
internal class GlSurfaceViewHolder {
    var view: FlashpaperGlSurfaceView? = null
}
