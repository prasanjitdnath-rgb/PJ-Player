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

/** Small (~40–50 MB) Vosk speech models for the offline source languages. */
val VOSK_MODELS = mapOf(
    "en" to "vosk-model-small-en-us-0.15",
    "ja" to "vosk-model-small-ja-0.22",
    "zh" to "vosk-model-small-cn-0.22",
    "ko" to "vosk-model-small-ko-0.22",
)

fun voskModelUrl(lang: String) = "$VOSK_MODELS_PAGE/${VOSK_MODELS[lang]}.zip"

data class PackState(
    val label: String = "",
    val progress: Float = 0f,
    val running: Boolean = false,
    val error: String? = null,
)

/**
 * Offline language packs: checks what is installed, downloads Vosk speech models (with progress) and ML Kit translation
 * models via RemoteModelManager. (Translator instances are cached in [MlKitOfflineTranslator] and closed in onCleared.)
 */
class OfflineModelManager(private val ctx: Context) {
    private val _state = MutableStateFlow(PackState())
    val state: StateFlow<PackState> = _state

    private val root get() = File(ctx.filesDir, "vosk")
    fun voskDir(lang: String) = File(root, "model-$lang")
    fun isVoskInstalled(lang: String) = File(voskDir(lang), "am").exists()

    suspend fun isTranslationDownloaded(lang: String): Boolean = runCatching {
        val tag = TranslateLanguage.fromLanguageTag(lang) ?: return@runCatching false
        RemoteModelManager.getInstance().isModelDownloaded(TranslateRemoteModel.Builder(tag).build()).await()
    }.getOrDefault(false)

    /** Downloads the speech models for [langs] and the translation models for [langs] + Hindi. */
    suspend fun downloadPack(langs: Collection<String>) = withContext(Dispatchers.IO) {
        val speech = langs.filter { it in VOSK_MODELS }
        val translate = (speech + "hi").distinct()
        val steps = speech.size + translate.size
        var done = 0
        try {
            for (lang in speech) {
                if (!isVoskInstalled(lang)) downloadVosk(lang) { frac ->
                    _state.value = PackState("Downloading ${langName(lang)} speech model…", (done + frac) / steps, true)
                }
                done++
            }
            for (lang in translate) {
                _state.value = PackState("Downloading ${langName(lang)} translation model…", done.toFloat() / steps, true)
                val tag = TranslateLanguage.fromLanguageTag(lang)
                if (tag != null) {
                    RemoteModelManager.getInstance()
                        .download(TranslateRemoteModel.Builder(tag).build(), DownloadConditions.Builder().build()).await()
                }
                done++
            }
            _state.value = PackState("Offline pack ready", 1f, false)
        } catch (e: CancellationException) {
            _state.value = PackState(); throw e
        } catch (t: Throwable) {
            _state.value = PackState(error = t.message ?: "Download failed")
        }
    }

    private fun downloadVosk(lang: String, onProgress: (Float) -> Unit) {
        root.mkdirs()
        val zip = File(ctx.cacheDir, "vosk-$lang.zip")
        val conn = URL(voskModelUrl(lang)).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        if (conn.responseCode !in 200..299) error("Server returned ${conn.responseCode} for ${VOSK_MODELS[lang]} — update the model name in OfflinePackManager.kt")
        val total = conn.contentLengthLong
        var got = 0L
        conn.inputStream.use { input ->
            zip.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); got += n
                    if (total > 0) onProgress(0.9f * got / total)
                }
            }
        }
        onProgress(0.92f)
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
        voskDir(lang).deleteRecursively()
        check(inner.renameTo(voskDir(lang))) { "Could not install model" }
        tmp.deleteRecursively(); zip.delete()
        onProgress(1f)
    }
}
