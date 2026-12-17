# AudioBridge — User Guide

**One earphone for your PC and phone.** AudioBridge lets a single earphone
(wired or Bluetooth) be shared between a Windows PC and an Android phone:
the earphone stays connected to one device (**Host**), and the other device
(**Client**) streams its system audio to the Host over Wi-Fi. When the Client's
audio starts, the Host's own media auto-pauses; when it stops, local media
resumes. Bluetooth carries the control channel — audio goes over the local
network for minimum delay.

---

## Download

Pre-built installers are on the
[**Releases**](https://github.com/ABDULLAH-AMJID/AudioBridge/releases) page:

- **Windows:** `AudioBridge-Setup-1.0.2.exe` (Windows 10/11, x64)
- **Android:** `AudioBridge.apk` (Android 10+, API 29+)

---

## Install

| Platform | File | Notes |
|---|---|---|
| Windows | `AudioBridge-Setup-1.0.2.exe` | Installs to `%LOCALAPPDATA%\AudioBridge`, creates Start-menu + desktop shortcuts, adds an Uninstall entry. Shows one UAC prompt — the installer needs it to add the firewall rule that lets audio stream in. |
| Android | `AudioBridge.apk` | Android 10 (API 29) or newer. Enable *Install unknown apps* for your file manager/browser when prompted. |

---

## First-time setup (once)

1. **Pair the devices over Bluetooth** — in Windows: *Settings → Bluetooth →
   Add device*; on the phone: pair as usual. AudioBridge only uses Bluetooth
   for its control channel, so any paired device works.
2. **Join the same Wi-Fi network** on both devices (audio transport).
3. Open AudioBridge on both sides.

## Everyday use

1. **Choose the role** on each device:
   - **Host** = the device the earphone is plugged into / paired with.
     It receives and plays the other device's audio, and auto-pauses its own
     media while the stream is active.
   - **Client** = the device whose audio you want to hear in the earphone.
2. Pick the paired PC in the device list → **Connect** (either side can
   initiate; both apps listen).
3. Press **Start streaming** on both devices.
   - Android Client asks for **screen-capture consent once per session** —
     this is Android's mandatory permission for reading system audio.
     Nothing on your screen is recorded or transmitted.
4. Done — the Client's audio now plays through the Host's earphone.
   The status pill turns green; live stats (latency, packets, loss) update.

**Stop** ends the stream (local media resumes on the Host). The Bluetooth
connection stays for the next Start.

## Latency presets

| Preset | Jitter pre-buffer | Use when |
|---|---|---|
| Ultra low | ~30 ms | Clean, close Wi-Fi (default experience target) |
| Balanced | ~60 ms | Typical home/office Wi-Fi |
| Stable | ~120 ms | Busy or congested networks |

End-to-end delay is roughly *preset + ~30 ms* on a clean LAN (wired earphone).
Bluetooth earbuds add their own inherent A2DP delay (~100–200 ms) — that is a
property of Bluetooth audio itself and applies to any app.

## Auto-pause details

- **Windows Host:** pauses/resumes *every* playing media session via the
  System Media Transport Controls (Spotify, browsers, VLC, Groove, …), and
  resumes exactly the ones it paused.
- **Android Host:** requests transient audio focus, which pauses well-behaved
  media apps; focus is released when the stream's audio stops.

## Troubleshooting

| Symptom | Fix |
|---|---|
| "No paired devices" | Pair the PC and phone in system Bluetooth settings first, then tap **Refresh**. |
| Connect fails | Make sure Bluetooth is ON on both sides and the device is paired (not just discovered). |
| Connected but no audio | Press **Start** on *both* devices; check both are on the same Wi-Fi; check the log panel. |
| Client can't capture audio | Re-grant the screen-capture dialog; some apps opt out of capture (rare). Android also requires the *Microphone* permission for the app. |
| Stutter / high packet loss | Switch the preset to **Stable**, move closer to the router, or use 5 GHz Wi-Fi. |
| Same Wi-Fi but still no audio | Some routers (hostels/hotels) enable **AP/client isolation** — disable it in the router settings, or use a mobile hotspot instead. |
| Windows media doesn't pause | A few apps (some games/browsers) don't expose SMTC — those can't be auto-paused. |

## Technical summary

- **Control:** Bluetooth SPP (RFCOMM), newline-delimited JSON
  (`HELLO`, `AUDIO_START/STOP`, `PING/PONG`, `BYE`) — carries the peers' IPs.
- **Audio:** UDP port 47821, PCM16 little-endian, 48 kHz stereo, 5 ms frames
  (960-byte payloads — one MTU, no fragmentation), sequence-ordered jitter
  buffer with silence fill on loss.
- **Windows:** C# / .NET 8, Avalonia, NAudio (WASAPI loopback + event-driven
  playback), WinRT SMTC, 32feet.NET Bluetooth.
- **Android:** Kotlin, minSdk 29, foreground service
  (`mediaPlayback` / `mediaProjection`), AudioPlaybackCapture, AudioFocus,
  AudioTrack low-latency.
- **Protocol details:** see `RESEARCH.md`.

## Building from source

**Windows** — needs the [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0) and [NSIS](https://nsis.sourceforge.io):

```bash
cd windows
dotnet publish -c Release -r win-x64 --self-contained true -o ../dist/win
cd ../installer
makensis setup.nsi        # packs ../dist/win into AudioBridge-Setup-1.0.2.exe
```

**Android** — needs JDK 17 and the Android SDK (API 34):

```bash
cd android
gradle assembleRelease    # APK: app/build/outputs/apk/release/
```

Release signing is optional: add `keystore.properties`
(`storePassword` / `keyAlias` / `keyPassword`) and `audiobridge.keystore`
next to the `android/` folder (both gitignored) — otherwise the build
produces an unsigned release APK.

## Uninstall

- Windows: *Settings → Apps → AudioBridge → Uninstall*, or the Start-menu
  Uninstall shortcut.
- Android: uninstall the app normally (all permissions are revoked by the OS).
