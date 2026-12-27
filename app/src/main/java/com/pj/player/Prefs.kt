package com.pj.player

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.MessageDigest

object Prefs {
    private lateinit var sp: SharedPreferences

    var amoled by mutableStateOf(true); private set
    var favorites by mutableStateOf<Set<Long>>(emptySet()); private set
    var iptvFavs by mutableStateOf<Set<String>>(emptySet()); private set

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("pj_player", Context.MODE_PRIVATE)
        amoled = sp.getBoolean("amoled", true)
        favorites = (sp.getStringSet("fav", emptySet()) ?: emptySet()).mapNotNull { it.toLongOrNull() }.toSet()
        iptvFavs = (sp.getStringSet("iptvFav", emptySet()) ?: emptySet()).toSet()
    }

    fun toggleIptvFav(url: String) {
        val now = if (url in iptvFavs) iptvFavs - url else iptvFavs + url
        iptvFavs = now
        sp.edit().putStringSet("iptvFav", now).apply()
    }

    // NOTE: must not be named setAmoled(): the property above already generates that JVM setter.
    fun updateAmoled(v: Boolean) { amoled = v; sp.edit().putBoolean("amoled", v).apply() }

    fun toggleFavorite(id: Long): Boolean {
        val now = if (id in favorites) favorites - id else favorites + id
        favorites = now
        sp.edit().putStringSet("fav", now.map { it.toString() }.toSet()).apply()
        return id in now
    }

    var videosDefault: Boolean
        get() = sp.getBoolean("videosDefault", true)
        set(v) { sp.edit().putBoolean("videosDefault", v).apply() }
    var lastTab: Int
        get() = sp.getInt("lastTab", 0)
        set(v) { sp.edit().putInt("lastTab", v).apply() }
    var softwareDecoder: Boolean
        get() = sp.getBoolean("swDecoder", false)
        set(v) { sp.edit().putBoolean("swDecoder", v).apply() }
    var popupPlay: Boolean
        get() = sp.getBoolean("popup", true)
        set(v) { sp.edit().putBoolean("popup", v).apply() }
    var resume: Boolean
        get() = sp.getBoolean("resume", true)
        set(v) { sp.edit().putBoolean("resume", v).apply() }
    var gridMode: Boolean
        get() = sp.getBoolean("grid", false)
        set(v) { sp.edit().putBoolean("grid", v).apply() }
    var dubSource: String
        get() = sp.getString("dubSource", "auto") ?: "auto"
        set(v) { sp.edit().putString("dubSource", v).apply() }
    /** 0 = Vosk (any Android), 1 = Android on-device SpeechRecognizer (Android 13+). */
    var dubEngine: Int
        get() = sp.getInt("dubEngine", 0)
        set(v) { sp.edit().putInt("dubEngine", v).apply() }
    /** 0 = original audio, 1 = dubbed voice. */
    var dubBalance: Float
        get() = sp.getFloat("dubBalance1", 1f)
        set(v) { sp.edit().putFloat("dubBalance1", v).apply() }
    /** 0 = auto (by video shape), 1 = sensor, 2 = landscape, 3 = portrait. */
    var orientationMode: Int
        get() = sp.getInt("orientation", 0)
        set(v) { sp.edit().putInt("orientation", v).apply() }
    var lastVideoId: Long
        get() = sp.getLong("lastVideo", -1L)
        set(v) { sp.edit().putLong("lastVideo", v).apply() }
    var statusTree: String
        get() = sp.getString("statusTree", "") ?: ""
        set(v) { sp.edit().putString("statusTree", v).apply() }

    private var playedVersion by androidx.compose.runtime.mutableIntStateOf(0)   // redraws NEW tags and counts
    fun isPlayed(key: String): Boolean {
        playedVersion
        return sp.getStringSet("played", null)?.contains(key) == true
    }
    fun markPlayed(key: String) {
        val set = sp.getStringSet("played", null).orEmpty()
        if (key in set) return
        sp.edit().putStringSet("played", set + key).apply()
        playedVersion++
    }
    fun position(key: String): Long = sp.getLong("pos_${key.hashCode()}", 0L)
    fun setPosition(key: String, ms: Long) { sp.edit().putLong("pos_${key.hashCode()}", ms).apply() }

    // ---- private folder PIN ----
    private fun hashPin(p: String) =
        MessageDigest.getInstance("SHA-256").digest(("pj-player:$p").toByteArray()).joinToString("") { "%02x".format(it) }
    fun hasPin() = (sp.getString("pin", "") ?: "").isNotEmpty()
    fun savePin(pin: String) { sp.edit().putString("pin", hashPin(pin)).apply() }
    fun checkPin(pin: String) = sp.getString("pin", "") == hashPin(pin)

    // ---- network stream history ----
    /** null clears the whole list. */
    fun removeRecentUrl(u: String?) {
        val l = if (u == null) emptyList() else recentUrls().filter { it != u }
        sp.edit().putString("urls", l.joinToString("\n")).apply()
    }
    fun recentUrls(): List<String> = (sp.getString("urls", "") ?: "").split('\n').filter { it.isNotBlank() }
    fun addRecentUrl(u: String) {
        val l = (listOf(u) + recentUrls().filter { it != u }).take(8)
        sp.edit().putString("urls", l.joinToString("\n")).apply()
    }

    /** 0 = offline on-device STS, 1 = online streaming STS. */
    var dubMode: Int
        get() = sp.getInt("dubMode", 0)
        set(v) { sp.edit().putInt("dubMode", v).apply() }
    /** 0 = Gemini Live, 1 = OpenAI Realtime. */
    /** Music folders the user unticked; null until first chosen. */
    var hiddenMusicFolders: Set<String>?
        get() = sp.getStringSet("hiddenMusicFolders", null)?.toSet()
        set(v) { sp.edit().putStringSet("hiddenMusicFolders", v).apply() }
    /** 0 newest, 1 oldest, 2 largest, 3 smallest, 4 type */
    var videoSort: Int
        get() = sp.getInt("videoSort", 0)
        set(v) { sp.edit().putInt("videoSort", v).apply() }
    var askedManageMedia: Boolean
        get() = sp.getBoolean("askedManageMedia", false)
        set(v) { sp.edit().putBoolean("askedManageMedia", v).apply() }
    var holdSpeed: Float
        get() = sp.getFloat("holdSpeed", 2f)
        set(v) { sp.edit().putFloat("holdSpeed", v).apply() }
    var backgroundPlay: Boolean
        get() = sp.getBoolean("backgroundPlay", false)
        set(v) { sp.edit().putBoolean("backgroundPlay", v).apply() }
    var artDownload: Boolean
        get() = sp.getBoolean("artDownload", false)
        set(v) { sp.edit().putBoolean("artDownload", v).apply() }
    var artistImages: Boolean
        get() = sp.getBoolean("artistImages", false)
        set(v) { sp.edit().putBoolean("artistImages", v).apply() }
    var artHiRes: Boolean
        get() = sp.getBoolean("artHiRes", false)
        set(v) { sp.edit().putBoolean("artHiRes", v).apply() }
    var artMissed: Set<String>
        get() = sp.getStringSet("artMissed", null).orEmpty()
        set(v) { sp.edit().putStringSet("artMissed", v).apply() }
    var dubProvider: Int
        get() = sp.getInt("dubProvider", 0)
        set(v) { sp.edit().putInt("dubProvider", v).apply() }
    // NOTE: plain SharedPreferences — use EncryptedSharedPreferences for production.
    var apiKey: String
        get() = sp.getString("apiKey", "") ?: ""
        set(v) { sp.edit().putString("apiKey", v).apply() }
    var apiModel: String
        get() = sp.getString("apiModel", "") ?: ""
        set(v) { sp.edit().putString("apiModel", v).apply() }
    var iptvJson: String
        get() = sp.getString("iptv", "[]") ?: "[]"
        set(v) { sp.edit().putString("iptv", v).apply() }

    // ---- equalizer ----
    var eqOn: Boolean
        get() = sp.getBoolean("eqOn", true)
        set(v) { sp.edit().putBoolean("eqOn", v).apply() }
    var eqAuto: Boolean
        get() = sp.getBoolean("eqAuto", true)
        set(v) { sp.edit().putBoolean("eqAuto", v).apply() }
    var eqPreset: String
        get() = sp.getString("eqPreset", "Flat") ?: "Flat"
        set(v) { sp.edit().putString("eqPreset", v).apply() }
    /** Custom band levels in millibel, comma separated. */
    var eqBands: String
        get() = sp.getString("eqBands", "") ?: ""
        set(v) { sp.edit().putString("eqBands", v).apply() }
    var eqBass: Int
        get() = sp.getInt("eqBass", 0)
        set(v) { sp.edit().putInt("eqBass", v).apply() }
    var eqLoud: Int
        get() = sp.getInt("eqLoud", 0)
        set(v) { sp.edit().putInt("eqLoud", v).apply() }

    var iptvSeeded: Boolean
        get() = sp.getBoolean("iptvSeeded", false)
        set(v) { sp.edit().putBoolean("iptvSeeded", v).apply() }
}
