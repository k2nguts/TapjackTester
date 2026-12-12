package com.sec.tapjacktester

import android.content.pm.PackageManager
import java.io.File
import java.util.zip.ZipFile

/**
 * LIGHTWEIGHT static scan: searches the raw byte stream of the target APK's dex files and
 * compiled resources (resources.arsc, compiled .xml files under res/) for a
 * "filterTouchesWhenObscured" string reference.
 *
 * IMPORTANT CONCEPT CORRECTION: filterTouchesWhenObscured is NOT an AndroidManifest.xml
 * attribute. It's a property applied to individual Views (usually a Button/ViewGroup in a
 * layout XML) and never appears in the manifest at all. So checking "is it in the manifest"
 * is technically meaningless — the real signal is whether this attribute name appears in the
 * compiled dex bytecode (a setFilterTouchesWhenObscured call / attr name) or in compiled
 * layout XML files.
 *
 * This scan is ONLY A HEURISTIC, with a real blind spot:
 *   - String NOT FOUND -> only means no programmatic call was seen; it CANNOT see
 *                         XML-defined usage, since compiled layout XML stores the attribute
 *                         as a numeric resource ID, not its name. Weak negative signal.
 *   - String FOUND     -> shows the protection is used SOMEWHERE in the code, but does
 *                         NOT PROVE it's applied to the exact View on the sensitive screen.
 * Definitive proof only comes from a runtime test with this tool + a FLAG_WINDOW_IS_OBSCURED
 * check via Frida (see the README's "Verification" section).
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
            err = "Access to the APK file was denied: ${se.message}"
        } catch (io: Exception) {
            readable = false
            err = "Could not read the APK: ${io.message}"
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

    /** Searches a dex/resource byte array for an ASCII substring (dex MUTF-8 matches ASCII in the Latin range). */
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
