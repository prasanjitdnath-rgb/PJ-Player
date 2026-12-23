package com.pj.player

import android.content.Intent
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Dubbing setup, shown in the app's Settings screen. The video player only has an on/off switch. */
@Composable
fun DubSettings(source: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val models = remember { OfflineModelManager(ctx.applicationContext) }
    val pack by models.state.collectAsState()
    var mode by remember { mutableIntStateOf(Prefs.dubMode) }
    var provider by remember { mutableIntStateOf(Prefs.dubProvider) }
    var key by remember { mutableStateOf(Prefs.apiKey) }
    var model by remember { mutableStateOf(Prefs.apiModel) }
    val langs = if (source == "auto") listOf("en", "ja", "zh", "ko") else listOf(source)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(mode == 0, { mode = 0; Prefs.dubMode = 0 }, { Text("Offline") })
            FilterChip(mode == 1, { mode = 1; Prefs.dubMode = 1 }, { Text("Online") })
        }
        if (mode == 0) {
            val missing = langs.filterNot { models.isVoskInstalled(it) }
            Text(if (missing.isEmpty()) "Speech models installed" else "Not installed: " + missing.joinToString { langName(it) }, fontSize = 13.sp)
            if (pack.running) {
                LinearProgressIndicator(progress = { pack.progress }, modifier = Modifier.fillMaxWidth())
                Text(pack.label + " (stay on this screen)", fontSize = 12.sp)
            } else {
                Button({ scope.launch { models.downloadPack(langs) } }) { Text("Download offline pack") }
                pack.error?.let { Text(it, color = Pj.red, fontSize = 12.sp) }
            }
            TextButton({ runCatching { ctx.startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) } }) { Text("Install Hindi voice") }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(provider == 0, { provider = 0; Prefs.dubProvider = 0 }, { Text("Gemini Live") })
                FilterChip(provider == 1, { provider = 1; Prefs.dubProvider = 1 }, { Text("OpenAI Realtime") })
            }
            OutlinedTextField(key, { key = it; Prefs.apiKey = it.trim() }, singleLine = true, label = { Text("API key") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(model, { model = it; Prefs.apiModel = it.trim() }, singleLine = true, label = { Text("Model (blank = default)") }, modifier = Modifier.fillMaxWidth())
        }
    }
}
