package com.ayham.navidrome

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared singletons. Content providers are created before Application.onCreate, so everything is
 * reached through [App.services] instead of being built in onCreate.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(SyncService.CHANNEL, "Sync and downloads", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(UpdateChecker.CHANNEL, "New versions", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    companion object {
        @Volatile private var instance: Services? = null

        fun services(ctx: Context): Services =
            instance ?: synchronized(this) {
                instance ?: Services(ctx.applicationContext).also { instance = it }
            }
    }
}

/** Progress shown on the main screen while the foreground service works. */
data class WorkStatus(
    val running: Boolean = false,
    val message: String = "",
    val error: String? = null,
)

class Services(val ctx: Context) {
    val settings = Settings(ctx)
    val db = LibraryDb(ctx)
    val cache = CacheManager(this)
    val covers = CoverCache(this)
    val lyrics = LyricsRepo(this)
    val sync = SyncManager(this)
    val scrobbler = Scrobbler(this)
    val updates = UpdateChecker(this)
    val status = MutableStateFlow(WorkStatus())

    /** Bumped whenever the library or cache changes, so the screen refreshes on its own. */
    val changes = MutableStateFlow(0L)

    fun changed() = changes.update { it + 1 }

    /** Set after a sync; the main screen sends Poweramp's rescan (Poweramp ignores it from the background). */
    val rescanPending = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        // Opening the database runs pending upgrades; one may need a Poweramp rescan.
        db.writableDatabase
        if (db.resendTags) rescanPending.set(true)
    }

    @Volatile private var clientKey: String? = null
    @Volatile private var cachedClient: SubsonicClient? = null

    /** Client for the saved server, rebuilt when the settings change. Null until a server is set up. */
    fun client(): SubsonicClient? {
        val s = settings
        if (s.serverUrl.isBlank() || s.token.isBlank()) return null
        // The pins are in the key so that clearing them (the trust switch turned off and on) drops the client
        // holding the old ones. Filling them in on the first connection rebuilds the client once; harmless.
        val addresses = s.addresses.map { ServerAddress(it, s.certPin(it)) }
        val key = "$addresses|${s.username}|${s.salt}|${s.token}|${s.trustAllCerts}"
        cachedClient?.let { if (clientKey == key) return it }
        return synchronized(this) {
            SubsonicClient(addresses, s.username, s.salt, s.token, s.trustAllCerts, s::setCertPin, ::changed).also {
                cachedClient = it
                clientKey = key
            }
        }
    }

    init {
        // Leaving home, coming back, or Tailscale going on or off: look for the best address again.
        // VPNs are left out of a request by default, and Tailscale is one.
        val anyNetwork = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { cachedClient?.recheck() }
            override fun onLost(network: Network) { cachedClient?.recheck() }
        }
        runCatching { ctx.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(anyNetwork, callback) }
            .onFailure { Log.w("Services", "network changes not watched: $it") } // a failed request still triggers a switch
    }

    val authority: String get() = ctx.packageName + ".provider"

    /**
     * Logging in to a different server or user: the old library, cached songs, covers, ratings and
     * unsent plays belong to the other account, so they go. Logging back in to the same account
     * (e.g. after a password change) keeps everything.
     */
    fun forgetLibrary() {
        cache.clear(keepOffline = false)
        covers.clear()
        db.clearLibrary()
        scrobbler.reset()
        sync.notifyChanged()
    }
}
