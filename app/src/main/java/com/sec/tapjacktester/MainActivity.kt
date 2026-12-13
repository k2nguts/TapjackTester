package com.sec.tapjacktester

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.View
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tapjacking / overlay test harness (authorized testing only).
 *
 * This is a SEPARATE app (its own UID). That's the whole point: the FLAG_WINDOW_IS_OBSCURED
 * flag that filterTouchesWhenObscured relies on is only set when the obscuring window belongs
 * to a DIFFERENT UID. Injecting a view into the target's own window via Frida never produces
 * that condition.
 *
 * Features:
 *   1) Pick the target from installed apps (no need to type a package name)
 *   2) Auto-trigger: the overlay is added by itself once the target comes to the foreground
 *      (OverlayMonitorService + UsageStatsManager) -> removes the need to manually switch
 *      apps and realign.
 *   3) Static scan: whether the target APK has a "filterTouchesWhenObscured" reference
 *      (heuristic; see ApkStaticScanner).
 *   4) Tap logger: an AccessibilityService (TapLoggerService) that logs every click actually
 *      DELIVERED elsewhere on the device and tags it COVERED/PARTIAL/OUTSIDE/UNKNOWN against
 *      the overlay's real on-screen rect — proof the tap reached the target, not an assumption.
 *   5) A ready-made evidence panel for screenshots.
 */
class MainActivity : Activity() {

    private var targetPackage: String? = null
    private var autoTouchable = false
    private var xPos = 120 // not 0: the exact screen edge can collide with the back-gesture strip
    private var yPos = 900
    private var pendingTouchable: Boolean? = null // null = not in positioning mode

    private lateinit var targetLabelView: TextView
    private lateinit var autoModeButton: Button
    private lateinit var confirmPositionButton: Button
    private lateinit var evidenceView: TextView
    private lateinit var tapLoggerStatusView: TextView
    private lateinit var tapLogView: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val logRefresher = object : Runnable {
        override fun run() {
            refreshTapLog()
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TapLog.init(applicationContext)
        setContentView(buildUi())
        ensureOverlayPermission()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(logRefresher)
        updateTapLoggerStatus()
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(logRefresher)
    }

    // ---------------- UI ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }

        root.addView(TextView(this).apply {
            text = "Tapjack Tester\n(authorized testing only)"
            textSize = 20f
            setPadding(0, 0, 0, 24)
        })

        root.addView(section("1) Target app"))
        root.addView(Button(this).apply {
            text = "Select target app..."
            setOnClickListener { showAppPicker() }
        })
        targetLabelView = TextView(this).apply {
            text = "Target: none selected"
            setPadding(0, 16, 0, 0)
        }
        root.addView(targetLabelView)

        root.addView(section("2) Manual overlay (real attack flow: open the target first)"))
        root.addView(TextView(this).apply {
            text = "Flow: 1) tap the button below  2) DRAG the decoy with your finger " +
                "to where the target button will be  3) tap \"Lock position\". " +
                "The app AUTOMATICALLY backgrounds itself (the victim doesn't switch " +
                "apps by hand, the attacker app does), returns to the target; the decoy " +
                "stays fixed where you dragged it (Usage access permission required)."
            textSize = 12f
            setPadding(0, 0, 0, 12)
        })
        root.addView(Button(this).apply {
            text = "Add overlay — PASS-THROUGH"
            setOnClickListener { beginPositioning(touchable = false) }
        })
        root.addView(Button(this).apply {
            text = "Add overlay — CAPTURING"
            setOnClickListener { beginPositioning(touchable = true) }
        })
        confirmPositionButton = Button(this).apply {
            text = "✓ Lock position and go to target"
            visibility = View.GONE
            setOnClickListener { confirmPositionAndLaunch() }
        }
        root.addView(confirmPositionButton)
        root.addView(Button(this).apply {
            text = "Remove overlay"
            setOnClickListener {
                pendingTouchable = null
                confirmPositionButton.visibility = View.GONE
                OverlayController.remove()
            }
        })

        root.addView(TextView(this).apply {
            text = "\nY position (fine-tune / rough alignment before dragging):"
            setPadding(0, 24, 0, 0)
        })
        root.addView(SeekBar(this).apply {
            max = 2200
            progress = yPos
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    yPos = p
                    OverlayController.updateY(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        root.addView(section("3) Auto-trigger (realistic scenario)"))
        root.addView(TextView(this).apply {
            text = "No manual app switching needed: the overlay is added by itself once the target comes to the foreground."
            setPadding(0, 0, 0, 16)
        })
        autoModeButton = Button(this).apply {
            text = "Auto mode: PASS-THROUGH (tap to switch)"
            setOnClickListener {
                autoTouchable = !autoTouchable
                text = "Auto mode: ${if (autoTouchable) "CAPTURING" else "PASS-THROUGH"} (tap to switch)"
            }
        }
        root.addView(autoModeButton)
        root.addView(Button(this).apply {
            text = "Watch target → auto-add overlay on foreground"
            setOnClickListener { startAutoMonitor() }
        })
        root.addView(Button(this).apply {
            text = "Stop watching"
            setOnClickListener { stopAutoMonitor() }
        })

        root.addView(section("4) Tap logger (proof the tap reached the target)"))
        root.addView(TextView(this).apply {
            text = "Accessibility service that logs every click actually DELIVERED elsewhere on the " +
                "device, tagged COVERED/PARTIAL/OUTSIDE/UNKNOWN against the current overlay rect. " +
                "This is the real evidence — without it, \"the tap went through\" is only an assumption."
            textSize = 12f
            setPadding(0, 0, 0, 12)
        })
        tapLoggerStatusView = TextView(this).apply {
            text = "Tap logger: checking..."
            setPadding(0, 0, 0, 8)
        }
        root.addView(tapLoggerStatusView)
        root.addView(Button(this).apply {
            text = "Enable Tap Logger (opens Accessibility settings)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })
        root.addView(Button(this).apply {
            text = "Add overlay from recent click..."
            setOnClickListener { showRecentClickPicker() }
        })
        root.addView(Button(this).apply {
            text = "Clear log"
            setOnClickListener {
                TapLog.clear()
                refreshTapLog()
            }
        })
        root.addView(TextView(this).apply {
            text = "\nLive log (newest first, last 80 lines):"
            textSize = 12f
            setPadding(0, 16, 0, 4)
        })
        tapLogView = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(tapLogView)

        root.addView(section("5) Evidence (for screenshots)"))
        root.addView(Button(this).apply {
            text = "Refresh evidence"
            setOnClickListener { refreshEvidence() }
        })
        evidenceView = TextView(this).apply {
            text = "No target selected yet."
            setPadding(0, 16, 0, 0)
            textSize = 13f
            setTextIsSelectable(true)
        }
        root.addView(evidenceView)

        return ScrollView(this).apply { addView(root) }
    }

    private fun section(title: String): TextView = TextView(this).apply {
        text = "\n$title"
        textSize = 16f
        setPadding(0, 32, 0, 8)
    }

    // ---------------- Permissions ----------------

    private fun ensureOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission required - grant it in Settings", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun ensureUsageAccess(): Boolean {
        if (hasUsageAccess()) return true
        Toast.makeText(
            this,
            "Usage access permission required - allow TapjackTester on the screen that opens",
            Toast.LENGTH_LONG
        ).show()
        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        return false
    }

    // ---------------- Target selection ----------------

    @SuppressLint("QueryPermissionsNeeded")
    private fun showAppPicker() {
        val pm = packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != packageName }
            .sortedBy { pm.getApplicationLabel(it).toString().lowercase(Locale.getDefault()) }

        if (apps.isEmpty()) {
            Toast.makeText(this, "Could not get the app list", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = apps.map { "${pm.getApplicationLabel(it)}  (${it.packageName})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select target app")
            .setItems(labels) { _, idx ->
                targetPackage = apps[idx].packageName
                targetLabelView.text = "Target: ${labels[idx]}"
                refreshEvidence()
            }
            .show()
    }

    // ---------------- Overlay (manuel) ----------------

    /** Step 1: shows the decoy, draggable, while TapjackTester is foreground. */
    private fun beginPositioning(touchable: Boolean) {
        if (!Settings.canDrawOverlays(this)) { ensureOverlayPermission(); return }
        if (!ensureUsageAccess()) return
        pendingTouchable = touchable
        OverlayController.show(this, touchableMode = touchable, x = xPos, y = yPos, draggable = true)
        confirmPositionButton.visibility = View.VISIBLE
        Toast.makeText(
            this,
            "Drag the decoy with your finger to where the target button will be, then tap \"Lock position\"",
            Toast.LENGTH_LONG
        ).show()
    }

    /** Step 2: locks the dragged x/y position, starts pass-through/capturing mode. */
    private fun confirmPositionAndLaunch() {
        val touchable = pendingTouchable ?: return
        xPos = OverlayController.xPos
        yPos = OverlayController.yPos
        pendingTouchable = null
        confirmPositionButton.visibility = View.GONE

        // ROOT CAUSE: emulator testing confirmed that a FLAG_NOT_TOUCHABLE (pass-through) overlay,
        // if added while TapjackTester is STILL foreground and THEN backgrounds, has its drawing
        // cut by WindowManagerService the instant focus is lost (dumpsys keeps saying "present/
        // visible" but it's effectively gone on screen) — this was the real cause of the
        // "touch doesn't pass through" complaint. In contrast, the same window freshly created
        // while the owning app is ALREADY in the background shows up fine. So the overlay is no
        // longer added synchronously here: we start the foreground service in targetless ("ANY")
        // mode, and the service re-adds the overlay at the dragged x/y position only AFTER it has
        // genuinely detected that an app DIFFERENT from TapjackTester came to the foreground
        // (position is preserved, the mode becomes real pass-through/capturing).
        val intent = Intent(this, OverlayMonitorService::class.java).apply {
            putExtra(OverlayMonitorService.EXTRA_TOUCHABLE, touchable)
            putExtra(OverlayMonitorService.EXTRA_X, xPos)
            putExtra(OverlayMonitorService.EXTRA_Y, yPos)
            // EXTRA_TARGET_PKG deliberately omitted -> ANY mode
        }
        startForegroundService(intent)
        Toast.makeText(
            this,
            "Position locked (${if (touchable) "CAPTURING" else "PASS-THROUGH"}) — returning to target",
            Toast.LENGTH_SHORT
        ).show()
        // FIDELITY TO THE REAL ATTACK SCENARIO: the victim doesn't manually "switch apps" —
        // the attacker app does it itself, dropping the user back onto the app underneath
        // (the target) without them noticing. That's why TapjackTester AUTOMATICALLY
        // backgrounds itself here (moveTaskToBack); the user never has to hit Home/Recents
        // by hand. The service was already waiting in "ANY" mode, and this switch triggers
        // the foreground-app change that adds the overlay automatically.
        moveTaskToBack(true)
    }

    // ---------------- Otomatik tetikleme ----------------

    private fun startAutoMonitor() {
        val pkg = targetPackage
        if (pkg == null) {
            Toast.makeText(this, "Select a target app first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) { ensureOverlayPermission(); return }
        if (!ensureUsageAccess()) return

        val intent = Intent(this, OverlayMonitorService::class.java).apply {
            putExtra(OverlayMonitorService.EXTRA_TARGET_PKG, pkg)
            putExtra(OverlayMonitorService.EXTRA_TOUCHABLE, autoTouchable)
            putExtra(OverlayMonitorService.EXTRA_X, xPos)
            putExtra(OverlayMonitorService.EXTRA_Y, yPos)
        }
        startForegroundService(intent)
        Toast.makeText(
            this,
            "Watching: overlay will be added automatically when $pkg comes to the foreground",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun stopAutoMonitor() {
        stopService(Intent(this, OverlayMonitorService::class.java))
        Toast.makeText(this, "Stopped watching", Toast.LENGTH_SHORT).show()
    }

    // ---------------- Tap logger ----------------

    private fun isTapLoggerEnabled(): Boolean {
        val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        return enabledServices.any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name == TapLoggerService::class.java.name
        }
    }

    private fun updateTapLoggerStatus() {
        tapLoggerStatusView.text = if (isTapLoggerEnabled()) {
            "Tap logger: ENABLED — taps delivered elsewhere on the device are being logged"
        } else {
            "Tap logger: NOT enabled — taps under the overlay will not be logged (tap \"Enable Tap Logger\")"
        }
    }

    private fun refreshTapLog() {
        updateTapLoggerStatus()
        tapLogView.text = TapLog.recent(80).joinToString("\n")
    }

    /** Re-places the overlay at the EXACT bounds of a control the tap logger recently saw clicked. */
    private fun showRecentClickPicker() {
        val recent = ClickHistory.recent()
        if (recent.isEmpty()) {
            Toast.makeText(
                this,
                "No clicks logged yet — enable the tap logger and tap something in another app first",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = recent.map { e ->
            val b = e.bounds
            "${e.pkg}: \"${e.text.ifBlank { e.className ?: "" }}\" " +
                (if (b != null) "[${b.left},${b.top}][${b.right},${b.bottom}]" else "")
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Place overlay over a recent click")
            .setItems(labels) { _, idx ->
                val entry = recent[idx]
                val bounds = entry.bounds
                if (bounds == null) {
                    Toast.makeText(this, "No bounds recorded for that click", Toast.LENGTH_SHORT).show()
                    return@setItems
                }
                if (!Settings.canDrawOverlays(this)) { ensureOverlayPermission(); return@setItems }
                if (!ensureUsageAccess()) return@setItems
                xPos = bounds.left
                yPos = bounds.top
                // Route through OverlayMonitorService in ANY mode, same as confirmPositionAndLaunch:
                // adding the overlay here directly, while TapjackTester is still foreground, has its
                // drawing CUT the instant we background (see OverlayMonitorService's "ROOT CAUSE" note,
                // confirmed on-device below). The service re-adds it only once we're actually backgrounded.
                val intent = Intent(this, OverlayMonitorService::class.java).apply {
                    putExtra(OverlayMonitorService.EXTRA_TOUCHABLE, autoTouchable)
                    putExtra(OverlayMonitorService.EXTRA_X, xPos)
                    putExtra(OverlayMonitorService.EXTRA_Y, yPos)
                    putExtra(OverlayMonitorService.EXTRA_BOUNDS, bounds)
                }
                startForegroundService(intent)
                Toast.makeText(
                    this,
                    "Overlay will cover ${entry.pkg} \"${entry.text}\" — returning to target",
                    Toast.LENGTH_LONG
                ).show()
                moveTaskToBack(true)
            }
            .show()
    }

    // ---------------- Evidence panel ----------------

    private fun refreshEvidence() {
        val pkg = targetPackage
        val sb = StringBuilder()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

        sb.append("Time: $ts\n")
        sb.append("Test device: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n")

        if (pkg == null) {
            sb.append("No target selected.\n")
            evidenceView.text = sb.toString()
            return
        }

        sb.append("Target package: $pkg\n")
        val result = runCatching { ApkStaticScanner.scan(packageManager, pkg) }.getOrNull()
        if (result != null) {
            sb.append("Target app: ${result.appLabel}\n")
            sb.append("Version: ${result.versionName ?: "-"} (code ${result.versionCode})\n")
            sb.append("targetSdkVersion: ${result.targetSdk}\n")
            sb.append("APK readable: ${if (result.apkReadable) "yes" else "NO - " + (result.error ?: "")}\n")
            sb.append("filterTouchesWhenObscured reference (static scan, heuristic): ")
            sb.append(
                when {
                    !result.apkReadable -> "undetermined (APK could not be read)"
                    result.referenceFound -> "FOUND — a PROGRAMMATIC call exists in the code (setFilterTouchesWhenObscured); which View it's applied to must still be verified at runtime"
                    else -> "NOT FOUND — but this ONLY means no programmatic call was seen, it CANNOT see XML-defined usage (see the note below). Reverse engineering is required for a definitive answer."
                }
            )
            sb.append("\n")
        } else {
            sb.append("Could not read package info.\n")
        }

        sb.append("Overlay permission (SYSTEM_ALERT_WINDOW): ")
        sb.append(if (Settings.canDrawOverlays(this)) "granted (manually approved by the user)" else "NOT GRANTED")
        sb.append("\n")
        sb.append("Usage access permission (for auto-trigger): ")
        sb.append(if (hasUsageAccess()) "granted" else "not granted")
        sb.append("\n")
        sb.append("Overlay status: ")
        sb.append(
            if (OverlayController.isShowing) {
                "SHOWING (mode: ${if (OverlayController.touchable) "CAPTURING" else "PASS-THROUGH"}, " +
                    "alpha=${OverlayController.OVERLAY_ALPHA}, rect=${OverlayController.overlayRect ?: "(measuring...)"})"
            } else {
                "overlay not currently shown"
            }
        )
        sb.append("\n")
        sb.append("Tap logger (accessibility service): ")
        sb.append(if (isTapLoggerEnabled()) "ENABLED — see the live log for COVERED/PARTIAL/OUTSIDE evidence" else "NOT enabled — enable it to get real delivery evidence instead of an assumption")
        sb.append("\n")
        sb.append(
            "setHideOverlayWindows check (manual, API 31+): bring the target to the foreground " +
                "WHILE a full-screen overlay is showing. If the decoy disappears while the target " +
                "has focus, the target called Window.setHideOverlayWindows(true) and is mitigated " +
                "for that screen — watch the \"[window] foreground=...\" lines in the tap log to see " +
                "exactly when the target gained focus and correlate it with what you saw on screen."
        )
        sb.append("\n\nNOTE (IMPORTANT): filterTouchesWhenObscured is NOT an AndroidManifest.xml attribute ")
        sb.append("— the manifest holds app/component declarations; this is a property applied to individual ")
        sb.append("Views (via android:filterTouchesWhenObscured=\"true\" in a layout XML, or a ")
        sb.append("setFilterTouchesWhenObscured() call in code); checking the manifest is technically meaningless.\n")
        sb.append("The static scan above ONLY catches the programmatic call: in compiled (binary) layout ")
        sb.append("XML the attribute is stored as a numeric resource ID (0x01010314), not as its name, so it ")
        sb.append("CANNOT see XML-defined usage. \"NOT FOUND\" is therefore a weak negative signal.\n")
        sb.append("For a definitive answer, examine the APK with REVERSE ENGINEERING:\n")
        sb.append("  1) decompile the APK with jadx-gui / apktool d\n")
        sb.append("  2) search the decompiled (human-readable) res/layout/*.xml for android:filterTouchesWhenObscured\n")
        sb.append("  3) search the decompiled Java/Kotlin/smali code for a setFilterTouchesWhenObscured call\n")
        sb.append("  4) once you find which View uses it, target that exact View with this tool and verify at ")
        sb.append("runtime whether touch is actually blocked (an FLAG_WINDOW_IS_OBSCURED check via Frida is the ")
        sb.append("most definitive — see the README's 'Verification' section).")

        evidenceView.text = sb.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        // DELIBERATELY not removing the overlay here: switching to the target app, pressing
        // Back (or the system killing this Activity in the background) triggers onDestroy.
        // If the overlay were removed here, it would already be gone by the time the target
        // is reached -> looks like "touch doesn't pass through". The overlay now only
        // disappears via the "Remove overlay" button, or when the process is fully killed.
    }
}
