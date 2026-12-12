package com.sec.tapjacktester

import android.content.pm.PackageManager
import java.io.File
import java.util.zip.ZipFile

/**
 * HAFİF statik tarama: hedef APK'nın dex ve derlenmiş kaynaklarının (resources.arsc,
 * res/ klasöründeki derlenmiş .xml dosyaları) ham byte akışında "filterTouchesWhenObscured"
 * string referansını arar.
 *
 * ÖNEMLİ KAVRAM DÜZELTMESİ: filterTouchesWhenObscured bir AndroidManifest.xml
 * özniteliği DEĞİLDİR. Tek tek View'lara (genelde layout XML'de bir Button/ViewGroup
 * üzerinde) uygulanan bir özelliktir ve manifest'te hiçbir şekilde görünmez. Bu yüzden
 * "manifest'te var mı" diye bakmak teknik olarak anlamsızdır — gerçek sinyal derlenmiş
 * dex bytecode'unda (setFilterTouchesWhenObscured çağrısı / attr adı) veya derlenmiş
 * layout XML'lerinde bu attribute adının geçip geçmemesidir.
 *
 * Bu tarama SADECE BİR HEURİSTİKTİR:
 *   - String BULUNAMADI  -> uygulama bu korumayı HİÇBİR YERDE kullanmıyor demektir
 *                           (güçlü, güvenilir negatif sinyal).
 *   - String BULUNDU     -> korumanın KODDA bir yerde kullanıldığını gösterir ama
 *                           TAM OLARAK HASSAS EKRANDAKİ View'a uygulandığını KANITLAMAZ.
 * Kesin kanıt yalnızca bu araçla yapılan runtime testi + Frida ile FLAG_WINDOW_IS_OBSCURED
 * doğrulamasından gelir (bkz. README "Doğrulama" bölümü).
 */
object ApkStaticScanner {

    data class ScanResult(
        val packageName: String,
        val appLabel: String,
        val versionName: String?,
        val versionCode: Long,
        val targetSdk: Int,
        val apkReadable: Boolean,
        val referenceFound: Boolean,
        val scannedBytes: Long,
        val error: String? = null
    )

    private const val NEEDLE = "filterTouchesWhenObscured"

    fun scan(pm: PackageManager, packageName: String): ScanResult {
        val appInfo = pm.getApplicationInfo(packageName, 0)
        val pkgInfo = pm.getPackageInfo(packageName, 0)
        val label = pm.getApplicationLabel(appInfo).toString()
        val versionCode = if (android.os.Build.VERSION.SDK_INT >= 28) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }

        val apkPath = appInfo.sourceDir
        var found = false
        var readable = true
        var scanned = 0L
        var err: String? = null

        try {
            ZipFile(File(apkPath)).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    val name = e.name
                    val relevant = name == "resources.arsc" ||
                        (name.startsWith("classes") && name.endsWith(".dex")) ||
                        (name.startsWith("res/") && name.endsWith(".xml"))
                    if (!relevant) continue
                    val bytes = zip.getInputStream(e).use { it.readBytes() }
                    scanned += bytes.size
                    if (containsAscii(bytes, NEEDLE)) {
                        found = true
                        break
                    }
                }
            }
        } catch (se: SecurityException) {
            readable = false
            err = "APK dosyasına erişim engellendi: ${se.message}"
        } catch (io: Exception) {
            readable = false
            err = "APK okunamadı: ${io.message}"
        }

        return ScanResult(
            packageName = packageName,
            appLabel = label,
            versionName = pkgInfo.versionName,
            versionCode = versionCode,
            targetSdk = appInfo.targetSdkVersion,
            apkReadable = readable,
            referenceFound = found,
            scannedBytes = scanned,
            error = err
        )
    }

    /** Dex/kaynak byte dizisinde ASCII alt-dizi arar (dex MUTF-8 Latin aralığında ASCII ile aynıdır). */
    private fun containsAscii(haystack: ByteArray, needle: String): Boolean {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (n.isEmpty() || haystack.size < n.size) return false
        outer@ for (i in 0..haystack.size - n.size) {
            for (j in n.indices) {
                if (haystack[i + j] != n[j]) continue@outer
            }
            return true
        }
        return false
    }
}
