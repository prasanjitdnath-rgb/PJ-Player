package com.pj.player

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

const val VOSK_MODELS_PAGE = "https://alphacephei.com/vosk/models"

/** Small (~40–50 MB) Vosk speech models, keyed by source-language code. */
val VOSK_MODELS = mapOf(
    "en" to "vosk-model-small-en-us-0.15",
    "hi" to "vosk-model-small-hi-0.22",
    "es" to "vosk-model-small-es-0.42",
    "fr" to "vosk-model-small-fr-0.22",
    "de" to "vosk-model-small-de-0.15",
    "ru" to "vosk-model-small-ru-0.22",
    "pt" to "vosk-model-small-pt-0.3",
    "ja" to "vosk-model-small-ja-0.22",
    "zh" to "vosk-model-small-cn-0.22",
)

fun voskModelUrl(lang: String) = "$VOSK_MODELS_PAGE/${VOSK_MODELS[lang]}.zip"

data class PackState(
    val label: String = "",
    val progress: Float = 0f,
    val running: Boolean = false,
    val error: String? = null,
)

/** Downloads + installs the offline pack: Vosk speech model + ML Kit translation models. */
class OfflinePackManager(private val context: Context) {
    private val _state = MutableStateFlow(PackState())
    val state: StateFlow<PackState> = _state

    private val root get() = File(context.filesDir, "vosk")
    fun modelDir(lang: String) = File(root, "model-$lang")
    fun isInstalled(lang: String) = File(modelDir(lang), "am").exists()

    suspend fun download(src: String, tgt: String) = withContext(Dispatchers.IO) {
        try {
            if (src !in VOSK_MODELS) error("No offline speech model for '$src'")
            if (!isInstalled(src)) downloadVosk(src)
            if (src != tgt) {
                _state.value = PackState("Downloading translation models…", 0.96f, true)
                for (code in listOf(src, tgt)) {
                    val tag = TranslateLanguage.fromLanguageTag(code) ?: continue
                    RemoteModelManager.getInstance()
                        .download(TranslateRemoteModel.Builder(tag).build(), DownloadConditions.Builder().build())
                        .await()
                }
            }
            _state.value = PackState("Offline pack ready", 1f, false)
        } catch (e: CancellationException) {
            _state.value = PackState()
            throw e
        } catch (t: Throwable) {
            _state.value = PackState(error = t.message ?: "Download failed")
        }
    }

    private fun downloadVosk(lang: String) {
        root.mkdirs()
        val zip = File(context.cacheDir, "vosk-$lang.zip")
        val conn = URL(voskModelUrl(lang)).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        if (conn.responseCode !in 200..299) error("Server returned ${conn.responseCode}")
        val total = conn.contentLengthLong
        var done = 0L
        conn.inputStream.use { input ->
            zip.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    val p = if (total > 0) done.toFloat() / total else 0f
                    _state.value = PackState("Downloading speech model… ${done / 1_048_576} MB", p * 0.85f, true)
                }
            }
        }
        _state.value = PackState("Unpacking…", 0.9f, true)
        val tmp = File(root, "tmp-$lang")
        tmp.deleteRecursively(); tmp.mkdirs()
        val canon = tmp.canonicalPath
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val out = File(tmp, e.name)
                require(out.canonicalPath.startsWith(canon)) { "Bad zip entry" }
                if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { zis.copyTo(it) } }
                e = zis.nextEntry
            }
        }
        val inner = tmp.listFiles()?.firstOrNull { it.isDirectory } ?: error("Model archive empty")
        modelDir(lang).deleteRecursively()
        check(inner.renameTo(modelDir(lang))) { "Could not install model" }
        tmp.deleteRecursively(); zip.delete()
    }
}
