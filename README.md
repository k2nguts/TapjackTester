# TapjackTester

Ayrı-uygulamalı (farklı UID) tapjacking / overlay test aracı. **Yalnızca kendine ait ya da test etmeye yazılı olarak yetkili olduğun uygulamalarda kullan.**

## Neden ayrı APK (Frida değil)
`filterTouchesWhenObscured` korumasının dayandığı `FLAG_WINDOW_IS_OBSCURED` bayrağı, örten pencere **farklı bir uid'ye** aitse set edilir. Hedefin kendi process'ine (Frida) view eklemek aynı pencere / aynı uid olduğu için bu koşulu hiç oluşturmaz. Gerçek saldırıyı üretmenin tek yolu farklı uid'li ayrı bir uygulamadır — bu araç odur.

## Derleme
JDK 17 gerekir. Sonra:

```bash
# Android Studio: File > Open > TapjackTester, sonra Run
# veya komut satırı:
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`assembleDebug` çıktısı debug anahtarıyla otomatik imzalıdır, direkt kurulur.

## Kullanım
1. TapjackTester'ı aç, overlay iznini ver (bu izni **kullanıcının elle verdiğini** rapora not et — severity'yi etkiler).
2. Hedef uygulamayı aç, dokunuşla sonuç doğuran hassas ekrana git.
3. TapjackTester'a geçmeden hedef önde kalsın; "GEÇİREN overlay ekle"yi tetikleyip (pratikte bir servis/alarm ile gecikmeli tetikleyebilirsin) Y kaydırıcısıyla dekoyu hedefin gerçek butonunun üstüne hizala.
4. Dekoya bas → hedef aksiyonu tetiklerse hijack doğrulandı.

### Modlar
- **GEÇİREN (pass-through):** `FLAG_NOT_TOUCHABLE`. Dekoy sadece görsel; dokunuş alttaki hedefe düşer. Eksik `filterTouchesWhenObscured`'ı kanıtlayan mod budur.
- **YAKALAYAN (capturing):** overlay dokunuşu kendi alır (tam-örtme aldatma demosu).

## Doğrulama (kök neden kanıtı)
Hedefi enstrümante edebiliyorsan (Frida ile kurban tarafında), obscured dokunuşun geldiğini ve yine de işlendiğini göster:

```js
// kurban process'i: dispatchTouchEvent / onTouch içinde
var FLAG_WINDOW_IS_OBSCURED = 0x1;
var obscured = (event.getFlags() & FLAG_WINDOW_IS_OBSCURED) !== 0;
console.log("obscured=" + obscured);   // overlay varken true olmalı, aksiyon yine tetiklenmeli
```

Kontrol testi: aynı ekranda `android:filterTouchesWhenObscured="true"` açıkken dokunuş düşürülür, aksiyon tetiklenmez. "Kapalıyken sömürülüyor / açıkken engelleniyor" karşılaştırması, kök nedeni eksik touch-filtering olarak kilitler.

## Mitigasyon notu (severity için)
Android 12+ (`setHideOverlayWindows(true)`), bazı sistem diyaloglarında overlay'in tamamen bloklanması gibi azaltımlar var. Test ettiğin Android sürümünü ve overlay'in hedef ekranın üstünde gerçekten görünebildiğini mutlaka belgele.

### Android 12+ (API 31) "untrusted touch" kuralı — platform seviyesi, uygulamadan bağımsız
Android 12 ile birlikte işletim sistemi, başka bir UID'nin penceresi tarafından kapsanan dokunuşları **varsayılan olarak** düşürür — bu, hedef uygulamanın `filterTouchesWhenObscured` kullanıp kullanmadığından TAMAMEN bağımsız, platformun kendi korumasıdır. İstisna: kapsayan (bizim overlay) pencerenin **`WindowManager.LayoutParams.alpha` değeri ≤ 0.8** ise dokunuş yine de geçer. Varsayılan `alpha` değeri `1.0` (tam opak) olduğu için, bunu açıkça set etmezsen GEÇİREN modu Android 12+'ta **hiç çalışmaz** — `FLAG_NOT_TOUCHABLE` koymuş olsan bile. Android 11 ve altında bu kural yok, orada fark etmez.

Bu proje bunu `OverlayController.kt`'de `alpha = 0.78f` ile karşılıyor. Kendi hedef/araç geliştirmende aynı sorunu yaşarsan (overlay görünüyor ama dokunuş geçmiyor, hedef "filterTouchesWhenObscured" kullanmıyor olsa bile) önce cihazın Android sürümünü kontrol et (`adb shell getprop ro.build.version.release`) — 12+ ise bu kural devrede demektir. Kanıt: `adb logcat` içinde dokunma anında `untrusted`/`occlu` geçen satırlar aranabilir.

Pentest raporunda bunu ayrı bir bulgu olarak not et: "Android < 12 cihazlarda dokunuş filtresi yoksa overlay her zaman çalışır; Android 12+ cihazlarda ek olarak saldırgan overlay'in alpha ≤ 0.8 tutması gerekir (uygulamanın savunması değil, platformun zayıf noktası — hâlâ sömürülebilir, sadece ekstra bir koşul)."

