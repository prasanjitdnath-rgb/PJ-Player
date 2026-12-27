package com.pj.player

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Quietly tests channel links so offline ones can be hidden. Results are trusted for a few hours. */
object ChannelHealth {
    val alive = mutableStateMapOf<String, Boolean>()
    private val checkedAt = HashMap<String, Long>()
    private val http = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()

    fun reset() { alive.clear(); checkedAt.clear() }

    suspend fun check(ctx: Context, urls: List<String>) = coroutineScope {
        val net = ctx.getSystemService(ConnectivityManager::class.java)
        val gate = Semaphore(10)
        for (url in urls) {
            if (!url.startsWith("http") || System.currentTimeMillis() - (checkedAt[url] ?: 0L) < 6 * 3_600_000L) continue
            gate.acquire()
            launch {
                try {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            val call = http.newCall(Request.Builder().url(url).header("User-Agent", "VLC/3.0").build())
                            call.execute().use { it.isSuccessful }   // headers only; the stream is not downloaded
                        }.getOrDefault(false)
                    }
                    // without internet everything would look dead, so record nothing then
                    if (ok || net.activeNetwork != null) { alive[url] = ok; checkedAt[url] = System.currentTimeMillis() }
                } finally { gate.release() }
            }
        }
    }
}
