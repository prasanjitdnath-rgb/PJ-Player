# PJ Player

MX Player-style video player (Media3 / ExoPlayer, Jetpack Compose) with **Auto Dub** — real-time AI voice dubbing.

## Features
- **Library home:** lists every local folder (internal + SD) that contains videos, with new-video badges, thumbnails, search, and playlist playback
- Gestures: brightness (left swipe), volume (right swipe), horizontal seek, double-tap ±10 s, pinch zoom (Fit / Stretch / Crop / 100%), screen lock
- Pro player UI: glass control panels, centered transport controls, scrub thumbnails, HW / SW decoder toggle, speed 0.5x–2.0x
- **Auto Dub** — original audio is ducked to 15 % while the dub plays; TTS auto speeds up if the queue backs up; flushes on pause/seek
  - **Offline (free):** Vosk STT → ML Kit on-device translation → Android TTS
  - **Online API:** Gemini API (audio → translated text in one request) → Android TTS

## Build
Open in Android Studio (Ladybug+) → Run. Or push to GitHub: the included Actions workflow builds a debug APK (artifact `PJ-Player-debug-apk`).

## Offline pack
Auto Dub dialog → **Offline (free)** → **Download offline pack** (Vosk speech model ~50 MB + ML Kit translation models).
Direct model links: https://alphacephei.com/vosk/models (also available via the in-app *Direct link* button).
Source languages with offline support: en, hi, es, fr, de, ru, pt, ja, zh. Any language can be a *dub target* if a system TTS voice is installed.

## Online API
Auto Dub dialog → **Online API** → paste a key from https://aistudio.google.com/apikey. Model id is editable (default `gemini-2.5-flash`).
Audio is sent to Google; use Offline mode for privacy.

## Notes
- The key is stored in SharedPreferences — switch to EncryptedSharedPreferences for production.
- Lowest latency: replace `OnlineApiDubbingEngine` with a streaming WebSocket engine (see the `StreamingApiDubbingEngine` stub).
