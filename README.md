# PJ Player

Video + music + IPTV player for Android (Kotlin, Jetpack Compose, Media3) with **speech-to-speech dubbing into Hindi**.

## Highlights
- **Player** (purple/navy UI): swipe left = volume, right = brightness, horizontal = seek, double-tap ±10 s, pinch = aspect modes; custom seek bar, lock, speed menu, cast shortcut, **Record** (lossless clip → Movies/PJ Records, shareable), PiP, audio-only, screenshot, audio-track / subtitle pickers, HW/SW decoder, resume position, **auto orientation** (portrait videos open upright; Settings → Screen orientation)
- **Formats**: MP4, MKV, MOV, AVI, WebM, 3GP, 4K/8K where the phone's codecs allow. DTS / AC-3 audio depends on the device (add an FFmpeg Media3 extension for the rest)
- **3D View**: *2 Side* (left/right pictures for a VR viewer) and *Red / Blue overlay* (anaglyph). Works with normal 2D videos (adjustable depth) and with Side-by-Side 3D files
- **Library**: folders with videos (long-press a video for Rename, Delete, Details, Private Folder, Share, Favorite), Music tab with background playback, **IPTV tab** (M3U/M3U8 URL or file, Xtream Codes login, groups, favorites, live badge)
- **Tools** (Hub): File Transfer (Wi-Fi web server), Private Folder (PIN), Media Manager, Local Network streams (HTTP/HLS/DASH/RTSP/RTMP), Cloud Drive (system picker), Recycle Bin (Android 11+), Status Saver
- **Video details**: container, codecs, resolution, fps, bitrates, HDR flag, audio & subtitle tracks, path, dates

## Latest updates (round 2)
- **Offline dubbing is now pre-rendered**: a "Please wait — Dubbing in process…" screen holds playback while the first ~2½ minutes are dubbed (male / female Hindi voices by pitch), then the video plays with the **original audio muted** and the dub placed at the exact video timestamps. The rest keeps dubbing in the background; if playback ever catches up, it holds again. Results are cached per video. (Online streaming mode stays real-time.)
- **Edit details & album art now writes into the audio file** (MP3, M4A/AAC, FLAC, OGG…) using jaudiotagger; Android asks permission once per file. A copy is also kept inside PJ Player
- Music bottom bar restyled (rounded grey bar, larger rounded icons, small format chip with "AAC LC" detail)
- Playback-speed button has no outline
- IPTV tab ships with a default playlist named "IPTV" → https://iptv-org.github.io/iptv/index.m3u

## Latest updates
- Volume / brightness bars show only while you swipe; big centre play/pause with previous/next; smaller Record button
- **Record** also works on **live** http(s) streams (HLS `.m3u8` with TS segments, or plain TS streams) → `.ts` in Movies/PJ Records. Encrypted or fMP4/CMAF HLS can't be recorded
- Music: thin single-line seek bar; built-in **Equalizer** (presets, bands, bass boost, loudness) + **Smart Auto EQ** that picks a preset from the song's genre/title (music) or from the content / dubbing state (video). Also in the video player: ⚙ → Equalizer
- Music: **Edit details & album art** (⋮ menu or long-press a song): title, artist, album, genre, year, art from the gallery or looked up online (iTunes Search + MusicBrainz / Cover Art Archive). Edits are stored inside PJ Player; the audio file itself isn't rewritten
- Smaller "resume last video" button on the home screen

## Speech-to-speech dubbing → Hindi
Open the player → translate button (settings icon → *Speech-to-Speech dub*). Source: English, Japanese, Chinese, Korean or Auto-detect.

| | Offline (on-device) | Online (streaming) |
|---|---|---|
| Pipeline | video audio → VAD → Vosk **or** Android on-device recognizer → ML Kit translation → Android TTS (offline Hindi voice) | video audio → WebSocket → **Gemini Live** or **OpenAI Realtime** → Hindi speech |
| Needs | one-time download of the language pack (buttons in the dialog) + a Hindi voice | your own API key + internet |

- Audio is captured inside ExoPlayer (`ExoAudioCaptureProcessor`) — no microphone, so no echo. It is resampled to 16 kHz mono; the offline engine segments sentences with a VAD.
- While dubbed speech plays, the original audio is ducked (balance slider: original ↔ dubbed). TTS pace is 1.0–1.35× based on queue depth.
- Seek or pause clears all queued speech and audio buffers.
- The dub trails the speaker by roughly 1–3 s (recognition + translation + speech); real-time dubbing can't look ahead.
- Offline "speech-to-speech" is a cascade of on-device models, not one neural model. Voices are the phone's Hindi TTS.
- Online providers change model names / events: if a connection is refused, edit the *Model* field in the dialog. Keys are stored in plain SharedPreferences — use EncryptedSharedPreferences for production.

## Build
Open in Android Studio (Ladybug+) or push to GitHub — the Actions workflow builds a debug APK (artifact `PJ-Player-debug-apk`).

## Known limits
- Vosk model names (`OfflinePackManager.kt`) can change; the dialog links to https://alphacephei.com/vosk/models
- Cast button opens the system Cast / Smart View settings (no Chromecast SDK). No DLNA.
- Record needs local files (not live streams) and skips audio the MP4 container can't hold.
- Screenshot needs Android 10+. Pop-up play (PiP) needs device support.
