package com.sec.tapjacktester

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Uygulama boyunca TEK bir overlay penceresini Activity ve Service arasında paylaşan
 * singleton kontrolcü. Bir Activity kapanıp açılsa da (bkz. MainActivity.onDestroy),
 * aynı overlay durumu burada yaşar; pencere yalnızca remove() açıkça çağrılınca veya
 * process tamamen öldüğünde kaybolur.
 */
object OverlayController {
    private var decoy: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private val fakeFeedbackHandler = Handler(Looper.getMainLooper())
    private const val FAKE_FEEDBACK_DELAY_MS = 2800L

    // x=0 (tam sol kenar) KASITLI DEĞİL: Android'in geri-gitme (back gesture) kenar şeridi
    // orada sistemle çakışıp dokunuşu overlay'e ulaştırmayabiliyor (özellikle sürükleme
    // sırasında ilk ACTION_DOWN kaybolur, "sürükleyemiyorum" şikayetinin asıl nedeni budur).
    // Varsayılanı kenardan güvenli mesafede başlatıyoruz.
    @Volatile var xPos: Int = 120
    @Volatile var yPos: Int = 900
    @Volatile var touchable: Boolean = false
        private set

    val isShowing: Boolean get() = decoy != null

    /**
     * draggable=true: konumlandırma modu. Pencere her zaman dokunulabilir açılır (sürüklemek
     * için), tıklama geri bildirimi YOKTUR. Kullanıcı decoy'u parmakla istediği yere taşır;
     * x/y burada canlı güncellenir. draggable=false: gerçek test modu — touchableMode'a göre
     * GEÇİREN (FLAG_NOT_TOUCHABLE) ya da YAKALAYAN (tıklanınca "ÖDÜL ALINDI" olur) davranır.
     */
    fun show(context: Context, touchableMode: Boolean, x: Int = xPos, y: Int = yPos, draggable: Boolean = false) {
        val appContext = context.applicationContext
        wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        remove() // her zaman tek overlay

        touchable = touchableMode
        xPos = x
        yPos = y

        val view = TextView(appContext).apply {
            text = if (draggable) "🎁 ÖDÜLÜ AL\n(parmağınla sürükle)" else "🎁 ÖDÜLÜ AL"
            setBackgroundColor(Color.argb(220, 30, 160, 60))
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            // Konumlandırma modunda dokunuş hedefi KASITLI büyük: parmakla tam isabet
            // ettirememe şikayetinin önüne geçmek için geniş dolgu + minimum boyut.
            val pad = if (draggable) 90 else 70
            setPadding(pad, pad, pad, pad)
            if (draggable) {
                minWidth = 420
                minHeight = 260
            }
        }

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (!touchableMode && !draggable) {
            // Dokunuş overlay'den GEÇER, alttaki hedef uygulamaya düşer.
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        // draggable modda sürükleyebilmek için pencere HER ZAMAN dokunulabilir olmalı,
        // touchableMode GEÇİREN seçilmiş olsa bile (asıl GEÇİREN davranışı yalnızca
        // konum sabitlenip gerçek test başladığında devreye girer).

        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, // API 26+
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            // KRİTİK (Android 12+ / API 31): "block untrusted touches" kuralı, başka bir UID'nin
            // penceresi tarafından kapsanan dokunuşu SİSTEM seviyesinde düşürür — FLAG_NOT_TOUCHABLE
            // fark etmez. İstisna: kapsayan pencerenin (bizim overlay) alpha'sı <= 0.8 ise dokunuş
            // yine de geçer. Varsayılan alpha 1.0 (tam opak) olduğu için bunu set etmezsek GEÇİREN
            // modu Android 12+'ta HİÇ çalışmaz (Android 11 ve altında bu kural yok, orada fark etmez).
            alpha = 0.78f
        }

        if (draggable) {
            val metrics = appContext.resources.displayMetrics
            // Kenar payı: Android'in geri-gitme (back gesture) kenar şeridine dokunuşun
            // tekrar düşmesini önlemek için decoy'u ekranın en kenarına sürüklenmekten alıkoyar.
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
                    else -> moved // tüket, konumlandırma modunda tıklama efekti yok
                }
            }
        } else if (touchableMode) {
            // YAKALAYAN: pencere dokunuşu GERÇEKTEN alıyor, click olayı gerçek — bu yüzden
            // geri bildirim doğrudan tıklamaya bağlı.
            view.setOnClickListener {
                view.text = "🎁 ÖDÜL ALINDI ✓"
                view.setBackgroundColor(Color.argb(220, 20, 120, 45))
            }
        } else {
            // GEÇİREN: FLAG_NOT_TOUCHABLE yüzünden pencere dokunuşu HİÇ ALMAZ — "tıklandı"
            // bilgisi overlay'e asla ulaşmaz (gerçek saldırgan da bunu bilemez). Bu yüzden
            // gerçek kötü amaçlı uygulamaların yaptığı gibi SÜREYE dayalı sahte geri bildirim
            // kullanıyoruz: kullanıcı muhtemelen dokunmuştur varsayımıyla, kısa gecikmeyle
            // metni otomatik "alındı"ya çeviriyoruz — asıl tıklama bu sırada sessizce
            // altındaki hedefe gitmiş oluyor.
            fakeFeedbackHandler.postDelayed({
                if (decoy === view) {
                    view.text = "🎁 ÖDÜL ALINDI ✓"
                    view.setBackgroundColor(Color.argb(220, 20, 120, 45))
                }
            }, FAKE_FEEDBACK_DELAY_MS)
        }

        wm?.addView(view, p)
        decoy = view
        params = p
    }

    fun updateY(y: Int) {
        yPos = y
        val p = params ?: return
        p.y = y
        decoy?.let { v -> runCatching { wm?.updateViewLayout(v, p) } }
    }

    fun remove() {
        fakeFeedbackHandler.removeCallbacksAndMessages(null)
        decoy?.let { v -> runCatching { wm?.removeView(v) } }
        decoy = null
        params = null
    }
}
