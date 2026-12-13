package com.sec.tapjacktester

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Small logging sink shared by TapLoggerService and the UI.
 *
 * Writes to three places, same as TapjackPoC's TapLog:
 *   - logcat (tag "TapjackTester")
 *   - a file under getExternalFilesDir (falls back to internal files/) so it survives
 *     app restarts and can be pulled with `adb shell cat .../files/taps.log`
 *   - an in-memory ring buffer the UI polls to show a live view
 *
 * This is the piece that makes "did the tap actually reach the target?" a logged,
 * reviewable fact instead of a guess — see TapLoggerService.
 */
object TapLog {
    private const val TAG = "TapjackTester"
    private const val FILE_NAME = "taps.log"
    private const val MAX_LINES = 300

    private val lines = CopyOnWriteArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    @Volatile private var logFile: File? = null

    fun init(context: Context) {
        if (logFile != null) return
        val appContext = context.applicationContext
        val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        logFile = File(dir, FILE_NAME)
    }

    fun line(msg: String) {
        val stamped = "${timeFmt.format(Date())} $msg"
        Log.i(TAG, msg)
        lines.add(0, stamped)
        while (lines.size > MAX_LINES) lines.removeAt(lines.size - 1)
        runCatching { logFile?.appendText(stamped + "\n") }
    }

    fun recent(max: Int = 80): List<String> = lines.take(max)

    fun clear() {
        lines.clear()
        runCatching { logFile?.writeText("") }
    }

    fun filePath(): String = logFile?.absolutePath ?: "(not initialized)"
}
