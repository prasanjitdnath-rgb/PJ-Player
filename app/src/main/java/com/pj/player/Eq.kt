package com.pj.player

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ln
import kotlin.math.roundToInt

/** Gains in dB at 60 Hz, 230 Hz, 910 Hz, 3.6 kHz and 14 kHz — mapped onto however many bands the device offers. */
class EqPreset(val name: String, val gains: List<Float>)

object EqPresets {
    val all = listOf(
        EqPreset("Flat", listOf(0f, 0f, 0f, 0f, 0f)),
        EqPreset("Bass Boost", listOf(6f, 4f, 1f, 0f, 0f)),
        EqPreset("Treble Boost", listOf(0f, 0f, 0f, 3f, 6f)),
        EqPreset("Rock", listOf(4f, 2f, -1f, 3f, 4f)),
        EqPreset("Pop", listOf(-1f, 2f, 4f, 2f, -1f)),
        EqPreset("Jazz", listOf(3f, 1f, -1f, 2f, 4f)),
        EqPreset("Classical", listOf(3f, 2f, 0f, 2f, 3f)),
        EqPreset("Dance", listOf(6f, 3f, 0f, 2f, 3f)),
        EqPreset("Hip-Hop", listOf(5f, 4f, 0f, 1f, 3f)),
        EqPreset("Vocal", listOf(-3f, -1f, 4f, 3f, 0f)),
        EqPreset("Movie", listOf(4f, 2f, 0f, 2f, 3f)),
        EqPreset("Voice (dub)", listOf(-4f, -2f, 5f, 4f, 0f)),
    )
    fun byName(n: String) = all.firstOrNull { it.name == n } ?: all.first()
}

class AutoResult(val preset: EqPreset, val reason: String)

/** "Smart Auto EQ": picks a preset from what is playing (tags / title for music, content + dubbing for video). */
object AutoEq {
    private fun p(n: String) = EqPresets.byName(n)

    fun forMusic(genre: String?, title: String, artist: String): AutoResult {
        val g = (genre ?: "").lowercase()
        val t = "$title $artist".lowercase()
        fun has(text: String, vararg keys: String) = keys.any { text.contains(it) }
        return when {
            has(g, "rock", "metal", "punk", "grunge") -> AutoResult(p("Rock"), "rock genre")
            has(g, "hip", "rap", "r&b", "trap") -> AutoResult(p("Hip-Hop"), "hip-hop genre")
            has(g, "dance", "electronic", "edm", "house", "techno", "disco", "trance") -> AutoResult(p("Dance"), "dance / electronic genre")
            has(g, "jazz", "blues", "soul") -> AutoResult(p("Jazz"), "jazz genre")
            has(g, "classical", "instrumental", "orchestra", "carnatic", "hindustani", "ghazal", "devotional", "bhajan", "spiritual", "religious", "folk", "acoustic") ->
                AutoResult(p("Classical"), "acoustic / devotional genre")
            has(g, "speech", "podcast", "audiobook", "talk", "spoken") -> AutoResult(p("Vocal"), "spoken word")
            has(g, "pop", "bollywood", "soundtrack", "filmi", "indie", "k-pop", "j-pop") -> AutoResult(p("Pop"), "pop / film music")
            has(t, "remix", " dj ", "club", "edm") -> AutoResult(p("Dance"), "remix in the title")
            has(t, "bhajan", "stuti", "aarti", "mantra", "chalisa", "kirtan", "qawwali", "ghazal") -> AutoResult(p("Classical"), "devotional title")
            has(t, "podcast", "speech", "lecture", "audiobook") -> AutoResult(p("Vocal"), "speech title")
            else -> AutoResult(p("Pop"), "no genre tag — balanced default")
        }
    }

    fun forVideo(title: String, dubbing: Boolean): AutoResult {
        if (dubbing) return AutoResult(p("Voice (dub)"), "dubbing is on — clearer voices")
        val t = title.lowercase()
        return when {
            t.contains("concert") || t.contains("live ") || t.contains("song") || t.contains("music") || t.contains("mv") -> AutoResult(p("Pop"), "music video")
            t.contains("podcast") || t.contains("interview") || t.contains("lecture") || t.contains("news") -> AutoResult(p("Vocal"), "talk / speech")
            else -> AutoResult(p("Movie"), "movie sound")
        }
    }
}

/** Wraps Android's Equalizer + BassBoost + LoudnessEnhancer for one audio session. */
class EqController {
    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var loud: LoudnessEnhancer? = null
    private var session = 0

    var bandCount = 0; private set
    var minMb = -1500; private set
    var maxMb = 1500; private set
    var centers: IntArray = IntArray(0); private set
    var currentLevels: IntArray = IntArray(0); private set
    val available: Boolean get() = eq != null

    private val pts = doubleArrayOf(60.0, 230.0, 910.0, 3600.0, 14000.0)

    fun attach(sessionId: Int) {
        if (sessionId <= 0) return
        if (sessionId == session && eq != null) return
        release()
        session = sessionId
        runCatching {
            val e = Equalizer(0, sessionId)
            eq = e
            bandCount = e.numberOfBands.toInt()
            val r = e.bandLevelRange
            minMb = r[0].toInt(); maxMb = r[1].toInt()
            centers = IntArray(bandCount) { e.getCenterFreq(it.toShort()) / 1000 }
            currentLevels = IntArray(bandCount)
        }
        runCatching { bass = BassBoost(0, sessionId) }
        runCatching { loud = LoudnessEnhancer(sessionId) }
    }

    private fun gainAt(p: EqPreset, hz: Double): Double {
        if (hz <= pts.first()) return p.gains.first().toDouble()
        if (hz >= pts.last()) return p.gains.last().toDouble()
        for (i in 0 until pts.size - 1) {
            if (hz <= pts[i + 1]) {
                val t = (ln(hz) - ln(pts[i])) / (ln(pts[i + 1]) - ln(pts[i]))
                return p.gains[i] + (p.gains[i + 1] - p.gains[i]) * t
            }
        }
        return 0.0
    }

    private fun presetLevels(p: EqPreset) = IntArray(bandCount) { (gainAt(p, centers[it].toDouble()) * 100).roundToInt() }

    /** Re-applies the saved settings. [auto] is the preset Smart Auto EQ wants for the current content. */
    fun refresh(auto: EqPreset?) {
        val e = eq ?: return
        runCatching {
            val on = Prefs.eqOn
            e.setEnabled(on)
            val levels = when {
                Prefs.eqAuto && auto != null -> presetLevels(auto)
                Prefs.eqPreset == "Custom" && Prefs.eqBands.isNotBlank() ->
                    Prefs.eqBands.split(',').mapNotNull { it.toIntOrNull() }.let { l -> IntArray(bandCount) { l.getOrElse(it) { 0 } } }
                else -> presetLevels(EqPresets.byName(Prefs.eqPreset))
            }
            levels.forEachIndexed { i, mb -> if (i < bandCount) e.setBandLevel(i.toShort(), mb.coerceIn(minMb, maxMb).toShort()) }
            currentLevels = levels
            bass?.let { b ->
                b.setEnabled(on && Prefs.eqBass > 0)
                if (b.strengthSupported) b.setStrength(Prefs.eqBass.toShort())
            }
            loud?.let { l ->
                l.setTargetGain(Prefs.eqLoud)
                l.setEnabled(on && Prefs.eqLoud > 0)
            }
        }
    }

    fun release() {
        runCatching { eq?.release() }; runCatching { bass?.release() }; runCatching { loud?.release() }
        eq = null; bass = null; loud = null; session = 0
    }
}

private fun hzLabel(hz: Int) = if (hz >= 1000) "%.1f kHz".format(hz / 1000f) else "$hz Hz"

@Composable
fun EqualizerDialog(eq: EqController, auto: AutoResult?, onDismiss: () -> Unit) {
    var on by remember { mutableStateOf(Prefs.eqOn) }
    var isAuto by remember { mutableStateOf(Prefs.eqAuto) }
    var preset by remember { mutableStateOf(Prefs.eqPreset) }
    var bass by remember { mutableFloatStateOf(Prefs.eqBass.toFloat()) }
    var loud by remember { mutableFloatStateOf(Prefs.eqLoud.toFloat()) }
    var levels by remember { mutableStateOf(eq.currentLevels.toList()) }
    fun reapply() { eq.refresh(auto?.preset); levels = eq.currentLevels.toList() }
    LaunchedEffect(Unit) { reapply() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Equalizer") },
        text = {
            if (!eq.available) {
                Text("The equalizer isn't ready yet — start playback first. Some devices don't support audio effects.")
            } else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Equalizer", Modifier.weight(1f))
                    Switch(on, { on = it; Prefs.eqOn = it; reapply() })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Smart Auto EQ")
                        Text(
                            if (auto != null) "Now: ${auto.preset.name} (${auto.reason})" else "Chooses a preset for what is playing",
                            fontSize = 11.sp, color = Pj.dim,
                        )
                    }
                    Switch(isAuto, { isAuto = it; Prefs.eqAuto = it; reapply() })
                }
                if (!isAuto) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EqPresets.all.forEach { p ->
                        FilterChip(preset == p.name, { preset = p.name; Prefs.eqPreset = p.name; reapply() }, { Text(p.name) })
                    }
                }
                eq.centers.forEachIndexed { i, hz ->
                    val lv = levels.getOrElse(i) { 0 }
                    Text("${hzLabel(hz)}    ${"%+.1f".format(lv / 100f)} dB", fontSize = 12.sp)
                    Slider(
                        lv.toFloat(),
                        { v ->
                            val nl = levels.toMutableList()
                            nl[i] = v.roundToInt(); levels = nl
                            isAuto = false; preset = "Custom"
                            Prefs.eqAuto = false; Prefs.eqPreset = "Custom"; Prefs.eqBands = nl.joinToString(",")
                            eq.refresh(null)
                        },
                        valueRange = eq.minMb.toFloat()..eq.maxMb.toFloat(), enabled = on,
                    )
                }
                Text("Bass boost", fontSize = 12.sp)
                Slider(bass, { bass = it; Prefs.eqBass = it.roundToInt(); reapply() }, valueRange = 0f..1000f, enabled = on)
                Text("Loudness", fontSize = 12.sp)
                Slider(loud, { loud = it; Prefs.eqLoud = it.roundToInt(); reapply() }, valueRange = 0f..1500f, enabled = on)
                TextButton({
                    Prefs.eqAuto = true; Prefs.eqPreset = "Flat"; Prefs.eqBands = ""; Prefs.eqBass = 0; Prefs.eqLoud = 0
                    isAuto = true; preset = "Flat"; bass = 0f; loud = 0f; reapply()
                }) { Text("Reset") }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Done") } },
    )
}
