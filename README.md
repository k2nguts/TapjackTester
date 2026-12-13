# TapjackTester

A separate-app (different UID) tapjacking / overlay test tool. **Use only on apps you own or are explicitly authorized in writing to test.**

## Why a separate APK (not Frida)

The `FLAG_WINDOW_IS_OBSCURED` flag that `filterTouchesWhenObscured` relies on is only set when the obscuring window belongs to a **different UID**. Injecting a view into the target's own process (Frida) is the same window / same UID, so it never produces that condition. The only way to reproduce the real attack is a separate app with a different UID — this tool is that app.

## Building

Requires JDK 17. Then:

```bash
# Android Studio: File > Open > TapjackTester, then Run
# or from the command line:
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The `assembleDebug` output is auto-signed with the debug key and installs directly.

## Features / what each button does

**1) Target app**
"Select target app..." lists every installed app (`QUERY_ALL_PACKAGES` — not a Play policy concern since this tool is sideloaded, never published to the Play Store) so you don't have to type a package name by hand. The selection also triggers the evidence panel's static scan.

**2) Manual overlay** (real attack flow: open the target first)
1. Tap **"Add overlay — PASS-THROUGH"** or **"Add overlay — CAPTURING"**. The decoy appears, draggable, while TapjackTester is still in the foreground.
2. Drag the decoy with your finger to where the target's real button will be.
3. Tap **"✓ Lock position and go to target"**. The app automatically backgrounds itself (`moveTaskToBack`) — you never manually switch apps, matching how a real attacker app behaves — and returns you to the target. The decoy then reappears at the exact position you dragged it to, over the target app. Requires the Usage access permission (see below) so the service can detect that a different app came to the foreground.
4. Tap the decoy → if the target's underlying action fires, the hijack is confirmed.

"Remove overlay" takes it down immediately.

**Y position slider**: coarse pre-drag alignment, in case the default drop point is far from where you need it.

**3) Auto-trigger (realistic scenario)**
- **"Auto mode: PASS-THROUGH / CAPTURING"** toggles which mode the next auto-triggered overlay uses.
- **"Watch target → auto-add overlay on foreground"** starts `OverlayMonitorService`, which polls the foreground package via `UsageStatsManager` (~every 800ms) and adds the overlay by itself the moment the selected target app comes to the foreground — no need to return to TapjackTester or align anything manually.
- **"Stop watching"** stops the service.

This still isn't a fully "weaponized" attack chain — there's a visible notification (required by Android for foreground services) and the user had to manually grant Usage access. Its purpose is to remove manual-alignment risk and make testing repeatable/reliable, not to prove "the user won't notice."

**4) Tap logger (proof the tap reached the target)**

Without this, "the tap went through" is only an assumption: pass-through mode uses `FLAG_NOT_TOUCHABLE`, so the overlay window itself never receives the touch and can't know what happened to it (hence the time-based "claimed" feedback text in pass-through mode — a real attacker can't know either). `TapLoggerService` is an `AccessibilityService` that gets a system-wide view of `TYPE_VIEW_CLICKED` / `TYPE_VIEW_LONG_CLICKED` / `TYPE_WINDOW_STATE_CHANGED` events, i.e. evidence of what was actually **delivered and handled**, independent of what the overlay itself can see.

- **"Enable Tap Logger"** opens Settings > Accessibility; turn on "TapjackTester Tap Logger". On Android 13+, apps sideloaded outside the Play Store get "restricted settings" and the toggle may be greyed out — unlock it via App Info → ⋮ → *Allow restricted settings* (an `adb install` install is normally unaffected).
- Every delivered click elsewhere on the device is logged and tagged against the overlay's **real on-screen rect** (measured after layout, not just the x/y you set):
  - `COVERED` — the clicked view is fully inside the overlay → the touch went through an obscuring window from a different UID. **This is the finding.**
  - `PARTIAL` — the view intersects the overlay but isn't fully inside it (the `IS_PARTIALLY_OBSCURED` scenario).
  - `OUTSIDE` — no intersection with the overlay.
  - `OFF` — no overlay was active.
  - `UNKNOWN` — overlay active, but the event's source node/bounds were unavailable (e.g. a WebView/Compose/custom view, or the view already detached); the click **was** still delivered.
- **"Add overlay from recent click..."** lists the last 15 clicks the logger saw elsewhere, each with its package, text and exact on-screen bounds, and re-places the overlay at those **exact bounds** — precise coverage of a specific real control instead of eyeballing x/y.
- **"Clear log"** empties the in-memory/UI log (the file at `.../files/taps.log` keeps accumulating unless the app's storage is cleared).
- The live log panel shows the last 80 lines, newest first, refreshed every second; it's also written to logcat (tag `TapjackTester`) and to `getExternalFilesDir()/taps.log` (readable via `adb shell cat` on most devices, or `adb logcat -s TapjackTester` if that path is restricted).

**Limitation:** this sees `performClick()`/`performLongClick()` **events**, not raw touches. A view that consumes the touch without firing a click event (some custom/Compose/WebView/game content) produces no log line even if the touch was delivered — judge by the visible effect on screen in that case, and disable the tap logger and repeat the test if results look inconsistent (some targets behave differently while an accessibility service is enabled).

**5) Evidence (for screenshots)**
"Refresh evidence" fills one screen with: timestamp, device/Android version, target package/version/targetSdk, the static scan result, confirmation that the overlay permission was granted manually, usage-access permission status, the current overlay mode/position/alpha/measured rect, whether the tap logger is enabled, and a reminder of the manual `setHideOverlayWindows` check (bring the target to the foreground while a full overlay is showing; if the decoy disappears, the target is mitigated for that screen — see the `[window] foreground=...` lines in the tap log to correlate exactly when focus changed). Designed to be screenshotted straight into a report — "it's on screen," not "I said so."

### Modes
- **Pass-through:** `FLAG_NOT_TOUCHABLE`. The decoy is purely visual; the touch falls through to the target underneath. This is the mode that proves a missing `filterTouchesWhenObscured`.
- **Capturing:** the overlay genuinely receives the touch (a full-occlusion deception demo).

## Static scan (`ApkStaticScanner`) — important concept correction

`android:filterTouchesWhenObscured` is **not an `AndroidManifest.xml` attribute.** It's applied to individual Views (usually a `Button` in a layout XML) and never appears in the manifest at all. So checking "is it in the manifest" is technically wrong.

Instead, the app opens the target's APK (`ApplicationInfo.sourceDir`, no root needed to read another app's APK) and searches the raw bytes of its dex files + `resources.arsc` + compiled `res/*.xml` for the string `"filterTouchesWhenObscured"`. This is **only a heuristic with a real blind spot**:
- **FOUND** → shows the protection is used somewhere in the code via a programmatic `setFilterTouchesWhenObscured()` call, but **doesn't prove it's active on the sensitive View** (it may be used on a different screen).
- **NOT FOUND** → a **weak** negative signal, not proof of absence. The attribute is most often declared in layout XML as `android:filterTouchesWhenObscured="true"`; once the APK is compiled, this becomes binary XML and the attribute is stored as a numeric resource ID (`0x01010314`), not by name — so the scan can never see it. "Not found" only means "not called programmatically."

**For a definitive answer, reverse engineering is required:**
1. Decompile the APK with `jadx-gui` or `apktool d <apk>` (both turn binary XML back into human-readable XML).
2. Search the decompiled `res/layout/*.xml` files for `android:filterTouchesWhenObscured` (now visible as text).
3. Search the decompiled Java/Kotlin (jadx) or smali (apktool) code for a `setFilterTouchesWhenObscured` call.
4. Once you find which View/screen uses it, target that exact View with this tool and verify at runtime whether touch is actually blocked — the static finding plus runtime verification together are conclusive proof; the static scan alone (found or not found) is not.

Definitive proof is still a runtime test + Frida (see "Verification" below). The static scan only gives a hint of where to start looking — it doesn't replace runtime verification.

## Verification (root-cause proof)

If you can instrument the target (Frida, on the victim side), show that the obscured touch arrives and is still processed:

```js
// victim process: inside dispatchTouchEvent / onTouch
var FLAG_WINDOW_IS_OBSCURED = 0x1;
var obscured = (event.getFlags() & FLAG_WINDOW_IS_OBSCURED) !== 0;
console.log("obscured=" + obscured);   // should be true while the overlay is up, action should still fire
```

Control test: on the same screen, with `android:filterTouchesWhenObscured="true"` turned on, the touch is dropped and the action never fires. The "exploited while off / blocked while on" comparison locks down the root cause as missing touch-filtering.

## Mitigation notes (for severity)

Android 12+ (`setHideOverlayWindows(true)`) and full overlay blocking on some system dialogs are real mitigations. Always document the Android version you tested on, and whether the overlay could genuinely be shown over the target screen.

### Android's own anti-tapjacking defense (sensitive system windows)

Some "sensitive" system windows (permission dialogs, and in our AOSP test image the whole Settings app) are **deliberately** hidden from third-party `SYSTEM_ALERT_WINDOW` overlays by the OS itself (`PRIVATE_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS`, visible in `dumpsys window` as `mForceHideNonSystemOverlayWindow=true`). **If the target is a protected system screen, the overlay failing to appear doesn't mean the tool is broken — it means the target is already protected against tapjacking.** Note that as a separate, positive finding in the report; it is unrelated to whether the target app itself uses `filterTouchesWhenObscured`.

### Android 12+ (API 31) "untrusted touch" rule — platform-level, independent of the app

Starting with Android 12, the OS **by default** drops a touch obscured by a window from a different UID — this is **completely independent** of whether the target app uses `filterTouchesWhenObscured`, it's the platform's own protection. The exception: if the obscuring window's (our overlay's) **`WindowManager.LayoutParams.alpha` is ≤ 0.8**, the touch still passes through. Since the default `alpha` is `1.0` (fully opaque), leaving it unset means pass-through mode **never works** on Android 12+ — even with `FLAG_NOT_TOUCHABLE` set. There's no such rule on Android 11 and below, so it makes no difference there.

This project satisfies that with `alpha = 0.78f` in `OverlayController.kt`. If you run into the same issue in your own target/tooling (overlay shows but touch doesn't pass through, even though the target doesn't use `filterTouchesWhenObscured`), first check the device's Android version (`adb shell getprop ro.build.version.release`) — 12+ means this rule is in play. Evidence: search `adb logcat` for lines containing `untrusted`/`occlu` at the moment of the tap.

Note this as a separate finding in a pentest report: "On Android < 12 devices the overlay always works if there's no touch filter; on Android 12+ the attacker overlay additionally needs alpha ≤ 0.8 (not the app's own defense — a platform-level weak point that's still exploitable, just with one extra condition)."

## Known limitation

This behavior was verified on an AOSP API 30 x86_64 emulator image. On real devices (especially OEM ROMs: MIUI/ColorOS/EMUI/One UI) which screens carry this protection, and what additional restrictions apply, may differ — verify separately on each target device/app and record the device/ROM/Android version in the report.
