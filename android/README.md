# SoundSticker (Android)

Native Android app to create and send **real tap-to-play 🔊 WhatsApp Audio Stickers** at smooth **30 fps** straight from YouTube, Instagram Reels, your phone's storage, or meme soundboards — powered by a pure-Kotlin WhatsApp Multi-Device engine (`:wa-core`, zero WebView login).

---

## Features

| Feature | What It Does |
| --- | --- |
| **Pure-Kotlin WhatsApp Engine (`:wa-core`)** | Links once via an **8-digit phone pairing code** on the same phone (country picker defaulting to `🇮🇳 +91 India`, zero WebView) and stays paired across app restarts in AndroidKeyStore-encrypted SQLite (`soundsticker_wa.db`). |
| **Real Tap-to-Play 🔊 Audio Stickers** | Uploads encrypted `.webp` (`/mms/sticker/`) and `.ogg` Opus (`/mms/audio/`) directly to WhatsApp Media servers and sends the exact `134 (FutureProofMessage) → 1 (Message) → 26 (StickerMessage + 26: AudioMessage)` Signal-encrypted protobuf. |
| **Smooth 30 FPS Encoding** | Uses WhatsApp's full **1 MB** Audio Sticker budget (`960 KB` max), hardware-accelerated sequential playback capture at `30 fps`, and 3-point adaptive quality selection (`384px → 128px`). |
| **YouTube Search & Share Intent** | Search Videos, `< 4 min`, and Shorts with autocomplete & Load More, paste any YouTube link, or tap **Share → SoundSticker** from the YouTube app. |
| **Instagram Reels & Video Posts** | Paste any public Instagram Reel, Video Post, IGTV, or `/share/reel/` link right into the main box (no login needed), or tap **Share → SoundSticker** from the Instagram app to load directly into the trimmer. |
| **📁 From Device Picker** | Pick any downloaded video, screen recording, GIF, photo, or audio file straight from your phone. |
| **Meme Soundboard** | Preview trending MyInstants meme sounds and attach them to any video, GIF, or photo. |
| **Touch Trimmer & Manual Crop** | Drag thumb handles (`3s` / `5s` / `8s` / `10s` presets) and pan/resize a `1:1` or freeform crop box with live preview. |
| **Extra Export Tools** | Losslessly trim & **🎬 Share Clip w/ Sound** (MP4), **💾 Save to Gallery** (`Movies/SoundSticker/`), **📤 Share `.webp`**, and manage saved stickers in **My Stickers**. |

---

## Install APK on Android (8.0+)

1. Download `SoundSticker-v1.7.0-android.apk` from the [Android GitHub Release](https://github.com/AmIAnshu/SoundSticker/releases/tag/android-v1.7.0).
2. Tap the APK on your phone to install *(enable **Install unknown apps** if prompted)*.
3. Or install/update via USB (preserves your linked WhatsApp session & saved stickers on v1.6.0+):

```bash
adb install -r SoundSticker-v1.7.0-android.apk
```

> **Upgrading from v1.5.0 (debug-signed) to v1.6.0+ (release-signed)?** Uninstall the old v1.5.0 APK once before installing v1.7.0 because v1.6.0+ uses a proper RSA-4096 release signing certificate. All updates from `v1.6.0+` install directly in-place without uninstalling.

---

## First-Time Pairing (Same Phone)

1. Tap **`🔊 Link WA`** in the top bar of SoundSticker.
2. Select your country code (defaults to `🇮🇳 +91 India`), enter your WhatsApp phone number, and tap **Get 8-Digit Code**.
3. Tap **Copy Code & Open WhatsApp** *(SoundSticker starts a brief foreground service notification so Android keeps the pairing socket alive while you switch to WhatsApp)*.
4. In WhatsApp: **⋮ → Linked devices → Link a device → Link with phone number instead** → paste the code.
5. Return to SoundSticker — the badge turns **`🔊 WA Ready`**, and you can now send `🔊` Audio Stickers to **You (Self Chat)** or any WhatsApp phone number!

---

## Architecture

```text
android/
├── app/
│   ├── src/main/java/com/soundsticker/app/
│   │   ├── MainActivity.kt               # Hosts Studio UI, OpenDocument picker, YT & Instagram Share intents
│   │   ├── StudioBridge.kt               # JS ↔ Kotlin bridge for providers, trimmer, & :wa-core
│   │   ├── WaPairKeepAliveService.kt     # shortService keeps pairing socket awake during code entry
│   │   ├── StickerContentProvider.kt     # Optional WhatsApp silent sticker tray pack provider
│   │   ├── media/MediaTrimmer.kt         # Fast lossless MediaExtractor + MediaMuxer MP4 trimmer
│   │   ├── security/SecurityValidators.kt# Strict URL/SSRF/magic-byte/path validators
│   │   └── providers/                    # YouTubeProvider, InstagramProvider, MyInstantsProvider, StickerStorage
│   └── src/main/assets/studio/           # Mobile UI + 30fps WebP/Opus converter (convert.js, studio.js)
└── wa-core/                              # Pure-Kotlin WhatsApp Multi-Device Audio Sticker library
    └── src/main/java/space/pitchstone/tether/
        ├── auth/PairCodeCrypto.kt        # 8-digit phone-number link code crypto (PBKDF2/AES-CTR/GCM/X25519)
        ├── auth/ClientPayloadFactory.kt  # Auto-fetches live WhatsApp Web client_revision (prevents 405)
        ├── media/MediaUploader.kt        # media_conn IQ + HKDF + AES-CBC + HMAC-SHA256 MMS upload
        ├── client/AudioStickerProto.kt   # Exact 134 -> 1 -> 26 -> 26 Audio Sticker protobuf + v2 padding
        ├── client/WAClient.kt            # Noise handshake, binary XML, Signal E2E, sendAudioSticker()
        └── session/                      # NativeWaEngine facade + zero-Room SqliteWaStore
```

---

## Build & Test from Source

Requires **JDK 17** and **Android SDK (API 35)**.

```bash
# Run all JVM unit tests (:app + :wa-core)
./gradlew testDebugUnitTest

# Build debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug
```

---

## License & Attribution

This Android application links `:wa-core`, which is derived from [Tether](https://github.com/vijay-kartik/Tether) (GPLv3) and [whatsmeow](https://github.com/tulir/whatsmeow) (MPL-2.0), and links `signal-protocol-java` and `curve25519-java` (GPLv3). Accordingly, the `android/` application is distributed under the **GNU General Public License v3.0 (GPLv3)**. See [LICENSE](LICENSE) and [wa-core/NOTICE](wa-core/NOTICE).
