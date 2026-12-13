package com.sec.tapjacktester

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Foreground service that AUTOMATICALLY adds the overlay once the target app comes
 * to the foreground.
 *
 * This removes the need to manually switch apps and align with the Y slider: a real
 * malicious app likewise waits for the target to come to the foreground and silently
 * adds the overlay, without the user noticing. It periodically checks the foreground
 * package via UsageStatsManager (the PACKAGE_USAGE_STATS special permission must be
 * granted manually by the user via Settings > Special access > Usage access).
 */
class OverlayMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var targetPackage: String? = null
    private var touchableMode: Boolean = false
    private var xPos: Int = 0
    private var yPos: Int = 900
    private var exactBounds: Rect? = null
    private var triggered = false
    private val pollMs = 800L

    private val poller = object : Runnable {
        override fun run() {
            val fg = currentForegroundPackage()
            // "ANY" mode when targetPackage is empty: triggers as soon as the first app
            // DIFFERENT from TapjackTester comes to the foreground (the mode the manual
            // buttons use). When set, it only triggers when that specific package comes
            // to the foreground (the auto mode used with the target picker).
            val isMatch = if (targetPackage.isNullOrEmpty()) {
                fg != null && fg != packageName
            } else {
                fg == targetPackage
            }
            if (isMatch && !triggered) {
                triggered = true
                // ROOT CAUSE: emulator testing confirmed that a FLAG_NOT_TOUCHABLE overlay,
                // if added while the owning app is STILL foreground and THEN backgrounds, has
                // its drawing cut by WindowManagerService the instant focus is lost (dumpsys
                // keeps saying "present/visible" but it's effectively gone on screen). But the
                // same window freshly created while the owning app is ALREADY in the background
                // shows up fine. So we add the overlay here only AFTER a foreground-app change
                // has been genuinely detected — never beforehand/synchronously.
                OverlayController.show(applicationContext, touchableMode, xPos, yPos, exactBounds = exactBounds)
            } else if (fg != null && !isMatch) {
                // Left the target (or ourselves); allow it to trigger again on the next visit.
                triggered = false
            }
            handler.postDelayed(this, pollMs)
        }
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        targetPackage = intent?.getStringExtra(EXTRA_TARGET_PKG) // null => ANY mode
        touchableMode = intent?.getBooleanExtra(EXTRA_TOUCHABLE, touchableMode) ?: touchableMode
        xPos = intent?.getIntExtra(EXTRA_X, xPos) ?: xPos
        yPos = intent?.getIntExtra(EXTRA_Y, yPos) ?: yPos
        exactBounds = intent?.getParcelableExtra(EXTRA_BOUNDS) ?: exactBounds
        triggered = false

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }

        handler.removeCallbacks(poller)
        handler.post(poller)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun currentForegroundPackage(): String? {
        return try {
            val usm = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
            val end = System.currentTimeMillis()
            val begin = end - 10_000
            val events = usm.queryEvents(begin, end)
            var last: String? = null
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                ) {
                    last = event.packageName
                }
            }
            last
        } catch (e: Exception) {
            null
        }
    }

    private fun buildNotification(): android.app.Notification {
        val channelId = "tapjack_monitor"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(channelId) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(channelId, "Tapjack Monitoring", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("TapjackTester is watching")
            .setContentText(
                if (targetPackage.isNullOrEmpty()) "Overlay will be added automatically when you switch to another app"
                else "Overlay will be added automatically when the target comes to the foreground: $targetPackage"
            )
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_TARGET_PKG = "target_pkg" // ANY mode if not given (first app other than ourselves)
        const val EXTRA_TOUCHABLE = "touchable"
        const val EXTRA_X = "x_pos"
        const val EXTRA_Y = "y_pos"
        const val EXTRA_BOUNDS = "exact_bounds" // optional Rect; overrides x/y when present
        private const val NOTIF_ID = 42
    }
}
