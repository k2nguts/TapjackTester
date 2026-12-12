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
import android.os.Process
import android.provider.Settings
import android.view.View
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
 * Tapjacking / overlay test harness (yetkili test amacıyla).
 *
 * Bu AYRI bir uygulamadır (kendi UID'si var). Konunun özü bu: filterTouchesWhenObscured'ın
 * dayandığı FLAG_WINDOW_IS_OBSCURED bayrağı, örten pencere FARKLI bir UID'ye ait olduğunda
 * set edilir. Frida ile hedefin kendi penceresine view enjekte etmek bu koşulu hiç üretmez.
 *
 * v2 eklentileri:
 *   1) Kurulu uygulamalardan hedef seçme (manuel paket adı yazmaya gerek yok)
 *   2) Otomatik tetikleme: hedef önplana gelince overlay kendiliğinden eklenir
 *      (OverlayMonitorService + UsageStatsManager) -> elle uygulama değiştirip
 *      hizalama riskine bağımlılığı ortadan kaldırır.
 *   3) Statik tarama: hedef APK'da "filterTouchesWhenObscured" referansı var mı
 *      (heuristik; bkz. ApkStaticScanner).
 *   4) Ekran görüntüsü için hazır kanıt paneli.
 */
class MainActivity : Activity() {

    private var targetPackage: String? = null
    private var autoTouchable = false
    private var xPos = 120 // 0 değil: ekranın tam kenarı geri-gitme gesture şeridiyle çakışabilir
    private var yPos = 900
    private var pendingTouchable: Boolean? = null // null = konumlandırma modunda değil

    private lateinit var targetLabelView: TextView
    private lateinit var autoModeButton: Button
    private lateinit var confirmPositionButton: Button
    private lateinit var evidenceView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        ensureOverlayPermission()
    }

    // ---------------- UI ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }

        root.addView(TextView(this).apply {
            text = "Tapjack Tester\n(yalnızca yetkili test)"
            textSize = 20f
            setPadding(0, 0, 0, 24)
        })

        root.addView(section("1) Hedef uygulama"))
        root.addView(Button(this).apply {
            text = "Hedef uygulama seç..."
            setOnClickListener { showAppPicker() }
        })
        targetLabelView = TextView(this).apply {
            text = "Hedef: seçilmedi"
            setPadding(0, 16, 0, 0)
        }
        root.addView(targetLabelView)

        root.addView(section("2) Manuel overlay (gerçek saldırı akışı: önce hedefi aç)"))
        root.addView(TextView(this).apply {
            text = "Akış: 1) aşağıdaki butona bas  2) açılan decoy'u parmağınla hedef " +
                "butonun olacağı yere SÜRÜKLE  3) \"Konumu sabitle\" butonuna bas. " +
                "Uygulama kendini OTOMATİK arkaya atar (kurban kendi eliyle geçiş " +
                "yapmaz, saldırgan uygulama yapar), hedefe döner; decoy orada, sürüklediğin " +
                "konumda sabit kalır (Kullanım erişimi izni gerekir)."
            textSize = 12f
            setPadding(0, 0, 0, 12)
        })
        root.addView(Button(this).apply {
            text = "Overlay ekle — GEÇİREN (pass-through)"
            setOnClickListener { beginPositioning(touchable = false) }
        })
        root.addView(Button(this).apply {
            text = "Overlay ekle — YAKALAYAN (capturing)"
            setOnClickListener { beginPositioning(touchable = true) }
        })
        confirmPositionButton = Button(this).apply {
            text = "✓ Konumu sabitle ve hedefe geç"
            visibility = View.GONE
            setOnClickListener { confirmPositionAndLaunch() }
        }
        root.addView(confirmPositionButton)
        root.addView(Button(this).apply {
            text = "Overlay kaldır"
            setOnClickListener {
                pendingTouchable = null
                confirmPositionButton.visibility = View.GONE
                OverlayController.remove()
            }
        })

        root.addView(TextView(this).apply {
            text = "\nY konumu (ince ayar / sürüklemeden önce kaba hizalama):"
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

        root.addView(section("3) Otomatik tetikleme (gerçek senaryo)"))
        root.addView(TextView(this).apply {
            text = "Elle uygulama değiştirmek gerekmez: hedef önplana gelince overlay kendiliğinden eklenir."
            setPadding(0, 0, 0, 16)
        })
        autoModeButton = Button(this).apply {
            text = "Oto mod: GEÇİREN (değiştirmek için dokun)"
            setOnClickListener {
                autoTouchable = !autoTouchable
                text = "Oto mod: ${if (autoTouchable) "YAKALAYAN" else "GEÇİREN"} (değiştirmek için dokun)"
            }
        }
        root.addView(autoModeButton)
        root.addView(Button(this).apply {
            text = "Hedefi izle → önplana gelince overlay'i otomatik koy"
            setOnClickListener { startAutoMonitor() }
        })
        root.addView(Button(this).apply {
            text = "İzlemeyi durdur"
            setOnClickListener { stopAutoMonitor() }
        })

        root.addView(section("4) Kanıt (ekran görüntüsü için)"))
        root.addView(Button(this).apply {
            text = "Kanıtı yenile"
            setOnClickListener { refreshEvidence() }
        })
        evidenceView = TextView(this).apply {
            text = "Henüz hedef seçilmedi."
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

    // ---------------- İzinler ----------------

    private fun ensureOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay izni gerekli - ayarlardan ver", Toast.LENGTH_LONG).show()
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
            "Kullanım erişimi izni gerekli - açılan ekranda TapjackTester'a izin ver",
            Toast.LENGTH_LONG
        ).show()
        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        return false
    }

    // ---------------- Hedef seçimi ----------------

    @SuppressLint("QueryPermissionsNeeded")
    private fun showAppPicker() {
        val pm = packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != packageName }
            .sortedBy { pm.getApplicationLabel(it).toString().lowercase(Locale.getDefault()) }

        if (apps.isEmpty()) {
            Toast.makeText(this, "Uygulama listesi alınamadı", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = apps.map { "${pm.getApplicationLabel(it)}  (${it.packageName})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Hedef uygulama seç")
            .setItems(labels) { _, idx ->
                targetPackage = apps[idx].packageName
                targetLabelView.text = "Hedef: ${labels[idx]}"
                refreshEvidence()
            }
            .show()
    }

    // ---------------- Overlay (manuel) ----------------

    /** 1. adım: decoy'u TapjackTester önplandayken sürüklenebilir halde gösterir. */
    private fun beginPositioning(touchable: Boolean) {
        if (!Settings.canDrawOverlays(this)) { ensureOverlayPermission(); return }
        if (!ensureUsageAccess()) return
        pendingTouchable = touchable
        OverlayController.show(this, touchableMode = touchable, x = xPos, y = yPos, draggable = true)
        confirmPositionButton.visibility = View.VISIBLE
        Toast.makeText(
            this,
            "Decoy'u parmağınla hedef butonun olacağı yere sürükle, sonra \"Konumu sabitle\" butonuna bas",
            Toast.LENGTH_LONG
        ).show()
    }

    /** 2. adım: sürüklenen x/y konumunu kilitler, GEÇİREN/YAKALAYAN modunu başlatır. */
    private fun confirmPositionAndLaunch() {
        val touchable = pendingTouchable ?: return
        xPos = OverlayController.xPos
        yPos = OverlayController.yPos
        pendingTouchable = null
        confirmPositionButton.visibility = View.GONE

        // KÖK NEDEN: emulator testinde doğrulandı ki bir FLAG_NOT_TOUCHABLE (GEÇİREN) overlay,
        // TapjackTester HÂLÂ önplandayken eklenip SONRA arka plana düşerse, odak kaybı anında
        // WindowManagerService tarafından çizimi kesiliyor (dumpsys "var/görünür" demeye devam
        // etse de ekranda fiilen yok oluyor) — "dokunuş geçmiyor" şikayetinin asıl nedeni buydu.
        // Buna karşılık, sahibi uygulama ZATEN arka plandayken taze oluşturulan aynı pencere
        // sorunsuz görünüyor. Bu yüzden overlay artık burada senkron eklenmiyor: foreground
        // service'i hedefsiz ("ANY") modda başlatıyoruz, servis TapjackTester'dan FARKLI bir
        // uygulamanın önplana geldiğini gerçekten algıladıktan SONRA overlay'i, sürüklenen
        // x/y konumunda yeniden ekliyor (konum korunur, mod artık gerçek GEÇİREN/YAKALAYAN olur).
        val intent = Intent(this, OverlayMonitorService::class.java).apply {
            putExtra(OverlayMonitorService.EXTRA_TOUCHABLE, touchable)
            putExtra(OverlayMonitorService.EXTRA_X, xPos)
            putExtra(OverlayMonitorService.EXTRA_Y, yPos)
            // EXTRA_TARGET_PKG bilerek verilmiyor -> ANY modu
        }
        startForegroundService(intent)
        Toast.makeText(
            this,
            "Konum sabitlendi (${if (touchable) "YAKALAYAN" else "GEÇİREN"}) — hedefe dönülüyor",
            Toast.LENGTH_SHORT
        ).show()
        // GERÇEK SALDIRI SENARYOSUNA SADAKAT: kurban kendi eliyle "uygulama değiştir" yapmaz,
        // saldırgan uygulama bunu kendisi yapar — kullanıcıyı fark ettirmeden hemen altındaki
        // uygulamaya (hedefe) geri bırakır. Bu yüzden TapjackTester kendini burada OTOMATIK
        // olarak arkaya atıyor (moveTaskToBack); kullanıcının elle Home/Recents yapmasına
        // gerek kalmıyor. Servis zaten "ANY" modda bekliyordu, bu geçiş foreground-app
        // değişikliğini tetikleyip overlay'i otomatik ekleyecek.
        moveTaskToBack(true)
    }

    // ---------------- Otomatik tetikleme ----------------

    private fun startAutoMonitor() {
        val pkg = targetPackage
        if (pkg == null) {
            Toast.makeText(this, "Önce hedef uygulama seç", Toast.LENGTH_SHORT).show()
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
            "İzleniyor: $pkg önplana gelince overlay otomatik eklenecek",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun stopAutoMonitor() {
        stopService(Intent(this, OverlayMonitorService::class.java))
        Toast.makeText(this, "İzleme durduruldu", Toast.LENGTH_SHORT).show()
    }

    // ---------------- Kanıt paneli ----------------

    private fun refreshEvidence() {
        val pkg = targetPackage
        val sb = StringBuilder()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

        sb.append("Zaman: $ts\n")
        sb.append("Test cihazı: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n")

        if (pkg == null) {
            sb.append("Hedef seçilmedi.\n")
            evidenceView.text = sb.toString()
            return
        }

        sb.append("Hedef paket: $pkg\n")
        val result = runCatching { ApkStaticScanner.scan(packageManager, pkg) }.getOrNull()
        if (result != null) {
            sb.append("Hedef uygulama: ${result.appLabel}\n")
            sb.append("Versiyon: ${result.versionName ?: "-"} (code ${result.versionCode})\n")
            sb.append("targetSdkVersion: ${result.targetSdk}\n")
            sb.append("APK okunabildi: ${if (result.apkReadable) "evet" else "HAYİR - " + (result.error ?: "")}\n")
            sb.append("filterTouchesWhenObscured referansı (statik tarama, heuristik): ")
            sb.append(
                when {
                    !result.apkReadable -> "belirlenemedi (APK okunamadı)"
                    result.referenceFound -> "BULUNDU — kodda PROGRAMATİK çağrı var (setFilterTouchesWhenObscured); hangi View'a uygulandığı runtime testiyle doğrulanmalı"
                    else -> "BULUNAMADI — ama bu YALNIZCA programatik çağrı yok demektir, XML'de tanımlanmış kullanımı GÖREMEZ (aşağıdaki nota bak). Kesin sonuç için reverse engineering gerekir."
                }
            )
            sb.append("\n")
        } else {
            sb.append("Paket bilgisi okunamadı.\n")
        }

        sb.append("Overlay izni (SYSTEM_ALERT_WINDOW): ")
        sb.append(if (Settings.canDrawOverlays(this)) "verilmiş (kullanıcı tarafından elle onaylandı)" else "VERİLMEMİŞ")
        sb.append("\n")
        sb.append("Kullanım erişimi izni (otomatik tetikleme için): ")
        sb.append(if (hasUsageAccess()) "verilmiş" else "verilmemiş")
        sb.append("\n")
        sb.append("Overlay durumu: ")
        sb.append(
            if (OverlayController.isShowing) {
                "GÖSTERİLİYOR (mod: ${if (OverlayController.touchable) "YAKALAYAN" else "GEÇİREN"}, x=${OverlayController.xPos}, y=${OverlayController.yPos})"
            } else {
                "overlay şu an gösterilmiyor"
            }
        )
        sb.append("\n\nNOT (ÖNEMLİ): filterTouchesWhenObscured bir AndroidManifest.xml özniteliği DEĞİLDİR ")
        sb.append("— manifest'te uygulama/bileşen tanımları olur, bu ise tek tek View'lara (layout ")
        sb.append("XML'de android:filterTouchesWhenObscured=\"true\" ya da kodda setFilterTouchesWhenObscured() ")
        sb.append("çağrısıyla) uygulanan bir özelliktir; manifest'e bakmak teknik olarak anlamsızdır.\n")
        sb.append("Yukarıdaki statik tarama SADECE programatik çağrıyı yakalar: derlenmiş (binary) layout ")
        sb.append("XML'de attribute İSİM olarak değil sayısal resource ID (0x01010314) olarak saklandığı için, ")
        sb.append("XML'de tanımlanan kullanımı GÖREMEZ. \"BULUNAMADI\" bu yüzden zayıf bir negatif sinyaldir.\n")
        sb.append("Kesin sonuç için APK'yı REVERSE ENGINEERING ile incele:\n")
        sb.append("  1) jadx-gui / apktool d ile APK'yı decompile et\n")
        sb.append("  2) res/layout/*.xml (insan-okunur hale getirilmiş) içinde android:filterTouchesWhenObscured ara\n")
        sb.append("  3) decompile edilmiş Java/Kotlin/smali kodunda setFilterTouchesWhenObscured çağrısı ara\n")
        sb.append("  4) hangi View'da kullanıldığını bulunca, o View'ı bu araçla hedefleyip runtime'da ")
        sb.append("gerçekten dokunuşu engelleyip engellemediğini doğrula (Frida ile FLAG_WINDOW_IS_OBSCURED ")
        sb.append("doğrulaması en kesinidir — bkz. README 'Doğrulama' bölümü).")

        evidenceView.text = sb.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        // BİLEREK overlay'i burada kaldırmıyoruz: hedef uygulamaya geçmek için
        // Geri tuşuna basmak (ya da sistemin Activity'yi arka planda öldürmesi)
        // onDestroy'u tetikler. Overlay burada kaldırılırsa, hedefe vardığında
        // overlay zaten yok olmuş olur -> "dokunuş geçmiyor" gibi görünür.
        // Overlay artık yalnızca "Overlay kaldır" butonuyla ya da process
        // tamamen öldüğünde kaybolur.
    }
}
