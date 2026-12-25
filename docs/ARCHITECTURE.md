# OmniBud — Architecture & Protocol Specification

OmniBud is a completely wireless, low-latency cross-device audio routing and remote media control bridge between a **Windows 10/11 Desktop Companion App (C# / .NET 8 WinForms)** and an **Android Mobile App (Kotlin / Jetpack Compose, API 29+)**.

---

## 1. High-Level System Architecture

- **Zero native C++ DLLs & zero kernel virtual drivers required.**
- **Discovery:** mDNS (`_omnibud._tcp.local.`) + UDP broadcast fallback on port `49152`.
- **Control Plane:** Persistent WebSocket (`ws://<pc-ip>:49153/ws`) carrying JSON messages for 4-digit PIN pairing, heartbeats, stream lifecycle, gain control, switching mode, and phone media state/commands.
- **Audio Plane:** Unidirectional UDP (`<phone-ip>:49154`) carrying fixed-header binary packets containing 20 ms stereo 48 kHz Opus frames encoded at **160 kbps** full normalized amplitude.
- **Switching Modes (Windows):**
  - **Auto-detect on startup:** If VB-Cable (`CABLE Input`) is installed, default to *Virtual Cable Mode*; otherwise default to *Endpoint Mute Mode*.
  - **Endpoint Mute Mode:** Captures default playback endpoint via `WasapiLoopbackCapture` and mutes physical speaker via `AudioEndpointVolume.Mute = true`. Includes a live RMS silence detector (> 3 s of exact zeros while active) that raises `loopback_silence_warning` so the user can toggle to Virtual Cable Mode with one click.
  - **Virtual Cable Mode:** Saves the current default playback endpoint, switches Windows default render endpoint to `CABLE Input` (via Core Audio `IPolicyConfig`), captures loopback from `CABLE Input` (so physical speakers remain silent with full unmuted loopback signal), and restores the original default endpoint on stop/timeout/exit.
- **Loop-Safe Smart Auto-Ducking (Android):**
  - Monitors external audio via `AudioManager.AudioPlaybackCallback` + `AudioManager.OnModeChangedListener` (API 31+; `PhoneStateListener` fallback on API 29–30).
  - Filters out OmniBud's own `AudioTrack.audioSessionId` and `Process.myUid()` (via `AudioPlaybackConfiguration` inspection with safe fallback using external active `MediaSession` state excluding our package name when hidden APIs are restricted).
  - Ramps PC stream gain multiplier down to **0.30 (70% reduction)** over **200 ms** on external audio/calls, and restores to **1.00** **500 ms** after external audio stops.
- **Post-Decode Gain Scaling:**
  - Windows always encodes Opus at full normalized scale (`1.0`).
  - Android multiplies decoded playback volume via `AudioTrack.setVolume(streamGain * duckMultiplier)`.
- **Security (First-Connect 4-Digit PIN Pairing):**
  - Windows displays a fresh 4-digit PIN in the tray flyout when an unpaired phone requests pairing.
  - On match, Windows issues a 256-bit random `authToken` (persisted on both sides) and a per-session 32-bit `sessionId` stamped into every UDP audio packet header.
  - Android ignores UDP packets whose `sessionId` or source IP does not match the active authenticated WebSocket session.

---

## 2. Port & Channel Allocation

| Channel | Protocol | Port | Direction | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| Discovery | mDNS (`_omnibud._tcp.`) | `5353` (UDP multicast) | Bidirectional | Zero-config LAN discovery (`NsdManager` ↔ `Makaretu.Dns.Multicast.New`) |
| Discovery Fallback | UDP Broadcast | `49152` | Phone → Broadcast → PC reply | Fallback when router/AP filters multicast mDNS |
| Control Plane | WebSocket (`ws://`) | `49153` | Bidirectional | Pairing, auth, heartbeats, gain, stream control, media metadata/actions |
| Audio Plane | UDP Unicast | `49154` | PC → Phone | Low-latency raw Opus frames (20 ms, 48 kHz, stereo, 160 kbps) |

---

## 3. Sequence Diagram

```mermaid
sequenceDiagram
    participant PC as Windows Companion (.NET 8)
    participant Phone as Android App (Kotlin)
    participant BT as Bluetooth Headset

    Note over PC,Phone: 1. Wireless Discovery (mDNS + UDP 49152 fallback)
    PC-->>Phone: mDNS _omnibud._tcp (wsPort=49153, name, pcId)
    Phone->>PC: UDP Broadcast "OMNIBUD_DISCOVER_V1" (:49152) (if mDNS unavailable)
    PC-->>Phone: UDP JSON {"type":"discover_reply","wsPort":49153,...}

    Note over PC,Phone: 2. WebSocket Connect & 4-Digit PIN Pairing
    Phone->>PC: Connect ws://<pc-ip>:49153/ws
    alt First Connect (no stored token)
        Phone->>PC: {"type":"pair_request","deviceId":"...","deviceName":"Pixel"}
        PC-->>Phone: {"type":"pair_pin_required","pcName":"DESKTOP"}
        Note over PC: Tray Flyout displays 4-digit PIN
        Phone->>PC: {"type":"pair_submit","deviceId":"...","pin":"4821"}
        PC-->>Phone: {"type":"pair_result","ok":true,"authToken":"<64-hex>","pcName":"DESKTOP"}
    else Returning Paired Device
        Phone->>PC: {"type":"auth","deviceId":"...","authToken":"<64-hex>"}
        PC-->>Phone: {"type":"auth_result","ok":true,"streamGain":0.85,"switchingMode":"endpoint_mute"}
    end

    Note over BT,Phone: 3. Dual-Key Bluetooth Trigger & Stream Start
    BT->>Phone: ACL_CONNECTED (MAC + Name)
    Phone->>Phone: Match Inclusion/Exclusion lists + Unlisted rule
    Phone->>PC: {"type":"start_stream","udpPort":49154,"jitterBufferMs":30}
    PC->>PC: Switch/Mute Speaker + Start WasapiLoopbackCapture + Concentus 160kbps
    PC-->>Phone: {"type":"stream_started","sessionId":123456,"sampleRate":48000,"channels":2,"frameMs":20,"switchingMode":"endpoint_mute"}

    par 4a. Low-Latency Audio Plane (UDP :49154)
        loop Every 20 ms
            PC-)Phone: [Header 16 bytes | Opus Payload]
            Phone->>Phone: Jitter Buffer (10-100ms) -> MediaCodec Opus -> AudioTrack
        end
    and 4b. Heartbeat Fail-Safe (1000 ms / 3000 ms timeout)
        loop Every 1000 ms
            Phone->>PC: {"type":"heartbeat","ts":1735140000000}
            PC-->>Phone: {"type":"heartbeat_ack","ts":1735140000000}
        end
    and 4c. Post-Decode Gain & Media Sync
        PC-->>Phone: {"type":"set_stream_gain","gain":0.65}
        Phone->>Phone: AudioTrack.setVolume(0.65 * duckMultiplier)
        Phone->>PC: {"type":"media_state","title":"...","artist":"...","isPlaying":true,"albumArtBase64":"...","phoneMediaVolume":0.7}
        PC-->>Phone: {"type":"media_command","command":"play_pause"}
    end

    Note over PC,Phone: 5. Fail-Safe Disconnect / Missed Heartbeats
    opt 3 consecutive heartbeats missed (3000 ms) OR Stop requested
        PC->>PC: Stop capture + Unmute / Restore physical speakers
        PC-->>Phone: {"type":"stream_stopped","reason":"heartbeat_timeout"}
    end
```

---

## 4. WebSocket JSON Message Schemas (`ws://<pc-ip>:49153/ws`)

All messages are UTF-8 JSON objects containing a required string field `"type"`.

### 4.1 Discovery Reply (UDP `:49152`)
```json
{
  "type": "discover_reply",
  "pcId": "a1b2c3d4-...",
  "pcName": "WORKSTATION",
  "wsPort": 49153,
  "protocolVersion": 1
}
```

### 4.2 Pairing & Authentication
- **Phone → PC `pair_request`**:
  `{"type":"pair_request","deviceId":"android-uuid","deviceName":"Pixel 9"}`
- **PC → Phone `pair_pin_required`**:
  `{"type":"pair_pin_required","pcName":"WORKSTATION"}`
- **Phone → PC `pair_submit`**:
  `{"type":"pair_submit","deviceId":"android-uuid","pin":"4821"}`
- **PC → Phone `pair_result`**:
  `{"type":"pair_result","ok":true,"authToken":"<64-char-hex>","pcName":"WORKSTATION","error":null}`
- **Phone → PC `auth`**:
  `{"type":"auth","deviceId":"android-uuid","deviceName":"Pixel 9","authToken":"<64-char-hex>"}`
- **PC → Phone `auth_result`**:
  `{"type":"auth_result","ok":true,"streamGain":1.0,"switchingMode":"endpoint_mute","vbCableAvailable":false,"isStreaming":false}`

### 4.3 Heartbeat (1,000 ms interval / 3,000 ms fail-safe timeout)
- **Phone → PC `heartbeat`**: `{"type":"heartbeat","ts":1735140000123}`
- **PC → Phone `heartbeat_ack`**: `{"type":"heartbeat_ack","ts":1735140000123}`

### 4.4 Stream Lifecycle & Audio Settings
- **Phone → PC `start_stream`**:
  `{"type":"start_stream","udpPort":49154,"jitterBufferMs":30}`
- **Phone → PC `stop_stream`**:
  `{"type":"stop_stream","reason":"bt_disconnected"}`
- **PC → Phone `stream_started`**:
  `{"type":"stream_started","sessionId":305419896,"sampleRate":48000,"channels":2,"frameMs":20,"bitrate":160000,"switchingMode":"endpoint_mute"}`
- **PC → Phone `stream_stopped`**:
  `{"type":"stream_stopped","reason":"user_stopped | heartbeat_timeout | ws_closed | error"}`
- **PC → Phone `set_stream_gain`**:
  `{"type":"set_stream_gain","gain":0.75}` (clamped `0.0..1.0`)
- **PC → Phone `loopback_silence_warning`**:
  `{"type":"loopback_silence_warning","active":true,"message":"Muted endpoint is outputting silent loopback. Switch to Virtual Cable Mode (VB-Cable)."}`
- **PC → Phone `switching_mode_changed`**:
  `{"type":"switching_mode_changed","switchingMode":"virtual_cable","vbCableAvailable":true}`

### 4.5 Remote Phone Media Control
- **Phone → PC `media_state`**:
  ```json
  {
    "type": "media_state",
    "title": "Midnight City",
    "artist": "M83",
    "isPlaying": true,
    "albumArtBase64": "<jpeg-base64-max-160px>",
    "phoneMediaVolume": 0.65
  }
  ```
- **PC → Phone `media_command`**:
  `{"type":"media_command","command":"play_pause | next | previous | play | pause"}`
- **PC → Phone `set_phone_volume`**:
  `{"type":"set_phone_volume","volume":0.65}` (clamped `0.0..1.0`)

---

## 5. Binary UDP Audio Packet Format (Port `49154`, Big-Endian)

Total fixed header size: **16 bytes** (`network byte order` / big-endian), immediately followed by the raw Opus frame payload (max 1,276 bytes; typical 20 ms frame @ 160 kbps ≈ 400 bytes, well under the 1,500-byte Ethernet MTU).

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                        sequenceNumber                         |  bytes 0..3   (uint32 BE)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                           timestamp                           |  bytes 4..7   (uint32 BE, 48 kHz samples)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                           sessionId                           |  bytes 8..11  (uint32 BE, auth stream id)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|         payloadLength         |            flags              |  bytes 12..15 (uint16 BE, uint16 BE)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                       opusPayload (...)                       |  bytes 16..(16 + payloadLength - 1)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

| Field | Offset | Size | Type | Description |
| :--- | :--- | :--- | :--- | :--- |
| `sequenceNumber` | `0` | 4 | `uint32` BE | Monotonic counter starting at `0` per stream session; used by jitter buffer for reordering and gap detection. |
| `timestamp` | `4` | 4 | `uint32` BE | Media sample clock incremented by `960` per 20 ms frame at 48 kHz. |
| `sessionId` | `8` | 4 | `uint32` BE | Random per-stream ID sent in `stream_started`; rejects stale/spoofed LAN packets. |
| `payloadLength` | `12` | 2 | `uint16` BE | Exact byte length of `opusPayload` (`1..1276`). |
| `flags` | `14` | 2 | `uint16` BE | Reserved bitfield (`0x0000` normal frame; `0x0001` stream-reset marker). |
| `opusPayload` | `16` | N | `byte[N]` | Single raw Opus packet (48 kHz, stereo, 20 ms, CBR 160 kbps). |

### Android `MediaCodec` (`audio/opus`) CSD Setup
Because UDP carries raw Opus frames (not Ogg/WebM containers), Android `MediaCodec` is configured with three Codec-Specific Data buffers in `MediaFormat`:
- `csd-0`: 19-byte RFC 7845 `OpusHead` (`"OpusHead"`, version `1`, channels `2`, pre-skip `312` LE, input rate `48000` LE, output gain `0` LE, mapping family `0`).
- `csd-1`: 8-byte native-endian `Long` pre-skip in nanoseconds (`(312L * 1_000_000_000L) / 48000L = 6_500_000L` ns).
- `csd-2`: 8-byte native-endian `Long` seek pre-roll in nanoseconds (`80_000_000L` ns).
