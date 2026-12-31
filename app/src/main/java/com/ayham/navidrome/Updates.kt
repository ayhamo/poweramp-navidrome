package com.ayham.navidrome

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A published version. [download] is the APK, or the release page when it has none. */
data class Release(val version: String, val download: String, val page: String)

/**
 * Tells the user about a new version, since the app isn't in a store that would. Asks GitHub for the
 * latest release at most once a day, when the app is opened or Poweramp plays something. Each version
 * is notified once; the main screen keeps showing it until it is installed.
 */
class UpdateChecker(private val s: Services) {
    private val p = s.ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)
    @Volatile private var retryAt = 0L

    private val current: String by lazy {
        s.ctx.packageManager.getPackageInfo(s.ctx.packageName, 0).versionName.orEmpty()
    }

    var enabled: Boolean
        get() = p.getBoolean("enabled", true)
        set(v) = p.edit { putBoolean("enabled", v) }

    /** The newer version found by the last check, or null. */
    val available: Release?
        get() {
            val version = p.getString("version", null)?.takeIf { enabled && isNewer(it, current) } ?: return null
            return Release(version, p.getString("download", "")!!, p.getString("page", "")!!)
        }

    /** Returns at once; the check runs on its own thread. */
    fun checkIfDue() {
        val now = System.currentTimeMillis()
        // A last check in the future means the phone's clock was moved back.
        if (!enabled || now < retryAt || now - p.getLong("checked", 0) in 0 until DAY_MS) return
        if (!running.compareAndSet(false, true)) return
        thread(name = "update-check") {
            try {
                val r = fetch(LATEST)
                p.edit {
                    putString("version", r.version); putString("download", r.download); putString("page", r.page)
                    putLong("checked", now)
                }
                available?.let(::notifyOnce)
                s.changed()
            } catch (e: Exception) {
                retryAt = now + RETRY_MS
                Log.w(TAG, "update check failed: $e")
            } finally {
                running.set(false)
            }
        }
    }

    private fun notifyOnce(r: Release) {
        val nm = s.ctx.getSystemService(NotificationManager::class.java)
        if (p.getString("notified", null) == r.version || !nm.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(
            s.ctx, 0, Intent(Intent.ACTION_VIEW, Uri.parse(r.download)), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(s.ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Navidrome for Poweramp ${r.version} is out")
                .setContentText("Tap to download it")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
        p.edit { putString("notified", r.version) }
    }

    companion object {
        const val CHANNEL = "updates"
        private const val TAG = "UpdateChecker"
        private const val NOTIFICATION_ID = 2
        private const val DAY_MS = 24 * 60 * 60_000L
        private const val RETRY_MS = 60 * 60_000L
        private const val LATEST = "https://api.github.com/repos/ayhamo/poweramp-navidrome/releases/latest"
        private const val RELEASES = "https://github.com/ayhamo/poweramp-navidrome/releases/"

        /** Blocking. */
        fun fetch(url: String): Release =
            SubsonicClient.httpClient(trustAll = false).newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                parse(resp.body!!.string())
            }

        /** Links that don't point at this repository's releases are never opened. */
        fun parse(json: String): Release {
            val o = JSONObject(json)
            val page = o.getString("html_url")
            if (!page.startsWith(RELEASES)) throw IOException("unexpected release page $page")
            val assets = o.optJSONArray("assets")
            val apk = (0 until (assets?.length() ?: 0))
                .map { assets!!.getJSONObject(it).optString("browser_download_url") }
                .firstOrNull { it.startsWith(RELEASES) && it.endsWith(".apk") }
            return Release(o.getString("tag_name").removePrefix("v"), apk ?: page, page)
        }

        /** "1.10.0" is newer than "1.9.2". False when either isn't a plain version, e.g. a development build. */
        fun isNewer(version: String, than: String): Boolean {
            val a = numbers(version) ?: return false
            val b = numbers(than) ?: return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val d = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
                if (d != 0) return d > 0
            }
            return false
        }

        private fun numbers(v: String): List<Int>? = v.split('.').map { it.toIntOrNull() ?: return null }
    }
}
