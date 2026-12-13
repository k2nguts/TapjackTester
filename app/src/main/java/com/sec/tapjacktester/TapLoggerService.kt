package com.sec.tapjacktester

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility service that proves, instead of assumes, whether a tap "under" the overlay
 * actually reached the target app.
 *
 * Why this matters: OverlayController's PASS-THROUGH mode uses FLAG_NOT_TOUCHABLE, so the
 * overlay window itself never receives the touch and can't tell what happened to it — the
 * previous "fake feedback after N ms" behaviour only ASSUMED delivery. A real security finding
 * needs the actual evidence that the click reached the sensitive control underneath while it
 * was obscured.
 *
 * This service subscribes to TYPE_VIEW_CLICKED / TYPE_VIEW_LONG_CLICKED / TYPE_WINDOW_STATE_CHANGED
 * accessibility events system-wide, and for each click compares the clicked view's on-screen
 * bounds against OverlayController's current overlay rect to tag the relationship:
 *   COVERED  - the clicked view is fully inside the overlay rect -> the touch went through an
 *              obscuring window from a different UID. This is the finding.
 *   PARTIAL  - the view intersects the overlay rect but isn't fully inside it.
 *   OUTSIDE  - no intersection with the overlay.
 *   OFF      - no overlay is currently shown.
 *   UNKNOWN  - overlay active, but the event's source node (and its bounds) were unavailable.
 *              The click WAS still delivered; treat as covered if a full-screen overlay was up.
 *
 * An event only exists here if the OS actually delivered and the target actually handled the
 * touch (performClick()/performLongClick()). A tap the target drops, or the platform's own
 * Android 12+ untrusted-touch blocking intercepts, produces no event at all - that absence is
 * itself part of the evidence (see TapLog / the in-app log panel).
 */
class TapLoggerService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        TapLog.init(applicationContext)
        TapLog.line("[a11y] tap logger connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString()
        if (pkg == packageName) return // ignore our own UI

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                TapLog.line("[window] foreground=$pkg cls=${event.className}")
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                logClick(event, pkg)
            }
        }
    }

    private fun logClick(event: AccessibilityEvent, pkg: String?) {
        val kind = if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) "LONG_CLICK" else "CLICK"
        val source = event.source
        val bounds = Rect()
        var boundsKnown = false
        if (source != null) {
            runCatching {
                source.getBoundsInScreen(bounds)
                boundsKnown = !bounds.isEmpty
            }
        }

        val relation = relationTag(boundsKnown, bounds)
        val text = event.text.joinToString(" ").take(60)
        val desc = (source?.contentDescription ?: "").toString().take(60)
        val id = runCatching { source?.viewIdResourceName }.getOrNull() ?: ""

        TapLog.line(
            "[$kind] overlay=$relation pkg=$pkg cls=${event.className} id=\"$id\" " +
                "text=\"$text\" desc=\"$desc\" bounds=${if (boundsKnown) boundsStr(bounds) else "unknown"}"
        )
        runCatching { source?.recycle() }

        if (pkg != null) {
            ClickHistory.record(pkg, event.className?.toString(), text, if (boundsKnown) bounds else null)
        }
    }

    private fun relationTag(boundsKnown: Boolean, bounds: Rect): String {
        val overlay = OverlayController.overlayRect
            ?: return "OFF" // no overlay active right now
        if (!boundsKnown) return "UNKNOWN"
        return when {
            overlay.contains(bounds) -> "COVERED"
            Rect.intersects(overlay, bounds) -> "PARTIAL"
            else -> "OUTSIDE"
        }
    }

    private fun boundsStr(r: Rect): String = "[${r.left},${r.top}][${r.right},${r.bottom}]"

    override fun onInterrupt() {
        TapLog.line("[a11y] tap logger interrupted")
    }
}
