# DuoCinema

**Open-source Android dual-subtitle cinema player & hardware GPU DLNA projector caster — built for international couples and language learners.**

> Watch any movie together with **any 2 of 20 world languages** on screen at the same time, real human fansubs synced to the exact millisecond, flexible audio/dubbing selection, and real-time GPU subtitle burn-in for any DLNA projector or Smart TV.

---

## Why DuoCinema?

Streaming platforms force you to pick **one** subtitle language, and budget LCD projectors / Smart TVs either ignore external `.srt` files or fail to render CJK / Arabic / Cyrillic fonts.

DuoCinema fixes both problems natively on your Android phone:

1. **Any 2 of 20 Languages (`Primary + Secondary`)** — English, Chinese (中文), Spanish, Russian, French, German, Japanese, Korean, Portuguese, Italian, Arabic (RTL), Turkish, Hindi, Ukrainian, Polish, Vietnamese, Thai, Indonesian, Dutch, Hebrew (RTL).
2. **Hybrid Human-Fansub Grafting + Dense-Dialogue Stabilizer** — Instead of relying solely on literal machine translation or drifting fan subtitles, DuoCinema anchors on embedded container tracks / exact OpenSubtitles `moviehash`, then aligns human fansubs piecewise onto the exact video timeline (handling `23.976 ↔ 24.000 ↔ 25.000` FPS drift, studio intro shifts, and dense-dialogue overlap).
3. **Flexible Audio / Voiceover Selection** — Keep the original audio track or default to either partner's preferred dubbed language, with live switching during local playback and GPU burn-in casting.
4. **Hardware GPU DLNA Subtitle Burn-In (`EGL14` + `GLES20` + `MediaCodec`)** — Composites both subtitle tracks + an auto-hiding timeline HUD directly into a crisp `1080p` (`5.5 Mbps`) or smooth `720p` (`2.85 Mbps`) H.264/AAC MPEG-TS stream so even closed Chinese/Rockchip LCD projectors display crisp dual subtitles with zero FPS drops.
5. **4 Casting Modes** — Hardware Burn-In DLNA (with VPN-proof LAN discovery), Companion Android TV Receiver APK, USB-C → HDMI Presentation, and built-in `/tv` Web Receiver.
6. **Clean & Legal Media Architecture** — Zero hardcoded piracy trackers or copyrighted catalogues:
   - **Local Device Video** (`MKV`, `MP4`, `WEBM`) + local `.srt` / `.ass` / `.vtt` subtitle import.
   - **Built-in Open-License Demo Films** (Blender *Sintel*, *Tears of Steel*, *Big Buck Bunny*, *Night of the Living Dead*) for instant 1-tap testing.
   - **Open Stremio Add-on Protocol** — plug in any third-party `manifest.json` catalog you choose, or open direct URLs / user-provided magnets / user Debrid keys.

---

## Security & Privacy Model

- **Zero Telemetry & Zero Ads** — No analytics SDKs, no crash uploaders, no user accounts.
- **Strict LAN-Only Cleartext Policy (`LanOnlyCleartextPolicy`)** — All external requests must use HTTPS; cleartext HTTP is permitted strictly for RFC 1918 private LAN / loopback addresses required by DLNA/UPnP renderers.
- **Per-Session 128-bit LAN Media Token** — Local streaming and companion control endpoints require a cryptographically random per-session token (`/s/<token>/...` or `X-DuoCinema-Token`).
- **Hardware-Backed API Key Encryption** — Optional OpenSubtitles, SubDL, ASSRT, and Debrid tokens are encrypted with `AndroidKeyStore` AES-256-GCM before storage (`SecureKeyStore.kt`).

See [SECURITY.md](SECURITY.md) for responsible disclosure.

---

## Building from Source

### Prerequisites
- JDK 17+
- Android SDK (`compileSdk 36`, `targetSdk 35`, `minSdk 26`)

### Debug APK & Unit Tests
```bash
./gradlew assembleDebug testDebugUnitTest
```

### Signed Release APK
1. Create a release keystore (never commit it — `*.jks`, `*.keystore`, and `keystore.properties` are in `.gitignore`):
   ```bash
   keytool -genkeypair -v -keystore release.jks -alias duocinema -keyalg RSA -keysize 4096 -validity 10000
   ```
2. Create `keystore.properties` in the project root:
   ```properties
   storeFile=release.jks
   storePassword=YOUR_STORE_PASSWORD
   keyAlias=duocinema
   keyPassword=YOUR_KEY_PASSWORD
   ```
3. Build release:
   ```bash
   ./gradlew assembleRelease
   ```

---

## Architecture Overview

```text
app/src/main/java/com/duocinema/
├── catalog/        # Stremio Add-on Protocol client + Open-License demo catalog
├── cast/           # Hardware GPU EGL/MediaCodec burn-in, DLNA/SSDP, Companion, HDMI, LAN policy
├── data/           # Encrypted preferences (AndroidKeyStore), lightweight WatchHistory, FundingConfig
├── domain/model/   # 20-language registry (RTL/CJK), MovieItem, SubtitleTrack, CastMode
├── player/         # Media3 ExoPlayer wrapper, flexible audio selector, PCM tap
├── service/        # Foreground mediaPlayback service for background casting
├── subtitles/      # Parser, Multi-provider search, Hybrid Fansub Aligner, Timing Stabilizer, Speech Sync
├── torrent/        # libtorrent4j sequential streaming engine + tokenized Ktor LAN server
└── ui/             # Jetpack Compose UI (EN / RU / 简体中文), DualSubtitleOverlay, SupportSheet
```

---

## Licensing

DuoCinema is dual-licensed:
- **Open Source:** [GNU General Public License v3.0 or later (`GPL-3.0-or-later`)](LICENSE).
- **Commercial:** Proprietary apps, TV/projector OEMs, and commercial SDK integrations can obtain a separate license — see [COMMERCIAL_LICENSE.md](COMMERCIAL_LICENSE.md).

---

## Support Development

DuoCinema is free and open-source with zero ads. If it made movie nights easier for you and your partner:
- **Card / PayPal:** Boosty (configure your link in `docs/funding.json` & `FundingConfig.kt`)
- **Crypto:** USDT (TRC-20), TON, BTC (see the in-app **Support** sheet or project landing page in `docs/`)

---

## Disclaimer

DuoCinema is a standalone media player and subtitle synchronization engine. It does not host, index, or distribute copyrighted content. Users are solely responsible for the local files, URLs, and third-party Stremio add-ons they choose to connect.
