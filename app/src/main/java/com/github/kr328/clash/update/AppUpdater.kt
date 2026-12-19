package com.github.kr328.clash.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class AppUpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val changelog: String,
    val forceUpdate: Boolean,
)

class AppUpdater(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getManifestUrl(): String {
        val override = prefs.getString(KEY_CUSTOM_MANIFEST_URL, null)?.trim().orEmpty()
        return if (override.startsWith("https://", ignoreCase = true)) {
            override
        } else {
            DEFAULT_MANIFEST_URL
        }
    }

    fun setCustomManifestUrl(url: String?) {
        val cleaned = url?.trim().orEmpty()
        prefs.edit().apply {
            if (cleaned.isEmpty()) remove(KEY_CUSTOM_MANIFEST_URL)
            else putString(KEY_CUSTOM_MANIFEST_URL, cleaned)
        }.apply()
    }

    fun isPlaceholderUrl(): Boolean {
        return getManifestUrl().contains(PLACEHOLDER_HOST, ignoreCase = true)
    }

    fun shouldAutoCheck(): Boolean {
        if (isPlaceholderUrl()) return false
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        return System.currentTimeMillis() - last >= AUTO_CHECK_INTERVAL_MS
    }

    fun getCurrentVersionCode(): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return PackageInfoCompat.getLongVersionCode(info)
    }

    fun getCurrentVersionName(): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.versionName ?: "0"
    }

    suspend fun checkForUpdate(): AppUpdateInfo? = withContext(Dispatchers.IO) {
        val manifestUrl = getManifestUrl()
        if (!manifestUrl.startsWith("https://", ignoreCase = true)) {
            throw IllegalArgumentException("URL server update harus menggunakan HTTPS")
        }
        if (manifestUrl.contains(PLACEHOLDER_HOST, ignoreCase = true)) {
            throw IllegalStateException("Domain server update belum dikonfigurasi")
        }

        val body = fetchTextHttps(manifestUrl)
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            throw IOException("Format version.json tidak valid")
        }

        prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()

        val remoteCode = json.optLong("versionCode", 0L)
        val remoteName = json.optString("versionName", "").trim()
        val changelog = json.optString("changelog", "").trim()
        val forceUpdate = json.optBoolean("forceUpdate", false)

        val (resolvedUrl, resolvedSha) = resolveApkForDevice(json)
        if (remoteCode <= 0L || resolvedUrl.isEmpty()) {
            throw IOException("Metadata version.json tidak lengkap")
        }
        if (!resolvedUrl.startsWith("https://", ignoreCase = true)) {
            throw IOException("URL unduhan APK harus menggunakan HTTPS")
        }

        if (remoteCode <= getCurrentVersionCode()) {
            return@withContext null
        }

        AppUpdateInfo(
            versionCode = remoteCode,
            versionName = remoteName.ifEmpty { remoteCode.toString() },
            apkUrl = resolvedUrl,
            sha256 = resolvedSha,
            changelog = changelog,
            forceUpdate = forceUpdate,
        )
    }

    suspend fun downloadAndVerifyApk(
        info: AppUpdateInfo,
        onProgress: (percent: Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, UPDATES_DIR).apply {
            if (exists()) {
                listFiles()?.forEach { old ->
                    if (old.isFile) old.delete()
                }
            } else {
                mkdirs()
            }
        }

        val targetFile = File(updatesDir, "rzkstore-${info.versionCode}.apk")
        val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Gagal mengunduh APK (HTTP $code)")
            }

            val totalBytes = conn.contentLengthLongCompat()
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReported = -1

            conn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read

                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress(pct)
                            }
                        } else if (lastReported != -1) {
                            lastReported = -1
                            onProgress(-1)
                        }
                    }
                }
            }

            val actualSha = digest.digest().toHexLower()
            if (info.sha256.isNotBlank() && !actualSha.equals(info.sha256.trim(), ignoreCase = true)) {
                targetFile.delete()
                throw IOException("Verifikasi SHA-256 file APK tidak cocok")
            }

            onProgress(100)
            targetFile
        } catch (e: Exception) {
            targetFile.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun canRequestPackageInstalls(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun buildInstallPermissionIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildInstallApkIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.update.provider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun resolveApkForDevice(json: JSONObject): Pair<String, String> {
        val apksObj = json.optJSONObject("apks")
        if (apksObj != null) {
            for (abi in Build.SUPPORTED_ABIS) {
                val entry = apksObj.optJSONObject(abi) ?: continue
                val url = entry.optString("url", "").trim()
                if (url.isNotEmpty()) {
                    return url to entry.optString("sha256", "").trim()
                }
            }
            val universal = apksObj.optJSONObject("universal")
            if (universal != null) {
                val url = universal.optString("url", "").trim()
                if (url.isNotEmpty()) {
                    return url to universal.optString("sha256", "").trim()
                }
            }
        }
        return json.optString("apkUrl", "").trim() to json.optString("sha256", "").trim()
    }

    private fun fetchTextHttps(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Gagal mengecek pembaruan (HTTP $code)")
            }
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun HttpURLConnection.contentLengthLongCompat(): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            contentLengthLong
        } else {
            contentLength.toLong()
        }
    }

    private fun ByteArray.toHexLower(): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    companion object {
        private const val PLACEHOLDER_HOST = "yourdomain.com"
        const val DEFAULT_MANIFEST_URL = "https://update.$PLACEHOLDER_HOST/version.json"

        private const val PREFS_NAME = "app_updater"
        private const val KEY_LAST_CHECK_MS = "last_check_ms"
        private const val KEY_CUSTOM_MANIFEST_URL = "custom_manifest_url"
        private const val UPDATES_DIR = "updates"
        private const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    }
}
