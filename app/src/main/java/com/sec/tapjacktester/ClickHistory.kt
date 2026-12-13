package com.sec.tapjacktester

import android.graphics.Rect
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Last few clicks TapLoggerService observed elsewhere on the device, so the overlay can be
 * re-placed at the EXACT bounds of a real control the tester just tapped (e.g. "Confirm
 * transfer") instead of guessing x/y by eye.
 */
object ClickHistory {
    data class Entry(val pkg: String, val className: String?, val text: String, val bounds: Rect?)

    private const val MAX = 15
    private val entries = CopyOnWriteArrayList<Entry>()

    fun record(pkg: String, className: String?, text: String, bounds: Rect?) {
        if (bounds == null || bounds.isEmpty) return
        entries.add(0, Entry(pkg, className, text, bounds))
        while (entries.size > MAX) entries.removeAt(entries.size - 1)
    }

    fun recent(): List<Entry> = entries.toList()

    fun clear() = entries.clear()
}
