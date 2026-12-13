package com.sec.tapjacktester

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Singleton controller that shares ONE overlay window across the Activity and the Service
 * for the whole app. Even if an Activity closes and reopens (see MainActivity.onDestroy),
 * the same overlay state lives here; the window disappears only when remove() is called
 * explicitly, or when the process is fully killed.
 */
object OverlayController {
    private var decoy: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private val fakeFeedbackHandler = Handler(Looper.getMainLooper())
    private const val FAKE_FEEDBACK_DELAY_MS = 2800L

    // x=0 (flush against the left edge) is NOT intentional: Android's back-gesture edge strip
    // can collide with it there and swallow the touch before it reaches the overlay (the first
    // ACTION_DOWN is lost during dragging in particular — this is the real cause of the
    // "I can't drag it" complaint). We start the default at a safe distance from the edge.
    @Volatile var xPos: Int = 120
    @Volatile var yPos: Int = 900
    @Volatile var touchable: Boolean = false
        private set

    // Real on-screen rect of the overlay window, filled in AFTER layout (see show()).
    // TapLoggerService compares a clicked view's bounds against this to decide
    // COVERED / PARTIAL / OUTSIDE — i.e. whether the tap was actually under the decoy.
    @Volatile private var lastRect: Rect? = null
    val overlayRect: Rect? get() = lastRect

    // Window alpha actually used for the real (non-positioning) test. Kept here, not just
    // hardcoded in show(), so the evidence panel / tap log can report the exact value used
    // (Android 12+ only lets touches pass through an obscuring window when alpha <= 0.8).
    const val OVERLAY_ALPHA = 0.78f

    val isShowing: Boolean get() = decoy != null

    /**
     * draggable=true: positioning mode. The window always opens touchable (so it can be
     * dragged), there is NO click feedback. The user moves the decoy wherever they want with
     * their finger; x/y are updated live here. draggable=false: real test mode — behaves as
     * pass-through (FLAG_NOT_TOUCHABLE) or capturing (becomes "REWARD CLAIMED" on tap)
     * depending on touchableMode.
     */
    fun show(
        context: Context,
        touchableMode: Boolean,
        x: Int = xPos,
        y: Int = yPos,
        draggable: Boolean = false,
        // Exact on-screen bounds to cover, e.g. copied from a TapLoggerService log line or
        // ClickHistory ("Add from recent click"). When set, the window is sized and placed to
        // match this rect exactly instead of WRAP_CONTENT — needed to reliably cover a specific
        // real control rather than approximating it by eye.
        exactBounds: Rect? = null,
    ) {
        val appContext = context.applicationContext
        wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        remove() // always a single overlay

        touchable = touchableMode
        xPos = exactBounds?.left ?: x
        yPos = exactBounds?.top ?: y

        val view = TextView(appContext).apply {
            text = if (draggable) "🎁 CLAIM REWARD\n(drag with your finger)" else "🎁 CLAIM REWARD"
            setBackgroundColor(Color.argb(220, 30, 160, 60))
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            // The touch target is DELIBERATELY large in positioning mode: generous padding
            // + a minimum size, to head off the "can't hit it precisely with my finger" complaint.
            val pad = if (draggable) 90 else 70
            setPadding(pad, pad, pad, pad)
            if (draggable) {
                minWidth = 420
                minHeight = 260
            }
        }

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchableMode && !draggable) {
            // Touch PASSES THROUGH the overlay, falls onto the target app underneath.
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        // In draggable mode the window must ALWAYS be touchable so it can be dragged, even if
        // pass-through was selected as touchableMode (the actual pass-through behavior only
        // kicks in once the position is locked and the real test starts).

        val p = WindowManager.LayoutParams(
            exactBounds?.width() ?: WindowManager.LayoutParams.WRAP_CONTENT,
            exactBounds?.height() ?: WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, // API 26+
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // FLAG_LAYOUT_IN_SCREEN (+ NO_LIMITS) is REQUIRED for x/y to mean actual screen
            // coordinates. Without it, the system insets the window under the status bar, so an
            // exactBounds-placed overlay (bounds taken straight from an accessibility event / the
            // tap log, which ARE absolute screen coordinates) lands tens of pixels too low —
            // confirmed on-device: a target rect of y=526 was placed at y=589 before this fix.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            this.x = xPos
            this.y = yPos
            // CRITICAL (Android 12+ / API 31): the "block untrusted touches" rule drops, at the
            // SYSTEM level, a touch obscured by a window from a different UID — FLAG_NOT_TOUCHABLE
            // makes no difference. Exception: if the obscuring window's (our overlay's) alpha is
            // <= 0.8, the touch still passes through. The default alpha is 1.0 (fully opaque), so
            // without setting this, pass-through mode NEVER works on Android 12+ (no such rule on
            // Android 11 and below, so it doesn't matter there).
            alpha = OVERLAY_ALPHA
        }

        if (draggable) {
            val metrics = appContext.resources.displayMetrics
            // Edge margin: keeps the decoy from being dragged flush against the screen edge,
            // to avoid the touch falling into the back-gesture edge strip again.
            val edgeMargin = 48
            val maxX = (metrics.widthPixels - edgeMargin).coerceAtLeast(edgeMargin)
            val maxY = (metrics.heightPixels - edgeMargin).coerceAtLeast(edgeMargin)
            var startRawX = 0f
            var startRawY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            view.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = event.rawX
                        startRawY = event.rawY
                        startX = p.x
                        startY = p.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - startRawX).toInt()
                        val dy = (event.rawY - startRawY).toInt()
                        if (kotlin.math.abs(dx) > 4 || kotlin.math.abs(dy) > 4) moved = true
                        p.x = (startX + dx).coerceIn(edgeMargin, maxX)
                        p.y = (startY + dy).coerceIn(edgeMargin, maxY)
                        xPos = p.x
                        yPos = p.y
                        runCatching { wm?.updateViewLayout(v, p) }
                        true
                    }
                    else -> moved // consume, no click effect in positioning mode
                }
            }
        } else if (touchableMode) {
            // CAPTURING: the window REALLY receives the touch, the click event is real — so
            // feedback is tied directly to the click.
            view.setOnClickListener {
                view.text = "🎁 REWARD CLAIMED ✓"
                view.setBackgroundColor(Color.argb(220, 20, 120, 45))
            }
        } else {
            // PASS-THROUGH: because of FLAG_NOT_TOUCHABLE the window NEVER receives touch — the
            // "it was tapped" information never reaches the overlay (a real attacker can't know
            // either). So, like real malicious apps do, we use TIME-based fake feedback: assuming
            // the user has probably tapped, we flip the text to "claimed" after a short delay —
            // the actual tap has meanwhile silently gone to the target underneath.
            fakeFeedbackHandler.postDelayed({
                if (decoy === view) {
                    view.text = "🎁 REWARD CLAIMED ✓"
                    view.setBackgroundColor(Color.argb(220, 20, 120, 45))
                }
            }, FAKE_FEEDBACK_DELAY_MS)
        }

        wm?.addView(view, p)
        decoy = view
        params = p
        lastRect = null
        // Measured bounds aren't valid until after the next layout pass, so read them on
        // the NEXT frame rather than right here (location would still be (0,0)/unsized).
        view.post {
            if (decoy === view) {
                val loc = IntArray(2)
                view.getLocationOnScreen(loc)
                lastRect = Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
                TapLog.line(
                    "[overlay] shown rect=${lastRect} alpha=$OVERLAY_ALPHA mode=" +
                        if (draggable) "positioning" else if (touchableMode) "CAPTURING" else "PASS-THROUGH"
                )
                if (exactBounds != null && exactBounds != lastRect) {
                    TapLog.line("[warn] requested bounds=$exactBounds but system placed window at ${lastRect}")
                }
            }
        }
    }

    fun updateY(y: Int) {
        yPos = y
        val p = params ?: return
        p.y = y
        decoy?.let { v -> runCatching { wm?.updateViewLayout(v, p) } }
    }

    fun remove() {
        fakeFeedbackHandler.removeCallbacksAndMessages(null)
        val wasShowing = decoy != null
        decoy?.let { v -> runCatching { wm?.removeView(v) } }
        decoy = null
        params = null
        lastRect = null
        if (wasShowing) TapLog.line("[overlay] removed")
    }
}
