# KoeDub Android v1.0

Native Android Kotlin app for playing local `.mp4` anime files from your phone with **zero-lag Hindi dubbing from subtitles**.

## Installable APK
- `KoeDub-v1.0.apk` (signed debug build, **111 MB**, Android 7.0+ / API 24–35, `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`).
- Note: The APK includes bundled Google ML Kit native libraries for **on-device OCR** (burned-in subtitles) and **offline English → Hindi translation**.

## How It Works
1. **Open MP4** (or tap an MP4 in your phone's File Manager → *Open with KoeDub*).
2. **Automatic Subtitle Detection**:
   - **Embedded soft subtitles** (`tx3g` / `mov_text` / `wvtt`): extracted instantly in pure Kotlin via streaming `FileChannel` (safe even for 1 GB+ episodes).
   - **Burned-in (hard-coded) bottom subtitles**: automatically activates **Lookahead OCR** — scans frames `+6s to +30s` ahead of playback via `MediaMetadataRetriever`, crops only the amber bottom ROI box, skips unchanged frames via luminance diffing, and reads text with offline ML Kit OCR.
3. **Offline + Online Hindi Translation**:
   - Default: **Google ML Kit EN → HI** (~30 MB one-time download, then 100% offline & free).
   - Optional: **MyMemory Free API** or **Gemini API** (paste your own key in Settings for dub-style Conversational / Hinglish / Shuddh Hindi).
4. **Zero-Lag Hindi Voice + Audio Ducking**:
   - Pre-synthesizes upcoming Hindi lines into cached `.wav` files via Android `TextToSpeech.synthesizeToFile()` (`hi-IN`).
   - Plays each line right on timestamp with **auto speed-fit (`1.0x–1.38x`)** and optional **`LoudnessEnhancer` boost**.
   - Smoothly ducks anime audio (`player.volume`) down to **18%** (adjustable `0–60%`) 160 ms before each line starts and restores **100%** afterward.

## First-Time Phone Setup
1. Copy `KoeDub-v1.0.apk` to your Android phone and tap it to install (allow **Install unknown apps** if prompted).
2. Open **KoeDub → Settings → Get Offline EN→HI** once over Wi-Fi (~30 MB model).
3. Tap **Test Hindi Voice** to confirm your phone has a Google Hindi (`hi-IN`) voice installed (if not, tap **Open Android Voice / TTS Settings** to download Hindi).

## Rebuild Locally
```bash
export ANDROID_HOME=/path/to/android-sdk
gradle assembleDebug
```
