package com.joeblau.flashpaper.core.design

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.inspector.WindowInspector
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.IdentityHashMap

/**
 * Extends [TouchVisualizerOverlay] to the activity's other windows, matching Apple's
 * `SensorVisualizerWindow`, which sees every touch in the app's window hierarchy.
 *
 * Compose dialogs and Material bottom sheets live in their own windows, so the overlay's pointer
 * modifier never sees their touches. While enabled and the host lifecycle is at least STARTED,
 * every dialog window of the host activity (found through [DialogWindowProvider]) is observed at
 * the [Window.Callback] level, without consuming events, and the same rings are drawn in that
 * window's overlay. Popups have no window object; see [visualizePopupTouches].
 */
@Composable
internal fun VisualizeDialogWindowTouches(enabled: Boolean) {
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(view, lifecycleOwner, enabled) {
        if (!enabled || view.isInEditMode) return@DisposableEffect onDispose {}
        val visualizer = DialogTouchVisualizer(view)
        fun sync(state: Lifecycle.State) {
            if (state.isAtLeast(Lifecycle.State.STARTED)) {
                visualizer.start()
            } else {
                visualizer.stop()
            }
        }
        val observer = LifecycleEventObserver { owner, _ ->
            sync(owner.lifecycle.currentState)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        sync(lifecycleOwner.lifecycle.currentState)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            visualizer.stop()
        }
    }
}

/** Whether an enclosing [TouchVisualizerOverlay] is on; read inside popups, which inherit locals. */
internal val LocalTouchVisualizerEnabled = compositionLocalOf { false }

private val observedPopupPointers = LinkedHashSet<TouchPointerBuffer>()

/**
 * Draws touch rings inside a Compose popup (DropdownMenu, Popup) while the visualizer is on.
 *
 * A popup is a bare view added to the WindowManager: it has no [Window] or [DialogWindowProvider],
 * and its root view exposes no public touch hook, so [VisualizeDialogWindowTouches] cannot see it.
 * Popup content does inherit composition locals, so every popup's content applies this modifier
 * (a source-guard test enforces it). Touches are observed on the Initial pass and never consumed.
 */
fun Modifier.visualizePopupTouches(): Modifier = composed {
    val enabled = LocalTouchVisualizerEnabled.current
    val pointerBuffer = remember { TouchPointerBuffer() }
    val pointerVersion = remember { mutableIntStateOf(0) }
    DisposableEffect(pointerBuffer, enabled) {
        if (enabled) observedPopupPointers += pointerBuffer
        onDispose { observedPopupPointers -= pointerBuffer }
    }
    touchRings(enabled, pointerBuffer, pointerVersion)
}

/** Test hook: pointers currently visualized in each popup observed by [visualizePopupTouches]. */
@VisibleForTesting
fun visualizedPopupTouchPointerCounts(): List<Int> = observedPopupPointers.map { it.count }

/** Test hook: pointers currently visualized in [window], or `null` when the window is not observed. */
@VisibleForTesting
fun visualizedTouchPointerCount(window: Window): Int? =
    (window.callback as? VisualizingWindowCallback)?.pointers?.count

private class DialogTouchVisualizer(private val hostView: View) {
    private val handler = Handler(Looper.getMainLooper())
    private val hostActivity = hostView.context.findActivity()
    private val observed = HashMap<Window, VisualizingWindowCallback>()
    private var started = false

    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { scan() }

    // A new dialog takes focus from the host window, which triggers an immediate scan; the periodic
    // scan also covers windows that never take focus and prunes dismissed ones.
    private val periodicScan = object : Runnable {
        override fun run() {
            scan()
            if (started) handler.postDelayed(this, SCAN_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        val observer = hostView.viewTreeObserver
        if (observer.isAlive) observer.addOnWindowFocusChangeListener(focusListener)
        periodicScan.run()
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(periodicScan)
        val observer = hostView.viewTreeObserver
        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(focusListener)
        observed.values.forEach { it.detach() }
        observed.clear()
    }

    private fun scan() {
        if (!started) return
        val iterator = observed.entries.iterator()
        while (iterator.hasNext()) {
            val (window, callback) = iterator.next()
            if (!window.decorView.isAttachedToWindow) {
                callback.detach()
                iterator.remove()
            }
        }
        val hostRoot = hostView.rootView
        for (root in runCatching { WindowInspector.getGlobalWindowViews() }.getOrDefault(emptyList())) {
            if (root === hostRoot || !root.isAttachedToWindow) continue
            val provider = root.findDialogWindowProvider() ?: continue
            if ((provider as View).context.findActivity() !== hostActivity) continue
            val window = provider.window
            if (window in observed || window.callback is VisualizingWindowCallback) continue
            val original = window.callback ?: continue
            observed[window] = VisualizingWindowCallback(window, original, hostView.resources.displayMetrics.density)
                .also { it.attach() }
        }
    }

    private companion object {
        const val SCAN_INTERVAL_MS = 250L
    }
}

private class VisualizingWindowCallback(
    private val window: Window,
    private val original: Window.Callback,
    density: Float,
) : Window.Callback by original {
    val pointers = TouchPointerBuffer()
    private val rings = TouchRingsDrawable(pointers, density)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        record(event)
        return original.dispatchTouchEvent(event)
    }

    private fun record(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pointers.clear()
            MotionEvent.ACTION_POINTER_UP -> pointers.remove(event.getPointerId(event.actionIndex).toLong())
            else -> for (index in 0 until event.pointerCount) {
                pointers.upsert(event.getPointerId(index).toLong(), event.getX(index), event.getY(index))
            }
        }
        val decor = window.decorView
        rings.setBounds(0, 0, decor.width, decor.height)
        rings.invalidateSelf()
    }

    fun attach() {
        window.callback = this
        window.decorView.overlay.add(rings)
    }

    fun detach() {
        if (window.callback === this) window.callback = original
        window.decorView.overlay.remove(rings)
        pointers.clear()
    }
}

private class TouchRingsDrawable(private val pointers: TouchPointerBuffer, density: Float) : Drawable() {
    private val outerRadius = 26f * density
    private val innerRadius = 11f * density
    private val outerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TouchOuterFillColor.toArgb() }
    private val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TouchOuterStrokeColor.toArgb()
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val innerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TouchInnerFillColor.toArgb() }

    override fun draw(canvas: Canvas) {
        for (i in 0 until pointers.count) {
            val x = pointers.xs[i]
            val y = pointers.ys[i]
            canvas.drawCircle(x, y, outerRadius, outerFill)
            canvas.drawCircle(x, y, outerRadius, outerStroke)
            canvas.drawCircle(x, y, innerRadius, innerFill)
        }
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private fun View.findDialogWindowProvider(): DialogWindowProvider? {
    if (this is DialogWindowProvider) return this
    if (this !is ViewGroup) return null
    for (index in 0 until childCount) {
        getChildAt(index).findDialogWindowProvider()?.let { return it }
    }
    return null
}

/**
 * Safely unwraps a [Context] / [ContextWrapper] chain to its hosting [Activity], returning `null`
 * if any wrapper has a `null` `baseContext` or if the chain forms a cycle.
 */
fun Context.findActivity(): Activity? {
    var current: Context? = this
    val visited = IdentityHashMap<Context, Boolean>(8)
    var depth = 0
    while (current != null && depth < MAX_CONTEXT_WRAPPER_DEPTH && visited.put(current, true) == null) {
        when (current) {
            is Activity -> return current
            is ContextWrapper -> current = current.baseContext
            else -> return null
        }
        depth += 1
    }
    return null
}

private const val MAX_CONTEXT_WRAPPER_DEPTH = 64
