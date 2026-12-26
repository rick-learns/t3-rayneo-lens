# T3 RayNeo Lens

An unofficial, ultra-lean standalone Android companion and zero-dependency Node 24 bridge for your own **RayNeo iO** smart glasses (stock Strix OS firmware). Say **"Hey RayNeo"** hands-free — no controller and no phone out of your pocket — to talk directly to a dedicated **T3 Code** thread over your private Tailscale tailnet, with live model and thinking-level switching from the phone Settings sheet.

> **Disclaimer:** Unofficial community project intended **only for your own glasses**. Not affiliated with, endorsed by, or sponsored by RayNeo, T3 Code, or Tailscale. See [SECURITY.md](SECURITY.md) before deploying.

## Preview

### Rendered HUD Shot (`Save HUD Shot` / say *"save that"*)

![T3 RayNeo Lens HUD Shot](docs/hud-shot.png)

### Companion App (1-Screen Main UI & Live Model Settings)

<table>
  <tr>
    <td align="center"><img src="docs/app-main.png" alt="T3 RayNeo Lens main screen" width="320" /><br /><sub><b>Main screen</b> — one-tap connect, live glasses battery, local Whisper, HUD Shot saver</sub></td>
    <td align="center"><img src="docs/app-settings.png" alt="T3 RayNeo Lens settings sheet" width="320" /><br /><sub><b>Settings</b> — live T3 model & thinking picker, follow-up window, private bridge</sub></td>
  </tr>
</table>

## How It Works

```text
RayNeo iO (stock firmware, mic LED off until on-chip wake)
   │  "Hey RayNeo" wake (0x0D) -> 16 kHz Opus audio
   ▼
Android app (Android 14+, arm64-v8a, connectedDevice FGS)
   ├── Local offline Whisper (sherpa-onnx whisper-base.en int8, SHA-256 verified)
   ├── Thinking keepalive + whole-phrase voice exit ("thanks", "done", "close")
   └── On-phone monochrome-green HUD Shot saver (MediaStore Gallery, no ADB)
          │  Private Tailscale HTTPS + Bearer token
          ▼
Node 24 bridge (bridge/server.mjs, built-in node:sqlite, zero npm deps)
   └── Dedicated T3 Code thread (live model/thinking switching via /config)
```

> **Note on HUD Shot & Privacy:** RayNeo iO hardware has no camera and stock firmware has no framebuffer readback over Bluetooth. **Save HUD Shot** redraws the last prompt and reply as a monochrome-green waveguide card in `Pictures/RayNeoHUD` (shared media visible to gallery apps and any cloud photo backup you have enabled).

> **Note on Voice Privacy:** Audio stays on your phone by default via local `sherpa-onnx` Whisper. Remote `/transcribe` fallback to your bridge is **off by default** and must be explicitly enabled in Settings.

> **Note on Bluetooth Pairing:** The app preserves an existing bound phone ID from classic-bonded glasses so you do not have to unbind the official RayNeo app. Only pair and connect your own glasses.

## Prerequisites

- **Phone:** Android 14+ (API 34+), `arm64-v8a` device with Tailscale installed.
- **Bridge host:** Node.js 24+ (uses built-in `node:sqlite`), Tailscale, and the `t3` CLI from [T3 Code](https://t3.codes) authenticated and pointing at a dedicated thread.
- **Build host:** JDK 17+ and Android SDK platform & build-tools 35.

## Quickstart

### 1. Start the private bridge (Node 24 + T3 Code)

```sh
mkdir -p ~/.config/t3-rayneo-lens && chmod 700 ~/.config/t3-rayneo-lens
cp bridge/.env.example ~/.config/t3-rayneo-lens/bridge.env
chmod 600 ~/.config/t3-rayneo-lens/bridge.env
# Edit bridge.env: set RAYNEO_BRIDGE_TOKEN (openssl rand -hex 32) and RAYNEO_THREAD_ID
set -a && source ~/.config/t3-rayneo-lens/bridge.env && set +a
node bridge/server.mjs
```

Expose `127.0.0.1:8790` privately on your tailnet (**never** use `tailscale funnel`):

```sh
sudo tailscale serve --bg --https=8443 http://127.0.0.1:8790
```

**Customizing models:** The built-in presets in `bridge/server.mjs` are examples. To customize the providers, models, and thinking levels shown in the phone Settings sheet, copy [bridge/models.example.json](bridge/models.example.json), edit it for your T3 Code providers, and set `RAYNEO_MODELS_FILE` in `bridge.env`.

### 2. Fetch the pinned `sherpa-onnx` AAR and build the APK

```sh
./setup.sh                                   # downloads & SHA-256 verifies sherpa-onnx 2.0.4 AAR
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew assembleDebug                      # builds arm64-v8a APK (~34 MB, zero secrets embedded)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. First run on your phone

1. Open **T3 RayNeo Lens**, tap **Connect my glasses**, and allow Nearby devices + Notifications.
2. Open **Settings (⚙)**, paste your Tailscale Bridge URL and Access Token, tap **Test connection**, and pick your default model & thinking level.
3. Tap **Download (161 MB)** on the Voice chip to install `whisper-base.en` int8 locally into app-private storage (SHA-256 verified, resumable).
4. Pause or revoke Bluetooth access for the official RayNeo app so it does not compete for the glasses link, then say **"Hey RayNeo"**.

## Checks

```sh
./gradlew testDebugUnitTest
node --test bridge/test/*.test.mjs
```

## Licensing & Attribution

MIT licensed ([LICENSE](LICENSE)). Incorporates and adapts Bluetooth framing, guest authentication, BLE callback gating, and Opus timing from `joey12725/rayneo-io-hud` (MIT), `Tobi1chi/OpenRayneo` (Apache-2.0), and `ruchirlives/OpenRayneo` (Apache-2.0), plus `k2-fsa/sherpa-onnx` (Apache-2.0). The `0x0D` voice-assistant JSON message shapes are independently implemented in Kotlin from documented wire protocol facts; no Turbo-IO code is incorporated. See [NOTICE](NOTICE) and [LICENSE-OpenRayneo](LICENSE-OpenRayneo).
