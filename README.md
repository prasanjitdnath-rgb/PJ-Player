# PJ Player

MX Player-style video + music player (Kotlin, Jetpack Compose, Media3) with **offline Auto Dub**.

## Screens
- **Folders** (home): every local folder containing videos, new-video badge, last-played highlight, resume button, search, list/grid
- **Video list**: thumbnails, durations, ⋮ menu (play, Auto Dub & play, favorite, details)
- **Player**: gestures (brightness / volume / seek / double-tap / pinch), audio & subtitle track pickers, HW/SW decoder, speed, screenshot, audio-only, rotate, repeat, mute, lock, pop-up (PiP), scrub thumbnails, resume position
- **Music**: library tab + player (background playback with notification, waveform seek bar, sleep timer, system equalizer, queue)
- **Hub / Settings**: Downloads, Video Playlists (favorites), Music Player, Make Videos Default, App Theme, Pop-up play, Legal, Help. Tiles marked "Coming soon": File Transfer, Private Folder, Media Manager, Local Network, Cloud Drive, Recycle Bin, Status Saver

## Auto Dub (Chinese / Japanese / Korean → Hindi, offline)
1. Player → translate button → **Download offline pack** (Vosk speech model ~50 MB + ML Kit translation models). Direct links are in the dialog: https://alphacephei.com/vosk/models
2. Install a Hindi voice in system *Text-to-speech* settings if you don't have one.
3. Turn Auto Dub on. The first ~2.5 min from the playhead are dubbed first (you can tap *Play without waiting*), the rest is dubbed in the background, nearest to the playhead first, and cached on disk.
4. Dub clips are scheduled by video timestamp, so audio stays in sync through pause / seek / speed changes. Original audio is lowered to 15 % while a dubbed section plays.

Male / female: sentences are tagged by pitch (median F0 < 165 Hz = male) and spoken with two different Hindi voices + pitch shift. This is a heuristic — it can mislabel deep female or high male voices, and children.

## Build
Open in Android Studio (Ladybug+) or push to GitHub: the Actions workflow builds a debug APK (artifact `PJ-Player-debug-apk`).

## Known limits
- Dub quality depends on small offline models; background music/noise lowers recognition accuracy.
- Screenshot needs Android 10+. PiP needs device support.
