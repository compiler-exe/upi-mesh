package com.upimesh.android.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A newer build published as a GitHub release asset named upi-mesh-<versionCode>.apk. */
data class UpdateInfo(val versionCode: Long, val versionName: String, val downloadUrl: String, val notes: String)

/**
 * Self-update from GitHub Releases:
 *  1. ask GitHub for the repo's latest release,
 *  2. find an asset called upi-mesh-<number>.apk; if <number> is higher than this app's versionCode,
 *     an update is available,
 *  3. on request, download it into the app's cache and hand it to Android's installer.
 * Android always shows its own "Install" confirmation for apps outside the Play Store.
 * Updates only install if they are signed with the same key (build them all on the same laptop).
 */
class Updater(private val context: Context) {

    companion object {
        /** owner/repo on GitHub. Change this if the repository moves. */
        const val REPO = "compiler-exe/upi-mesh"
        private val ASSET = Regex("""upi-mesh-(\d+)\.apk""")
    }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available: StateFlow<UpdateInfo?> = _available.asStateFlow()

    private val _progress = MutableStateFlow<Int?>(null) // download percent while downloading
    val progress: StateFlow<Int?> = _progress.asStateFlow()

    fun currentVersionCode(): Long =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    /** Silent if offline or GitHub is unreachable. */
    suspend fun check(): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val conn = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) return@withContext null
            val release = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            conn.disconnect()

            val assets = release.getJSONArray("assets")
            var best: UpdateInfo? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val code = ASSET.matchEntire(a.getString("name"))?.groupValues?.get(1)?.toLongOrNull() ?: continue
                if (best == null || code > best.versionCode) {
                    best = UpdateInfo(code, release.optString("tag_name", "v0.$code"), a.getString("browser_download_url"), release.optString("body", ""))
                }
            }
            val update = best?.takeIf { it.versionCode > currentVersionCode() }
            _available.value = update
            update
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Downloads the update and opens the installer. Returns a message for the user when something
     * needs their attention (e.g. allowing this app to install updates), otherwise null.
     */
    suspend fun downloadAndInstall(): String? {
        val update = _available.value ?: check() ?: return "You already have the latest version"

        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            return "Allow \"Install unknown apps\" for UPI Mesh, then come back and tap Update again"
        }

        val file = withContext(Dispatchers.IO) { download(update.downloadUrl) }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(install)
        return null
    }

    private fun download(url: String): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "upi-mesh-update.apk")
        val tmp = File(dir, "upi-mesh-update.apk.part")
        _progress.value = 0
        try {
            var conn = URL(url).openConnection() as HttpURLConnection
            // GitHub answers with a redirect to its file servers; follow it by hand to be safe.
            var hops = 0
            while (conn.responseCode in 300..399 && hops < 5) {
                val next = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                conn = URL(next).openConnection() as HttpURLConnection
                hops++
            }
            if (conn.responseCode != 200) throw IOException("Download failed (HTTP ${conn.responseCode})")
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) _progress.value = (done * 100 / total).toInt()
                    }
                }
            }
            conn.disconnect()
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) throw IOException("Could not save the update")
            return target
        } finally {
            _progress.value = null
        }
    }
}
