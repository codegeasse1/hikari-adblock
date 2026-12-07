package com.codegeasse1.hikariadblock.ui.httpsfiltering

/**
 * Identifies Android PWAs / WebAPKs (such as Google Chrome PWAs, Edge PWAs,
 * and Samsung Internet WebAPKs) that do not advertise generic `https://`
 * browser intent filters and would otherwise be missed by HTTPS MITM filtering.
 */
object PwaPackageDetector {

    const val META_RUNTIME_HOST = "org.chromium.webapk.shell_apk.runtimeHost"
    const val META_START_URL = "org.chromium.webapk.shell_apk.startUrl"
    private const val META_PREFIX = "org.chromium.webapk.shell_apk."

    fun isWebApkPackage(
        packageName: String,
        metaDataKeys: Collection<String> = emptyList(),
    ): Boolean {
        val pkg = packageName.lowercase()
        if (pkg.startsWith("org.chromium.webapk.")) return true
        if (pkg.contains(".webapk.")) return true
        return metaDataKeys.any { it.startsWith(META_PREFIX) }
    }

    fun resolveRuntimeHost(metaDataHost: String?, packageName: String): String? {
        val explicit = metaDataHost?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit

        val pkg = packageName.lowercase()
        return when {
            pkg.startsWith("com.sec.android.app.sbrowser.webapk.") -> "com.sec.android.app.sbrowser"
            pkg.startsWith("com.microsoft.emmx.webapk.") -> "com.microsoft.emmx"
            else -> null
        }
    }
}
