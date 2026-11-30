package app.epubtools

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Looks for a newer EPUB Tools release on GitHub when asked and links to its APK. Never downloads or installs anything itself. */
object UpdateChecker {
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/DanielCohen002/epub-tools/releases/latest"
    private const val TIMEOUT_MS = 15_000

    class Release(val version: String, val notes: String, val apkUrl: String)

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    /** Blocking; call off the main thread. */
    fun fetchLatestRelease(): Release {
        val connection = URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "EPUB-Tools")
            check(connection.responseCode == HttpURLConnection.HTTP_OK) { "GitHub answered ${connection.responseCode}" }
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val assets = json.getJSONArray("assets")
            val apkUrl = (0 until assets.length())
                .map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") }
                ?.getString("browser_download_url")
                ?: json.getString("html_url")
            return Release(json.getString("tag_name").removePrefix("v"), json.optString("body"), apkUrl)
        } finally {
            connection.disconnect()
        }
    }

    /** true when [latest] has a higher number than [current], comparing 1.1.0 style versions */
    fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    fun openDownload(ctx: Context, release: Release) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.apkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }
}
