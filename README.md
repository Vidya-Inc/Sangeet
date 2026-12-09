# Sangeet

**Sangeet** is an ad-free YouTube Music client for **Android (APK)** and **Windows (EXE)** with real-time **Jam** listening, personalized recommendations, synchronized lyrics, and in-app GitHub Release updates.

## Features

- **Cross-Platform**: Android (`com.anmol.sangeet`) and Windows Desktop (`:desktop` Compose Multiplatform).
- **Ad-Free Streaming**: Powered by YouTube Music InnerTube & NewPipe Extractor.
- **Sangeet Jam (Listen Together)**:
  - Host or join online or LAN Jam sessions.
  - Syncs play, pause, seek, skip, and queue changes across Android and Windows.
  - Auto-reconnection with exponential backoff, audio-focus management, and clear status/error reporting.
- **Smart Recommendations**:
  - Auto-generated **Up Next** queue, **Quick Picks**, **Listen Again**, **Similar To**, and **For You**.
  - Scores tracks using play history, likes, skips, artist affinity, and time of day, while avoiding recently played repeats.
- **In-App Updates**:
  - Checks GitHub Releases (`Vidya-Inc/Sangeet`) on startup and manually.
  - Shows version & changelog, downloads with progress bar, verifies integrity, and launches the Android APK installer or Windows EXE updater while preserving user data.

## Setup & Local Build

### Prerequisites
- **JDK 21** (Eclipse Temurin 21)
- **Android SDK** (`compileSdk 36`, `minSdk 26`) for Android builds
- **WiX Toolset** (required by `jpackage` on Windows to build `.exe` installers; pre-installed on `windows-latest` GitHub runners)

### Build Commands
```powershell
# Android Debug APK
.\gradlew.bat :app:assembleUniversalDebug

# Windows Desktop Run
.\gradlew.bat :desktop:run

# Windows Desktop EXE Installer
.\gradlew.bat :desktop:packageExe
```

## Release & Signing (Important)

1. **Android Keystore**: Generate a release keystore once and **never commit it to git**:
   ```bash
   keytool -genkey -v -keystore release.keystore -alias sangeet -keyalg RSA -keysize 2048 -validity 10000
   ```
   Back up `release.keystore` and its passwords in a password manager / encrypted cloud backup. All future updates require the same signing key.
2. **GitHub Actions Secrets** (in Repository Settings -> Secrets and variables -> Actions):
   - `ANDROID_KEYSTORE_BASE64`: Base64-encoded `release.keystore`
   - `STORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`
   - Optional: `LASTFM_API_KEY`, `LASTFM_SECRET`, `TOGETHER_BEARER_TOKEN`
3. **Publish a Release**:
   ```bash
   git tag v1.0.0
   git push origin v1.0.0
   ```
   GitHub Actions (`.github/workflows/release.yml`) will build `Sangeet.apk` and `Sangeet-Setup.exe` with SHA-256 checksums and publish them to GitHub Releases.

## Author & Credits

- **Developer**: **Anmol Srivastav** — `anmolsrivastav93@gmail.com` — [github.com/Vidya-Inc/Sangeet](https://github.com/Vidya-Inc/Sangeet)
- **Original Authors & Inspiration**:
  - **Echofy** by Vidya-Inc
  - **ArchiveTune** by koiverse
  - **Metrolist** by MO AGAMY

## License

Licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see [LICENSE](LICENSE) for details.
