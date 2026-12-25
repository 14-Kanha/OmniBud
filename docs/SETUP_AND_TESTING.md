# OmniBud — Setup & End-to-End Testing Checklist

> **Environment Note:** Building requires the **.NET 8 SDK** (Windows) and **JDK 17 + Android SDK Platform 34/35 / Android Studio** (Android). This workspace was authored cleanly with full project sources; compile and verify on machines with those SDKs installed.

---

## 1. Windows Setup (`.NET 8` Companion App)

### 1.1 Prerequisites
1. Install **.NET 8 SDK** (`winget install Microsoft.DotNet.SDK.8`).
2. *(Optional, recommended if your audio driver mutes loopback)* Install **VB-Cable** (`https://vb-audio.com/Cable/`). OmniBud auto-detects `CABLE Input` on startup and selects **Virtual Cable Mode** automatically.
3. Build & run:
   ```powershell
   cd "c:\Users\kanha\Kanha Code\OmniBud\windows"
   dotnet restore
   dotnet build -c Release
   dotnet run --project OmniBud.Windows -c Release
   ```

### 1.2 Exact Windows Firewall Rules (Run as Administrator)
Allow mDNS discovery, UDP broadcast fallback, WebSocket control, and outbound UDP audio on **Private** networks only:

```powershell
# 1. mDNS multicast discovery (UDP 5353)
New-NetFirewallRule -DisplayName "OmniBud mDNS Discovery" -Direction Inbound -Protocol UDP -LocalPort 5353 -Profile Private -Action Allow

# 2. UDP broadcast fallback discovery (UDP 49152)
New-NetFirewallRule -DisplayName "OmniBud UDP Discovery Fallback" -Direction Inbound -Protocol UDP -LocalPort 49152 -Profile Private -Action Allow

# 3. WebSocket control & heartbeat server (TCP 49153)
New-NetFirewallRule -DisplayName "OmniBud WebSocket Control" -Direction Inbound -Protocol TCP -LocalPort 49153 -Profile Private -Action Allow

# 4. Outbound UDP audio stream (UDP 49154)
New-NetFirewallRule -DisplayName "OmniBud UDP Audio Out" -Direction Outbound -Protocol UDP -RemotePort 49154 -Profile Private -Action Allow
```

### 1.3 `HttpListener` URL ACL Note
`WebSocketServer.cs` binds `http://+:49153/ws/`. On standard user accounts without elevation, run **once** as Administrator:
```powershell
netsh http add urlacl url=http://+:49153/ws/ user=$env:USERDOMAIN\$env:USERNAME
```
*(Alternatively, run `OmniBud.Windows.exe` once elevated.)*

### 1.4 Verify Your Network Profile is Private
```powershell
Get-NetConnectionProfile | Select-Object Name, NetworkCategory
# If Public, switch your home Wi-Fi to Private:
Set-NetConnectionProfile -Name "<YourWiFiName>" -NetworkCategory Private
```

---

## 2. Android Setup (Kotlin / Jetpack Compose App)

### 2.1 Prerequisites
1. Open `c:\Users\kanha\Kanha Code\OmniBud\android` in **Android Studio** (Koala / Ladybug or newer) with JDK 17.
2. Let Gradle sync dependencies (`org.jetbrains.kotlin`, Jetpack Compose BOM, Material 3, OkHttp, Coroutines, Gson).
3. Build & install to a physical Android 10+ (API 29+) phone on the **same Wi-Fi LAN** as the PC.

### 2.2 Required Permissions & Special Access
Grant these from the in-app **Setup & Permissions** cards (or Android Settings):
- **Nearby Devices / Bluetooth (`BLUETOOTH_CONNECT`)** — required on Android 12+ (API 31+) to read bonded/connected Bluetooth device MAC addresses and names.
- **Notifications (`POST_NOTIFICATIONS`)** — required on Android 13+ (API 33+) so the persistent foreground service notification is visible.
- **Battery Optimization Exemption (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`)** — prevents Doze from pausing UDP audio or the 1,000 ms heartbeat loop.
- **Notification Access (`NotificationListenerService`)** — required by `MediaControlBridge` to read `MediaSessionManager` metadata, album art, and forward Play/Pause/Next/Previous commands.

---

## 3. End-to-End Verification Checklist

### Discovery & First-Time Pairing
- [ ] Start `OmniBud.Windows` → tray icon appears; tooltip reads `OmniBud — Waiting for phone`.
- [ ] Open `OmniBud` on Android → PC appears automatically via mDNS (or UDP broadcast fallback within 3 s) with **no manual IP entry**.
- [ ] Tap PC → Windows tray flyout automatically opens showing a **4-digit Pairing PIN**.
- [ ] Enter the 4-digit PIN on Android → both sides show **Paired & Connected**; force-closing and reopening Android reconnects automatically without re-entering PIN.

### Audio Switching & Silence Fail-Safe
- [ ] Play YouTube/Spotify on Windows → tap **Start Stream** on Android (or connect an included BT headset).
- [ ] In **Virtual Cable Mode**: laptop speakers are silent and phone receives full stereo 48 kHz audio.
- [ ] In **Endpoint Mute Mode**: laptop speakers mute via `AudioEndpointVolume`. If your hardware driver zeroes `WasapiLoopbackCapture` when muted, verify the **Live Silence Warning** banner appears in the Windows tray flyout after ~3 s with a button to switch to Virtual Cable Mode.
- [ ] Stop streaming → laptop speakers immediately unmute (or default playback device restores from `CABLE Input`).
- [ ] Kill `OmniBud.Windows.exe` cleanly via tray **Exit** → confirm speakers are unmuted / restored.

### Heartbeat 3,000 ms Fail-Safe
- [ ] While actively streaming, toggle **Airplane Mode / Wi-Fi Off** on Android.
- [ ] Start a stopwatch → within **3.0–3.5 seconds**, Windows terminates the stream and unmutes laptop speakers automatically.

### Post-Decode Gain & Simultaneous Mixing / Auto-Ducking
- [ ] Drag **PC Stream Volume** slider in Windows tray flyout from 100% → 25% → 100%. Verify smooth volume change on Android with no Opus encoding artifacting.
- [ ] While PC audio streams, play Spotify or YouTube on Android:
  - Both audio streams play simultaneously (no `AudioFocus` pause).
  - PC stream smoothly ducks to **30% over 200 ms** when external media starts.
  - PC stream restores to **100% 500 ms** after external media pauses.
- [ ] While PC audio is the **only** sound playing on Android, wait 10 seconds → verify **zero self-ducking** occurs.
- [ ] Place an incoming phone call to Android → verify PC stream ducks immediately during `MODE_RINGTONE` and `MODE_IN_CALL`.

### Dual-Key Bluetooth Device Matching
- [ ] Add Bluetooth earbuds to **Inclusion List** (verify MAC + Name saved).
- [ ] With **Unlisted Rule = Ignore (Default)**, connect a non-listed BT device → stream does **not** auto-start.
- [ ] Connect an included BT device → stream auto-starts; disconnect it → stream auto-stops.
- [ ] Add a device to both lists (or Exclusion List) with **Unlisted Rule = Auto-Trigger** → verify Exclusion List always overrides Inclusion / Auto-Trigger.

### Remote Phone Media Control & Global Hotkeys
- [ ] Play a track on Android (Spotify/YouTube Music) → Windows tray flyout displays **Title**, **Artist**, **Album Art**, and synced **Phone Media Volume** slider.
- [ ] Press `Ctrl+Alt+Space`, `Ctrl+Alt+Right`, `Ctrl+Alt+Left` globally from any Windows app → phone toggles Play/Pause, skips Next, jumps Previous.
- [ ] Adjust **Phone Media Volume** slider in Windows tray → phone `STREAM_MUSIC` volume updates in real time.
- [ ] Toggle hardware media key forwarding: verify media keys control the phone when no local Windows media session is playing, and stay local when a Windows media player is playing.

### Latency & Jitter Buffer Tuning
- [ ] Adjust Android **Jitter Buffer** slider across `10 ms`, `30 ms` (default), `60 ms`, `100 ms`.
- [ ] Confirm `30 ms` delivers crisp glitch-free playback on a 5 GHz Wi-Fi LAN; raising to `60–100 ms` absorbs interference on congested 2.4 GHz networks.
