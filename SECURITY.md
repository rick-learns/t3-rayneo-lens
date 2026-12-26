# Security & Threat Model

## What the bridge token grants

`RAYNEO_BRIDGE_TOKEN` authenticates HTTP requests from the Android app to `bridge/server.mjs`, which sends prompts to your configured T3 Code thread and changes that thread's active model/thinking level.

Treat the token as **direct control over that T3 Code agent**:

- Use a random token of at least 32 characters (`openssl rand -hex 32`).
- Store `bridge.env` with `chmod 600` outside the repository.
- Keep `HOST=127.0.0.1` and expose the bridge **only** over a private tailnet (`tailscale serve`), never publicly (`tailscale funnel` or port-forwarding).
- Point `RAYNEO_THREAD_ID` at a dedicated, low-privilege workspace thread (or an approval-required mode) if you do not want voice prompts running destructive host commands.
- Never share or attach an APK built with `-PembedToken=true` — that flag bakes your private URL and token into `BuildConfig`.
- Changing the Bridge URL in Settings to a different host or port requires re-entering the access token; saved tokens are never reused across origins.

## Unauthenticated voice channel & audio privacy

The RayNeo iO microphone streams audio after the on-chip `"Hey RayNeo"` wake word without speaker verification:

- Anyone near you (or audio from a speaker) can trigger a prompt while you wear the glasses.
- Keep the bridge bound to a dedicated thread where risky actions require approval at your desk (`status: "approval_needed"`).
- **Local-first speech recognition:** Raw voice audio stays on your phone by default (`sherpa-onnx` `whisper-base.en` int8). Remote `/transcribe` fallback to your bridge is **off by default** and requires explicitly enabling **Allow bridge voice fallback** in Settings (and configuring `RAYNEO_STT_URL` on the bridge).

## Bluetooth link & own-device use

- This app is intended **only for your own RayNeo iO glasses** already paired to your phone.
- Classic Bluetooth bonding protects the RFCOMM channel; BLE guest authentication uses public inputs and preserves an existing bound phone ID so you do not have to unbind the official companion app.
- During setup, newly discovered (unbonded) devices always require explicit user confirmation showing the device name and Bluetooth address.

## Local data & HUD shots

- **Bridge SQLite:** prompts and replies are stored in plaintext SQLite (`0600` inside a `0700` directory) and pruned to the most recent `RAYNEO_MAX_TURNS` (default `500`, must be a positive integer) completed exchanges.
- **Phone token:** stored in app-private `SharedPreferences` and excluded from Android cloud backup and device-to-device transfer via `data_extraction_rules.xml`.
- **Whisper model files:** SHA-256 verified on download into app-private `filesDir/stt` (inaccessible to other apps, excluded from backup).
- **HUD shots:** **Save HUD Shot** writes rendered PNG cards containing the last prompt and reply to shared `Pictures/RayNeoHUD`, which is visible to gallery apps and any cloud photo backup enabled on your phone.

## Reporting a Vulnerability

If you find a security issue, please report it privately via GitHub Private Vulnerability Reporting on this repository rather than opening a public issue.
