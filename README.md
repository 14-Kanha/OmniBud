# OmniBud

Wireless, low-latency cross-device audio routing and remote media control between **Windows 10/11 (.NET 8 WPF)** and **Android (Kotlin / Jetpack Compose, API 29+)** — zero native C++ DLLs and zero custom kernel drivers required.

## Highlights
- **Automatic LAN Discovery:** mDNS (`_omnibud._tcp`) + UDP broadcast fallback on port `49152`.
- **Encrypted First-Connect Pairing:** 4-digit PIN displayed in the Windows tray flyout, issuing a persisted 256-bit auth token + per-stream 32-bit UDP `sessionId`.
- **Low-Latency Opus Audio:** 48 kHz stereo, 20 ms frames, 160 kbps CBR encoded with pure C# **Concentus** and decoded natively by Android **`MediaCodec` (`audio/opus`)** into a low-latency `AudioTrack` (no `AudioFocus` request).
- **Strict TWS-Only Routing:** Audio streams to your phone **only** while an allowed Bluetooth TWS/A2DP device is connected; disconnects return audio to laptop speakers immediately (plus a 3,000 ms heartbeat fail-safe).
- **Switching Modes:** Auto-detects **VB-Cable** (`Virtual Cable Mode` with optional per-app routing) or falls back to **Endpoint Mute Mode** with live RMS silence detection.
- **Loop-Safe Smart Auto-Ducking:** Ducks PC audio to 30% over 200 ms during external phone media or calls (ignoring OmniBud's own `AudioTrack` session/UID) and restores after 500 ms.
- **Remote Media Deck & Global Hotkeys:** `NotificationListenerService` + `MediaSessionManager` bridge with Play/Pause/Prev/Next, album art, synced volume sliders, and Win32 hotkeys (`Ctrl+Alt+Space`, `Ctrl+Alt+Right`, `Ctrl+Alt+Left`).
- **Industrial-Minimalist Design:** Pure `#000000` OLED dark UI inspired by Braun and Teenage Engineering with OmniBud's animated two-tone 5-pill visualizer and dynamic system tray icon.

## Repository Structure
```text
├── docs/
│   ├── ARCHITECTURE.md       # System design, sequence diagram, WS JSON & UDP packet specs
│   └── SETUP_AND_TESTING.md  # Firewall rules, permissions & verification checklist
├── windows/
│   ├── OmniBud.Windows.sln
│   ├── OmniBud.iss           # Inno Setup 6 installer script (OmniBud-Setup-1.2.1.exe)
│   └── OmniBud.Windows/      # .NET 8 WPF + NAudio + Concentus companion app
└── android/                  # Kotlin / Jetpack Compose app (API 29+)
```

## Build Instructions

### Windows Companion & Installer
Requires **.NET 8 SDK** (and optional **Inno Setup 6** for building the setup executable):
```powershell
cd windows
dotnet build OmniBud.Windows.sln -c Release
dotnet publish OmniBud.Windows\OmniBud.Windows.csproj -c Release -o publish --self-contained false
"C:\Program Files (x86)\Inno Setup 6\ISCC.exe" OmniBud.iss
```
> Install [VB-Cable](https://vb-audio.com/Cable/) optionally for guaranteed unmuted loopback and per-app audio routing.

### Android App
Requires **JDK 17** and **Android SDK 35** (or Android Studio):
```powershell
cd android
gradle assembleRelease   # or open in Android Studio
```
> To sign release builds locally, create `android/omnibud-release.jks` and configure `OMNIBUD_KEYSTORE_PASSWORD`, `OMNIBUD_KEY_ALIAS`, and `OMNIBUD_KEY_PASSWORD` environment variables (never commit keystores).

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and [docs/SETUP_AND_TESTING.md](docs/SETUP_AND_TESTING.md) for protocol details and end-to-end testing steps.
