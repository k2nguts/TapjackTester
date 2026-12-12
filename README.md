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

## v2: Hedef seçme, otomatik tetikleme, statik tarama ve kanıt paneli

v1'in eksikleri (manuel uygulama değiştirip elle hizalama, otomatik tetikleme yok, dokunuşun gerçekten geçtiğinin ekranda belgelenmemesi) için eklenenler:

### 1) Hedef uygulama seçici
"Hedef uygulama seç" butonu kurulu tüm uygulamaları listeler (`QUERY_ALL_PACKAGES` — bu araç sideload edildiği için Play politikası konusu değil). Paket adını elle yazmana gerek yok.

### 2) Otomatik tetikleme (gerçek saldırı senaryosuna daha yakın)
`OverlayMonitorService`, `UsageStatsManager` ile önplandaki paketi ~800ms'de bir kontrol eder; hedef önplana gelince overlay'i **kendiliğinden** ekler — sen TapjackTester'a hiç geri dönmeden. Bunun için:
- "Kullanım erişimi" özel izni (`PACKAGE_USAGE_STATS`) Ayarlar > Özel erişim'den elle verilmeli.
- Android 14+ cihazlarda `foregroundServiceType="specialUse"` ile çalışır (platformun zorunlu kıldığı bildirim gösterilir — bu, testin gizliliğini etkiler, raporda not et: gerçek bir saldırı uygulaması muhtemelen bu bildirimi gizlemeye çalışır veya farklı bir tetikleme yöntemi kullanır).

Bu hâlâ "silahlanmış" bir saldırı zinciri **değildir** — kullanıcıya görünür bir bildirim var ve kullanıcının kullanım-erişimi iznini elle vermesi gerekiyor. Amacı, manuel hizalama riskini ortadan kaldırıp testi tekrarlanabilir/güvenilir kılmak; "kullanıcı fark etmeden" iddiasını kanıtlamak değil.

### 3) Statik tarama (`ApkStaticScanner`) — ÖNEMLİ KAVRAM DÜZELTMESİ
`android:filterTouchesWhenObscured` **bir AndroidManifest.xml özniteliği değildir.** Tek tek View'lara (genelde bir layout XML'inde bir Button üzerinde) uygulanır ve manifest'te hiç görünmez. Bu yüzden "manifestte var mı" diye bakmak teknik olarak yanlıştır.

Bunun yerine uygulama, hedefin APK'sını (`ApplicationInfo.sourceDir`, genelde başka bir APK'yı okumak için root gerekmez) açıp dex + `resources.arsc` + derlenmiş `res/*.xml` içindeki ham byte'larda `"filterTouchesWhenObscured"` string'ini arar. Bu **sadece bir heuristik ve ciddi bir kör noktası var**:
- **BULUNDU** → korumanın kodda PROGRAMATİK olarak (`setFilterTouchesWhenObscured()` çağrısı) kullanıldığını gösterir, ama **hassas View'da aktif olduğunu kanıtlamaz** (başka bir ekranda kullanılmış olabilir).
- **BULUNAMADI** → **ZAYIF bir negatif sinyal**, "yok" demek değildir. Attribute çoğu zaman layout XML'de `android:filterTouchesWhenObscured="true"` olarak tanımlanır; APK derlenirken bu binary XML formatına girer ve attribute İSİM olarak değil sayısal resource ID (`0x01010314`) olarak saklanır — yani tarama bunu asla göremez. "Bulunamadı" sadece "kodda doğrudan çağrılmamış" demektir.

**Bu yüzden kesin sonuç için reverse engineering şart:**
1. APK'yı `jadx-gui` veya `apktool d <apk>` ile decompile et (ikisi de binary XML'i insan-okunur XML'e geri çevirir).
2. Decompile edilmiş `res/layout/*.xml` dosyalarında `android:filterTouchesWhenObscured` ara (artık metin olarak görünür).
3. Decompile edilmiş Java/Kotlin (jadx) ya da smali (apktool) kodunda `setFilterTouchesWhenObscured` çağrısı ara.
4. Hangi View'da/ekranda kullanıldığını bulunca, bu araçla tam o View'ı hedefleyip runtime'da gerçekten dokunuşu engelleyip engellemediğini doğrula — statik bulgu + runtime doğrulama birlikte kesin kanıttır, tek başına statik tarama (BULUNDU ya da BULUNAMADI, ikisi de) değildir.

Kesin kanıt hâlâ runtime testi + Frida'dır (yukarıdaki "Doğrulama" bölümü). Statik tarama sadece "nereye bakmaya başlamalı" ipucu verir, onun yerine geçmez.

### 4) Kanıt paneli (ekran görüntüsü için)
"Kanıtı yenile" butonu tek ekranda şunu gösterir: zaman damgası, cihaz/Android sürümü, hedef paket/versiyon/targetSdk, statik tarama sonucu, overlay izninin elle verildiği teyidi, kullanım-erişimi izni durumu, ve o anki overlay modu/konumu. Bunu ekran görüntüsü alıp rapora eklemek için tasarlandı — "dedim" değil, "ekranda yazıyor".

## v2.1: Kök neden bulundu — iki ayrı gerçek, emulator'de (API 30, x86_64) A/B testiyle doğrulandı

### Bulgu A — Android'in KENDİ anti-tapjacking koruması (bug değil, beklenen davranış)
Overlay'i Settings uygulamasının üzerinde test ederken hiçbir koşulda (hangi sırayla eklenirse eklensin) ekranda **hiç görünmedi**. `dumpsys window` çıktısında sebep net:

```
mPolicyVisibility=false ... mForceHideNonSystemOverlayWindow=true
```

Bu, Android'in `PRIVATE_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS` mekanizması: belirli "hassas" sistem pencereleri (izin diyalogları ve bu AOSP imajında görünüşe göre Settings'in tamamı) üçüncü parti SYSTEM_ALERT_WINDOW overlay'lerini **bilerek** gizler — tam olarak bu aracın simüle ettiği saldırıya karşı yerleşik savunma. **Sonuç: hedef "Settings" gibi korumalı bir sistem ekranıysa, overlay'in görünmemesi aracın bozuk olduğu anlamına gelmez — hedef zaten tapjacking'e karşı korunuyor demektir.** Raporda bunu ayrı bir pozitif bulgu olarak not et.

### Bulgu B — sıradan (korumasız) hedeflerde manuel overlay güvenilirliği
Sıradan bir uygulamada (Google Calendar ile test edildi, korumasız) `FLAG_NOT_TOUCHABLE` (GEÇİREN) overlay normal şartlarda görünür. Yine de daha güvenilir ve öngörülebilir olması için (ve otomatik moddaki mekanizmayla tutarlı olsun diye), manuel "Overlay ekle" butonları artık overlay'i doğrudan Activity'den değil, `OverlayMonitorService`'i hedefsiz ("ANY") modda başlatarak ekliyor: buton basılınca overlay HEMEN eklenmiyor, servis TapjackTester'dan **farklı bir uygulamaya geçildiğini gerçekten algıladıktan sonra** ekliyor. Bu da Kullanım erişimi iznini artık manuel mod için de gerekli kılıyor.

**Pratik sonuç:** "Dokunuş geçmiyor" şikayetin, test ettiğin hedefe göre iki olası açıklamadan biriyle çözülür:
- Hedef Settings gibi hassas bir sistem ekranıysa → platform zaten seni engelliyor, bu doğru/güvenli davranış, raporla.
- Hedef sıradan bir uygulamaysa → v2.1'deki manuel buton düzeltmesiyle artık güvenilir çalışıyor; "Overlay ekle" butonuna bas, sonra hedef uygulamaya geç, overlay orada otomatik belirir.

**Önemli sınır:** Bu davranış AOSP API 30 x86_64 emulator imajında doğrulandı. Gerçek cihazlarda (özellikle OEM ROM'larda: MIUI/ColorOS/EMUI/One UI) hangi ekranların bu korumayı taşıdığı ve ek kısıtlamalar farklı olabilir — her hedef cihaz/uygulamada ayrıca doğrula ve raporda cihaz/ROM/Android sürümünü belirt.
