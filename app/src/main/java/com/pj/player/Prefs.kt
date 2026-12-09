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

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("pj_player", Context.MODE_PRIVATE)
        amoled = sp.getBoolean("amoled", true)
        favorites = (sp.getStringSet("fav", emptySet()) ?: emptySet()).mapNotNull { it.toLongOrNull() }.toSet()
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
    var dubSrc: String
        get() = sp.getString("dubSrc", "zh") ?: "zh"
        set(v) { sp.edit().putString("dubSrc", v).apply() }
    var lastVideoId: Long
        get() = sp.getLong("lastVideo", -1L)
        set(v) { sp.edit().putLong("lastVideo", v).apply() }
    var statusTree: String
        get() = sp.getString("statusTree", "") ?: ""
        set(v) { sp.edit().putString("statusTree", v).apply() }

    fun position(key: String): Long = sp.getLong("pos_${key.hashCode()}", 0L)
    fun setPosition(key: String, ms: Long) { sp.edit().putLong("pos_${key.hashCode()}", ms).apply() }

    // ---- private folder PIN ----
    private fun hashPin(p: String) =
        MessageDigest.getInstance("SHA-256").digest(("pj-player:$p").toByteArray()).joinToString("") { "%02x".format(it) }
    fun hasPin() = (sp.getString("pin", "") ?: "").isNotEmpty()
    fun savePin(pin: String) { sp.edit().putString("pin", hashPin(pin)).apply() }
    fun checkPin(pin: String) = sp.getString("pin", "") == hashPin(pin)

    // ---- network stream history ----
    fun recentUrls(): List<String> = (sp.getString("urls", "") ?: "").split('\n').filter { it.isNotBlank() }
    fun addRecentUrl(u: String) {
        val l = (listOf(u) + recentUrls().filter { it != u }).take(8)
        sp.edit().putString("urls", l.joinToString("\n")).apply()
    }
}
