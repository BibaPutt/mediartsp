<div align="center">

<img src="docs/logo.png" width="150" alt="MediaRTSP logo">

# MediaRTSP

**Turn your phone into a private RTSP media server.**

Pick a video on your phone and watch it on any RTSP client — VLC, mpv, ffplay, a TV box, or the CastPanel receiver. No PC, no cloud, no account: the phone does the decoding and packetising and serves the stream over your own Wi-Fi.

![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Kotlin Compose](https://img.shields.io/badge/Android-Kotlin%20%2B%20Compose-7F52FF?logo=kotlin&logoColor=white)
![MediaCodec + FFmpeg](https://img.shields.io/badge/Pipeline-MediaCodec%20%2B%20FFmpeg-007808?logo=ffmpeg&logoColor=white)
![RTSP/1.0](https://img.shields.io/badge/Server-RTSP%2F1.0-343434)
![License GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue)

**[Download the latest APK](https://github.com/BibaPutt/mediartsp/releases/latest)** — or build it yourself below.

</div>

---

## What is MediaRTSP?

MediaRTSP is a small Android app that turns a single phone into a one-file RTSP server. Pick a video from your phone's storage, press **Play**, and the app starts an RTSP server on your local network:

```
rtsp://<phone-ip>:8554/stream
```

Any RTSP client on the same Wi-Fi can open that URL and watch. The phone reads the file, hands frames to a hand-written RTSP/RTP server, and keeps running in the background with a foreground-service notification until you stop it.

```mermaid
flowchart LR
    File["Video file<br/>(Storage Access Framework)"] --> Engine["MediaEngine<br/>probe · packet-copy · transcode"]
    Engine -->|"H.264 / HEVC + AAC / L16 frames"| Server["RtspServer<br/>RTSP/1.0 · RTP packetiser"]
    Server -- "UDP RTP or TCP interleaved" --> Client["RTSP client<br/>VLC · mpv · ffplay · CastPanel"]
    Service["StreamService<br/>foreground notification"] -. keeps alive .-> Server
```

## What it is not

| It is… | It is not… |
| --- | --- |
| A LAN-only RTSP server for **one video file at a time** | A camera app, ONVIF device or NVR. There is no camera capture and no recording. |
| A small, readable Kotlin app with a hand-written RTSP server | A media library like Plex/Jellyfin. There is no catalogue, no web UI and no multi-file playlist. |
| An unauthenticated server meant for your home Wi-Fi | Safe to expose to the internet. There is no login, no TLS and no per-client access control. |
| A private, actively used project shared as source | A polished consumer product. There is no Play Store release; builds are debug builds. |

## Features

- **Pick any video** — uses the system file picker (Storage Access Framework), so no storage permission is needed. Images can be picked too, but only for the in-app preview.
- **In-app preview** — the chosen clip plays locally with Media3 ExoPlayer before and while you stream it.
- **Smart codec path** — H.264/HEVC video and AAC audio are packet-copied straight from the file when possible; anything else (VP9, AV1, rotated clips, odd sizes, other audio codecs) is transcoded on the phone.
- **FFmpeg fallback** — files that MediaCodec cannot decode or encode are converted once (H.264/AAC MP4, cached in `cacheDir`) and then streamed through the fast path.
- **Your choice of output** — stream orientation (Always Portrait / Always Landscape) and video codec (Auto / H.264 / HEVC) are set per stream.
- **Background streaming** — a foreground service with a stoppable notification keeps the server alive when you leave the app. Swiping the app from recents stops the stream.
- **Configurable port** — anything from 1024 to 65535; the default is 8554.
- **Loop or stop** — loop for viewers by default, or stop automatically after the video has played once.

## Requirements

- An **arm64** Android phone running **Android 8.0 (API 26)** or newer.
- The phone and the viewing device on the **same local network**.
- An RTSP client: [VLC](https://www.videolan.org/), [mpv](https://mpv.io/), `ffplay`, or the CastPanel receiver.
- For building: **JDK 21** and an Android SDK with API 37 platform + build tools.

## Build & install

```bash
# Point Gradle at your SDK (or set ANDROID_HOME)
echo "sdk.dir=/path/to/android-sdk" > local.properties

# Build the debug APK
./gradlew :app:assembleDebug

# Install on a connected phone
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows use `gradlew.bat` instead of `./gradlew`.

> The APK is signed with the local debug key. Building on a different machine produces a different signature — uninstall the old copy first, which clears app data.

## Usage

1. Open **MediaRTSP** and tap **Pick media**, then choose a video.
2. Press **Play**. The app prepares the stream and shows the URL to use, for example `rtsp://192.168.1.42:8554/stream`.
3. Open that URL in your RTSP client:
   - **VLC**: Media → Open Network Stream
   - **mpv**: `mpv rtsp://192.168.1.42:8554/stream`
   - **ffplay**: `ffplay -rtsp_transport tcp rtsp://192.168.1.42:8554/stream`
4. Tap **Stop** in the app, or use **Stop** on the notification, when you are done.

## Settings

| Setting | Default | What it does |
| --- | --- | --- |
| **RTSP port** | `8554` | Port the server listens on (1024–65535). |
| **RTSP stream orientation** | Always Landscape | Rotates every streamed video into the chosen family. The app's own screens always stay portrait. |
| **Stream video codec** | Auto | **Auto** copies the file's H.264/HEVC when it can and transcodes otherwise. **H.264** and **HEVC (H.265)** force that output codec. |
| **Auto-stop after the video plays once** | Off | Off means the stream loops for every new viewer. On means the stream and server stop when playback reaches the end. |

Saving settings restarts a running stream so the change applies immediately.

## RTSP & media details

- **URL**: `rtsp://<phone-ip>:<port>/stream` — the phone's Wi-Fi (`wlan*`) IPv4 address is picked automatically.
- **Methods**: `OPTIONS`, `DESCRIBE`, `SETUP`, `PLAY`, `PAUSE`, `TEARDOWN`.
- **Tracks**:
  - Video, payload type **96** — H.264 (`H264`) or H.265 (`H265`) with `sprop-parameter-sets`, `framesize` and `trackID=0`.
  - Audio, payload type **97** — AAC (`MPEG4-GENERIC`, with `AudioSpecificConfig`) or raw PCM (`L16`, 16-bit big-endian) with `trackID=1`.
- **Transport**: RTP over UDP, or RTP over RTSP (TCP interleaved) when the client asks for it.
- **Sessions**: one active viewer session at a time; a new `SETUP` replaces the previous one. Each file plays once per server start — reconnecting does not restart it.
- **Auth**: none. Keep it on your LAN.
- **Encoding**: hardware MediaCodec decoder → encoder when transcoding, at roughly `width × height × 4` bits per second (clamped to 1–20 Mbps). FFmpegKit (`ffmpeg-kit-full-gpl`) is only used as the fallback converter.

## Project structure

```
mediartsp/
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── java/app/mediartsp/
│   │   ├── MainActivity.kt          Compose UI: pick, preview, play, stop
│   │   ├── SettingsActivity.kt      port, orientation, codec, auto-stop
│   │   ├── StreamService.kt         foreground service + notification
│   │   ├── StreamPrefs.kt           SharedPreferences-backed settings
│   │   ├── MediaInfo.kt             probe + preview helpers
│   │   ├── MediaRtspApp.kt          Application: owns the controller
│   │   └── rtsp/
│   │       ├── StreamController.kt  ties engine + server to the UI state
│   │       ├── MediaEngine.kt       MediaCodec/FFmpeg probe + pipeline
│   │       └── RtspServer.kt        RTSP/1.0 server + RTP packetiser
│   └── res/                         theme values, launcher icon, notification icon
├── docs/logo.png
├── gradle/wrapper/                  Gradle 9.9.1 wrapper
├── build.gradle.kts                 AGP 9.5.1 + Compose plugin
├── settings.gradle.kts
└── LICENSE
```

## Limitations

- **LAN only, no security.** Do not port-forward the RTSP port to the internet.
- **One viewer at a time.** A second `SETUP` takes over from the first.
- **arm64 only.** The FFmpegKit binaries are filtered to `arm64-v8a`.
- **Debug builds only.** See the build note above.
- **HEVC needs a capable client.** If your player cannot decode H.265, leave the codec on Auto or H.264.
- **No audio-only or image streaming.** Images are shown in the app's preview only.

## License

MediaRTSP is licensed under **[GPL-3.0](LICENSE)**. The app links `com.arthenica:ffmpeg-kit-full-gpl:6.0-2`, which is why the project uses GPL-3.0 as a whole.

## Credits

Built by [Arshdeep Singh (BibaPutt)](https://github.com/BibaPutt). Thanks to the FFmpegKit, Media3, Jetpack Compose and VLC/mpv communities.

---

<p align="center">
  <sub><b>#Android</b> · <b>#Kotlin</b> · <b>#JetpackCompose</b> · <b>#RTSP</b> · <b>#MediaCodec</b> · <b>#FFmpeg</b> · <b>#MediaServer</b> · <b>#Streaming</b> · <b>#SelfHosted</b> · <b>#CastPanel</b> · <b>#MediaRTSP</b></sub>
</p>
