package com.ayham.navidrome

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

data class UiState(
    val configured: Boolean = false,
    val serverUrl: String = "",
    val addresses: List<String> = emptyList(),
    /** The address in use; null while none has answered. */
    val activeUrl: String? = null,
    val username: String = "",
    val serverVersion: String = "",
    val trustAllCerts: Boolean = false,
    val lastSync: Long = 0,
    val counts: LibraryCounts = LibraryCounts(0, 0, 0, 0, 0, 0),
    val albums: List<AlbumSummary> = emptyList(),
    val removed: List<SongRow> = emptyList(),
    val allOffline: Boolean = false,
    val prefetch: Prefetch = Prefetch.NEXT,
    val cacheLimitMb: Long = 0,
    val useAlbumSuffix: Boolean = false,
    val albumSuffix: String = "",
    val updateCheck: Boolean = true,
    /** A newer version of the app, if there is one. */
    val update: Release? = null,
    val scrobble: Boolean = true,
    val pendingScrobbles: Int = 0,
    val ratings: Boolean = true,
    val wifiOnlyDownloads: Boolean = true,
    val streamQuality: StreamQuality = StreamQuality.ORIGINAL,
    val lowerBitrate: Int = 128,
    val cacheLowerQualityFiles: Boolean = false,
    val lowerCachedFiles: Int = 0,
    val lowerCachedBytes: Long = 0,
    val connecting: Boolean = false,
    val connectError: String? = null,
    val addingAddress: Boolean = false,
    val addressError: String? = null,
    val toast: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val s = App.services(app)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state
    val work = s.status

    init {
        // Library or cache changed (sync, finished download, clear), or a job reported progress.
        viewModelScope.launch { s.changes.collect { refresh() } }
        viewModelScope.launch { s.status.collect { refresh() } }
    }

    fun refresh() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val st = s.settings
                val lowerCached = s.cache.cachedLowerStats()
                UiState(
                    configured = st.isConfigured,
                    serverUrl = st.serverUrl,
                    addresses = st.addresses,
                    activeUrl = s.client()?.activeUrl,
                    username = st.username,
                    serverVersion = st.serverVersion,
                    trustAllCerts = st.trustAllCerts,
                    lastSync = st.lastSync,
                    counts = s.db.counts(),
                    albums = s.db.albumSummaries(),
                    removed = s.db.removedSongs(),
                    allOffline = ("all" to "") in s.db.pins(),
                    prefetch = st.prefetch,
                    cacheLimitMb = st.cacheLimitMb,
                    useAlbumSuffix = st.useAlbumSuffix,
                    albumSuffix = st.albumSuffix,
                    updateCheck = s.updates.enabled,
                    update = s.updates.available,
                    scrobble = s.scrobbler.enabled,
                    pendingScrobbles = s.db.pendingScrobbles().size,
                    ratings = s.scrobbler.ratingsEnabled,
                    wifiOnlyDownloads = st.wifiOnlyDownloads,
                    streamQuality = st.streamQuality,
                    lowerBitrate = st.lowerBitrate,
                    cacheLowerQualityFiles = st.cacheLowerQualityFiles,
                    lowerCachedFiles = lowerCached.first,
                    lowerCachedBytes = lowerCached.second,
                )
            }
            // Refreshes overlap; only the library and settings fields come from here, so a toast or
            // connect state set meanwhile is not overwritten with an older copy.
            _state.update { cur -> 
                loaded.copy(
                    connecting = cur.connecting, connectError = cur.connectError,
                    addingAddress = cur.addingAddress, addressError = cur.addressError, toast = cur.toast,
                )
            }
        }
    }

    /**
     * Checks the login with a ping before saving anything, then starts the first sync. An address
     * without http:// or https:// is tried as https first; plain http is tried only for LAN addresses.
     */
    fun connect(url: String, user: String, password: String, trustAll: Boolean, onConnected: () -> Unit) {
        _state.update { it.copy(connecting = true, connectError = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (salt, token) = SubsonicClient.makeToken(password)
                    val typed = url.trim()
                    var error: Exception? = null
                    for (candidate in candidates(typed)) {
                        var pin = ""
                        val info = try {
                            SubsonicClient(listOf(ServerAddress(candidate)), user.trim(), salt, token, trustAll, { _, fp -> pin = fp }).ping()
                        } catch (e: SubsonicException) {
                            throw e // the server answered (e.g. wrong password): no other address to try
                        } catch (e: Exception) {
                            error = e
                            continue
                        }
                        val newUrl = SubsonicClient.normalizeUrl(candidate)
                        val st = s.settings
                        val saved = st.addresses
                        val known = saved.any { sameServer(it, newUrl) }
                        val sameAccount = saved.isEmpty() || (known && st.username == user.trim())
                        if (!sameAccount) {
                            s.forgetLibrary()
                            st.clearCertPins()
                        }
                        // The same account keeps its other addresses.
                        st.addresses = if (sameAccount && known) saved.map { if (sameServer(it, newUrl)) newUrl else it } else listOf(newUrl)
                        st.username = user.trim()
                        st.salt = salt
                        st.token = token
                        st.trustAllCerts = trustAll
                        st.setCertPin(newUrl, pin)
                        st.serverVersion = info.label
                        s.sync.notifyChanged()
                        return@runCatching
                    }
                    val e = error ?: java.io.IOException("No address to try")
                    if (!SubsonicClient.hasScheme(typed) && !SubsonicClient.isLocalAddress(typed)) {
                        throw java.io.IOException(
                            "Could not reach https://$typed (${e.message}). If the server only speaks plain http, " +
                                "type http:// in front; your login will then travel unencrypted.", e,
                        )
                    }
                    throw e
                }
            }
            _state.update { it.copy(connecting = false, connectError = result.exceptionOrNull()?.let { e -> e.message ?: e.toString() }) }
            if (result.isSuccess) {
                refresh()
                onConnected()
            }
        }
    }

    /**
     * Adds another address of the same server. One that answers must accept the saved login and have the
     * same songs; one that can't be reached from here (Tailscale is off, say) is saved as typed.
     */
    fun addAddress(url: String, onAdded: () -> Unit) {
        _state.update { it.copy(addingAddress = true, addressError = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val st = s.settings
                    val typed = url.trim()
                    var error: Exception? = null
                    var added: String? = null
                    for (candidate in candidates(typed)) {
                        val newUrl = SubsonicClient.normalizeUrl(candidate)
                        if (st.addresses.any { sameServer(it, newUrl) }) throw IOException("$newUrl is already in the list.")
                        var pin = ""
                        val client = SubsonicClient(
                            listOf(ServerAddress(newUrl)), st.username, st.salt, st.token, st.trustAllCerts, { _, fp -> pin = fp },
                        )
                        try {
                            client.ping()
                        } catch (e: SubsonicException) {
                            throw IOException("$newUrl refused the login: ${e.message}", e)
                        } catch (e: Exception) {
                            error = e
                            continue
                        }
                        val sample = s.db.sampleSongIds()
                        if (sample.isNotEmpty() && sample.none { client.hasSong(it) }) {
                            throw IOException("$newUrl has a different library. Only add other addresses of the same server.")
                        }
                        st.setCertPin(newUrl, pin)
                        added = newUrl
                        break
                    }
                    if (added == null) {
                        val e = error ?: IOException("No address to try")
                        val unreachable = e is SocketException || e is SocketTimeoutException || e is UnknownHostException
                        if (!unreachable) throw e
                        if (!SubsonicClient.hasScheme(typed)) {
                            throw IOException("$typed can't be reached right now. To save it anyway, type http:// or https:// in front.", e)
                        }
                        val newUrl = SubsonicClient.normalizeUrl(typed)
                        // Its certificate has to be seen once on a network where the address is really the server.
                        if (st.trustAllCerts && newUrl.startsWith("https://", true)) {
                            throw IOException("$newUrl can't be reached right now. Add it while it is, so its certificate can be remembered.", e)
                        }
                        added = newUrl
                        _state.update { it.copy(toast = "Saved. It didn't answer just now, so check it for typos.") }
                    }
                    st.addresses = st.addresses + added
                    s.client()?.locate()
                }
            }
            _state.update { it.copy(addingAddress = false, addressError = result.exceptionOrNull()?.let { e -> e.message ?: e.toString() }) }
            refresh()
            if (result.isSuccess) onAdded()
        }
    }

    fun removeAddress(url: String) = io {
        val left = s.settings.addresses - url
        if (left.isNotEmpty()) {
            s.settings.addresses = left
            s.settings.setCertPin(url, "")
            s.client()?.locate()
        }
    }

    fun moveAddressUp(url: String) = io {
        val list = s.settings.addresses.toMutableList()
        val i = list.indexOf(url)
        if (i > 0) {
            list.add(i - 1, list.removeAt(i))
            s.settings.addresses = list
            s.client()?.locate()
        }
    }

    /** Shows the address in use when the screen opens. */
    fun checkAddress() = io {
        s.client()?.run { recheck(); locate() }
    }

    fun checkForUpdate() = s.updates.checkIfDue()

    fun setUpdateCheck(on: Boolean) {
        s.updates.enabled = on
        s.updates.checkIfDue()
        refresh()
    }

    fun setScrobble(on: Boolean) {
        s.scrobbler.enabled = on
        refresh()
    }

    fun setRatings(on: Boolean) {
        s.scrobbler.ratingsEnabled = on
        refresh()
    }

    fun setWifiOnly(on: Boolean) {
        s.settings.wifiOnlyDownloads = on
        refresh()
    }

    fun setStreamQuality(q: StreamQuality) {
        s.settings.streamQuality = q
        refresh()
    }

    fun setLowerBitrate(kbps: Int) {
        s.settings.lowerBitrate = kbps
        refresh()
    }

    fun setCacheLowerQualityFiles(on: Boolean) {
        s.settings.cacheLowerQualityFiles = on
        refresh()
    }

    /** True once after a sync finished: time to ask Poweramp to rescan. */
    fun takeRescanPending(): Boolean = s.rescanPending.getAndSet(false)

    /** Sends plays that waited while offline. */
    fun flushScrobbles() = io { if (s.settings.isConfigured) s.scrobbler.flush() }

    /** Turning it on (again) pins the certificate the server presents next, e.g. after renewing it. */
    fun setTrustAll(on: Boolean) {
        s.settings.clearCertPins()
        s.settings.trustAllCerts = on
        refresh()
    }

    fun logout() {
        s.settings.logout()
        s.sync.notifyChanged()
        refresh()
    }

    fun setAlbumPinned(albumId: String, pinned: Boolean, startDownloads: () -> Unit) =
        io(after = { if (pinned) startDownloads() }) { s.db.setPin("album", albumId, pinned) }

    fun setAllOffline(on: Boolean, startDownloads: () -> Unit) =
        io(after = { if (on) startDownloads() }) { s.db.setPin("all", "", on) }

    fun clearCache(keepOffline: Boolean, onDone: () -> Unit) = io(after = onDone) {
        val freed = s.cache.clear(keepOffline)
        s.sync.notifyChanged()
        _state.update { it.copy(toast = "Freed ${formatBytes(freed)}") }
    }

    fun setPrefetch(p: Prefetch) {
        s.settings.prefetch = p
        refresh()
    }

    fun setCacheLimit(mb: Long) = io {
        s.settings.cacheLimitMb = mb.coerceAtLeast(0)
        s.cache.enforceLimit()
    }

    /** The suffix changes every album name, so every song is marked modified for Poweramp's rescan. */
    fun setAlbumSuffix(on: Boolean, suffix: String, onChanged: () -> Unit) {
        val st = s.settings
        if (st.useAlbumSuffix == on && st.albumSuffix == suffix) return
        st.useAlbumSuffix = on
        st.albumSuffix = suffix
        io(after = onChanged) {
            s.db.touchAllSongs()
            s.sync.notifyChanged()
        }
    }

    fun toastShown() {
        _state.update { it.copy(toast = null) }
    }

    /** Runs [block] off the main thread, then [after] on it (callbacks there may start activities). */
    private fun io(after: () -> Unit = {}, block: suspend () -> Unit) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { block() }
            after()
            refresh()
        }
    }
}

/** Without a scheme: https first, plain http only for home-network addresses. */
private fun candidates(typed: String): List<String> =
    if (SubsonicClient.hasScheme(typed)) listOf(typed)
    else listOfNotNull("https://$typed", "http://$typed".takeIf { SubsonicClient.isLocalAddress(typed) })

/** Same server whether or not the address was saved with a trailing slash or a different scheme case. */
private fun sameServer(a: String, b: String): Boolean =
    SubsonicClient.normalizeUrl(a).equals(SubsonicClient.normalizeUrl(b), ignoreCase = true)

fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "%.0f MB".format(b / (1L shl 20).toDouble())
    else -> "%.0f KB".format(b / 1024.0)
}
