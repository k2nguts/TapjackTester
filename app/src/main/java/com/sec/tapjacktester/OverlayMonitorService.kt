package com.sec.tapjacktester

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Hedef uygulama önplana geldiğinde overlay'i OTOMATIK ekleyen foreground service.
 *
 * Bu, elle uygulama değiştirip Y kaydırıcısıyla hizalama gereksinimini ortadan
 * kaldırır: gerçek bir kötü amaçlı uygulama da hedefin önplana gelmesini bekleyip
 * sessizce overlay ekler, kullanıcı fark etmeden. UsageStatsManager ile önplandaki
 * paketi periyodik olarak kontrol eder (PACKAGE_USAGE_STATS özel izni kullanıcı
 * tarafından Ayarlar > Özel erişim > Kullanım erişimi'nden elle verilmelidir).
 */
class OverlayMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var targetPackage: String? = null
    private var touchableMode: Boolean = false
    private var xPos: Int = 0
    private var yPos: Int = 900
    private var triggered = false
    private val pollMs = 800L

    private val poller = object : Runnable {
        override fun run() {
            val fg = currentForegroundPackage()
            // targetPackage boşsa "ANY" modu: TapjackTester'dan FARKLI ilk uygulama önplana
            // gelince tetiklenir (manuel butonların kullandığı mod). Doluysa sadece o paket
            // önplana gelince tetiklenir (hedef seçiciyle kullanılan otomatik mod).
            val isMatch = if (targetPackage.isNullOrEmpty()) {
                fg != null && fg != packageName
            } else {
                fg == targetPackage
            }
            if (isMatch && !triggered) {
                triggered = true
                // KÖK NEDEN: emulator testinde doğrulandı ki bir FLAG_NOT_TOUCHABLE overlay,
                // sahibi uygulama HÂLÂ önplandayken eklenip SONRA arka plana düşerse, odak
                // kaybı anında WindowManagerService tarafından çizimi kesiliyor (dumpsys "var/
                // görünür" demeye devam etse de ekranda fiilen yok oluyor). Ama sahibi uygulama
                // ZATEN arka plandayken taze oluşturulan aynı pencere sorunsuz görünüyor. Bu
                // yüzden overlay'i burada, foreground-app değişikliği GERÇEKTEN algılandıktan
                // SONRA ekliyoruz — asla önceden/senkron değil.
                OverlayController.show(applicationContext, touchableMode, xPos, yPos)
            } else if (fg != null && !isMatch) {
                // Hedeften (ya da kendimizden) ayrıldı; bir sonraki gelişte yeniden tetiklenebilsin.
                triggered = false
            }
            handler.postDelayed(this, pollMs)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        targetPackage = intent?.getStringExtra(EXTRA_TARGET_PKG) // null => ANY modu
        touchableMode = intent?.getBooleanExtra(EXTRA_TOUCHABLE, touchableMode) ?: touchableMode
        xPos = intent?.getIntExtra(EXTRA_X, xPos) ?: xPos
        yPos = intent?.getIntExtra(EXTRA_Y, yPos) ?: yPos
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
                    NotificationChannel(channelId, "Tapjack İzleme", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("TapjackTester izliyor")
            .setContentText(
                if (targetPackage.isNullOrEmpty()) "Başka bir uygulamaya geçince overlay otomatik eklenecek"
                else "Hedef önplana gelince overlay otomatik eklenecek: $targetPackage"
            )
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_TARGET_PKG = "target_pkg" // verilmezse ANY modu (kendimiz dışında ilk uygulama)
        const val EXTRA_TOUCHABLE = "touchable"
        const val EXTRA_X = "x_pos"
        const val EXTRA_Y = "y_pos"
        private const val NOTIF_ID = 42
    }
}
