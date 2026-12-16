# AudioBridge — Professional Research & Architecture Document

**Project:** One earphone (wired or Bluetooth) shared between a Windows PC and an Android phone,
with automatic audio switching and auto-pause. Zero noticeable delay.
**Date:** 16 December 2026

---

## 1. Problem Analysis

| Constraint | Reality |
|---|---|
| Bluetooth earbuds (single-connection) | Can only be paired to **one** device at a time. Switching devices requires a full Bluetooth re-connection (typically 1–3 seconds, often unreliable). |
| Wired earphone | Analog signal. Software cannot "connect" it to two digital devices. It must stay plugged into **one** device. |
| Requirement | Audio from **either** device must be heard through the earphone, with the other device's audio automatically paused. |

### Key insight (the professional solution)
Instead of switching the *earphone's connection* (slow, unreliable), keep the earphone
connected to **one** device — the **Host** — and **stream the other device's audio to the Host**
over the local network. The Host plays the streamed audio through the earphone.

- No Bluetooth re-connection ever happens → no switching delay.
- Works **identically** for wired earphones and Bluetooth earbuds (both are just the Host's output device).
- Proven approach: SoundWire, AudioRelay and similar tools stream PC↔phone audio with
  Opus + UDP at **25–80 ms** end-to-end latency on Wi-Fi.

---

## 2. Technology Research

### 2.1 System-audio capture

**Windows — WASAPI loopback**
- `AUDCLNT_STREAMFLAGS_LOOPBACK` captures the full system mix of a render device.
- NAudio `WasapiLoopbackCapture` (v2) / `WasapiRecorder.WithLoopbackCapture()` (v3).
- Capture latency ≈ 10–20 ms. No driver installation needed.

**Android — AudioPlaybackCapture API (API 29+)**
- `MediaProjection` token (user consent dialog — Android system requirement) +
  `AudioPlaybackCaptureConfiguration` + `AudioRecord`.
- Captures `USAGE_MEDIA`, `USAGE_GAME`, `USAGE_UNKNOWN` playback.
- Requires `RECORD_AUDIO` permission + a foreground service.
- Capture latency ≈ 20–40 ms depending on buffer size.

### 2.2 Codec — Opus (RFC 6716)
- Algorithmic delay: **26.5 ms** at 20 ms frames (16.5 ms at 10 ms frames).
- 48 kHz stereo at 64–128 kbps VBR — a fraction of uncompressed PCM (~1.5 Mbps).
- In-band FEC + packet-loss concealment hides Wi-Fi glitches.
- **Concentus** (pure C# / pure Java Opus) → identical codec on both platforms, zero native dependencies.

### 2.3 Transport
- **Audio:** UDP (RTP-style sequence numbers + timestamps). UDP is correct for real-time audio:
  a late packet is useless, so we conceal rather than retransmit.
- **Control/discovery:** Bluetooth SPP (RFCOMM) — as requested — carries role negotiation,
  `AUDIO_START` / `AUDIO_STOP` events, latency pings and status. UDP broadcast discovery
  on the LAN is included as a convenience.
- **Fallback:** if no LAN is available, audio can fall back to the Bluetooth SPP channel
  (higher latency, still functional).

### 2.4 Auto-pause of local audio
- **Windows Host:** `GlobalSystemMediaTransportControlsSessionManager` →
  `TryPauseMediaAsync()` on the active media session; `TryPlayMediaAsync()` on resume.
  (Fallback: `SendInput` media key.)
- **Android Host:** `AudioManager.requestAudioFocus(AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)`
  pauses other apps; abandoning focus resumes them.

### 2.5 Latency budget (Wi-Fi LAN, typical)

| Stage | Delay |
|---|---|
| Capture (WASAPI loopback / AudioPlaybackCapture) | 10–40 ms |
| Opus encode (20 ms frame) | ~26 ms |
| Network (Wi-Fi LAN) | 2–10 ms |
| Adaptive jitter buffer | 40–80 ms |
| Opus decode | ~5 ms |
| Playback (WASAPI / AAudio low-latency) | 10–30 ms |
| **Total end-to-end** | **≈ 80–150 ms** |

> Honest note: Bluetooth earbuds add their own inherent A2DP latency (~100–200 ms) no matter
> what app you use — that is a property of Bluetooth audio itself, not of AudioBridge.
> AudioBridge's own contribution is kept to the minimum above. Wired earphones have no such
> extra delay.

---

## 3. Architecture

```
┌─────────────────────────────┐        ┌─────────────────────────────┐
│  HOST device                │        │  CLIENT device              │
│  (earphone connected here)  │        │  (the other device)         │
│                             │        │                             │
│  • Plays LOCAL audio        │        │  • Captures system audio    │
│  • Receives streamed audio  │◄───────│  • Opus encode (20 ms)      │
│  • Plays it via earphone    │  UDP   │  • Streams to Host          │
│  • Auto-pauses local audio  │        │  • Sends AUDIO_START/STOP   │
│    when stream starts       │        │                             │
└──────────────┬──────────────┘        └──────────────┬──────────────┘
               │                                      │
               └────── Bluetooth SPP (control) ───────┘
                       HELLO / role / AUDIO_START /
                       AUDIO_STOP / PING / STATUS
```

- Either device can be Host or Client; roles are switchable from the UI.
- The earphone (wired 3.5 mm / USB, or Bluetooth earbuds paired to the Host) never moves.
- When the Client's audio starts → Host pauses its local audio → streamed audio plays.
  When the Client's audio stops → Host resumes its local audio.

---

## 4. Protocol Specification

| Channel | Transport | Port / UUID |
|---|---|---|
| Discovery | UDP broadcast | 47820 |
| Control | Bluetooth SPP (RFCOMM) | UUID `6e400001-b5a3-f393-e0a9-e50e24dcca9e` (Nordic UART) |
| Audio | UDP unicast (fallback: SPP) | 47821 |

**Control messages** (newline-delimited JSON over SPP):
`HELLO`, `SET_ROLE`, `AUDIO_START`, `AUDIO_STOP`, `PING`, `PONG`, `STATUS`, `BYE`

**Audio packet:** `[seq:u32][timestamp:u64][len:u16][Opus frame…]`
Opus: 48 kHz, stereo, 20 ms frames, VBR ~96 kbps, `OPUS_APPLICATION_AUDIO`.

---

## 5. Deliverables

| Deliverable | Stack |
|---|---|
| Windows app + installer (`AudioBridge-Setup.exe`) | C# / .NET 8, Avalonia UI, NAudio (WASAPI), Concentus (Opus), 32feet.NET (Bluetooth SPP), WinRT SMTC, NSIS installer |
| Android app (`AudioBridge.apk`) | Kotlin, minSdk 29, ForegroundService, AudioPlaybackCapture, Concentus, Bluetooth SPP, UDP, AAudio low-latency |

---

## 6. Implementation Decisions (final — as built)

These decisions were made during implementation and supersede parts of the research above:

1. **Wire format: raw PCM16 instead of Opus.**
   The final audio packet carries **PCM16 little-endian, 48 kHz stereo, 5 ms frames
   (960-byte payload)** — small enough for a single Wi-Fi/Ethernet MTU datagram
   (no IP fragmentation). Rationale:
   - At 192 kbps, bandwidth is trivial for any LAN (Opus would save ~half — irrelevant here).
   - **Zero codec delay** (~26 ms saved vs. Opus) — directly serves the "no delay" requirement.
   - Removes the native Opus library requirement on Android (no NDK/JNI), eliminating a
     whole class of build/runtime risk; Concentus removed from the Windows app as well.
   - Packet loss on a clean LAN ≈ 0; the jitter buffer fills gaps with silence.
   - If a lossy network is ever needed, swapping a codec back in is localized to
     `AudioFormat` (Windows) / `AudioSender|AudioReceiver` (Android).

2. **Control channel UUID: standard SPP** `00001101-0000-1000-8000-00805F9B34FB`
   (`BluetoothService.SerialPort` on Windows) instead of the Nordic UART UUID —
   maximum compatibility with Android's `createRfcommSocketToServiceRecord` and Windows
   RFCOMM listeners. Both sides listen; either side may connect.

3. **Discovery:** no UDP broadcast. The Bluetooth SPP `HELLO` message carries each
   device's IPv4 address + UDP port; audio flows over the resulting unicast endpoint.

4. **Latency presets** (Ultra/Balanced/Stable = 30/60/120 ms) map to the **receive-side
   jitter pre-buffer depth**; the WASAPI device buffer is fixed at 20 ms (event-driven)
   and Android uses `PERFORMANCE_MODE_LOW_LATENCY`. Updated budget with PCM:

   | Stage | Delay |
   |---|---|
   | Capture (WASAPI loopback / AudioPlaybackCapture) | 10–40 ms |
   | Codec | **0 ms** (PCM) |
   | Network (Wi-Fi LAN) | 2–10 ms |
   | Jitter pre-buffer (preset) | 30–120 ms |
   | Playback (WASAPI / AudioTrack low-latency) | 10–20 ms |
   | **Total end-to-end** | **≈ 50–180 ms** (Ultra ≈ 50–70 ms) |

5. **Auto-pause implementation:** Windows Host uses SMTC
   (`GlobalSystemMediaTransportControlsSessionManager.RequestAsync()` → `TryPauseAsync()` /
   `TryPlayAsync()`, media-key fallback; resumes only if something was actually paused).
   Android Host requests `AUDIOFOCUS_GAIN_TRANSIENT` (pauses well-behaved media apps) and
   abandons focus on `AUDIO_STOP`.

6. **Session robustness:** the jitter buffers resync when the sender's sequence number
   restarts (app restart), and playout stays silent until the pre-buffer depth is reached.

## 7. Known Limitations (transparent)

1. Android requires a **user-consent dialog** each time audio capture starts (system security rule — cannot be bypassed).
2. A small number of Android apps opt out of being captured (rare; most media apps allow it).
3. SMTC pause works with most media apps (browsers, VLC, Spotify, YouTube…); a few apps may ignore it.
4. Bluetooth earbuds' inherent A2DP latency applies on top of the app's latency (see §2.5).
5. Both devices must be able to reach each other (same Wi-Fi for UDP audio; Bluetooth range for SPP control).
