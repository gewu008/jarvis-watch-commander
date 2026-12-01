# J.A.R.V.I.S. Watch Commander (`v2.0.0`)

Unified Single-Brain Wear OS Voice Commander for **Antigravity IDE**, **Watch/Phone Controls**, and **Google Cloud Vertex AI**.

面向 **Wear OS（如 Galaxy Watch 8 Classic）** 与桌面端 **Antigravity** 的**统一单脑语音总管**：以 Watch 端 Vertex AI（Gemini + Cloud TTS MP3）作为唯一核心大脑，彻底免除电脑显卡显存占用与本地 WAV 音频推流（零爆音），通过 18 项原生工具兼顾桌面多窗口调度、手表硬件控制、手机通讯录拨号、微信/来电通知轻声提醒与正文按需语音播报。

---

## Architecture / 核心架构

```text
┌───────────────────────────────────────────────────────────────────────────┐
│                         Wear OS Watch App (Kotlin)                        │
│  • Unified Vertex AI Brain (gemini-3-flash-preview + Cloud TTS MP3)       │
│  • 60fps Geodesic-Fluid Core + Rotary Bezel 3-Slot Carousel Menu          │
│  • Triple Anti-Hallucination Gate + 45s Long-Sentence Adaptive VAD        │
│  • 18 Tools: PC Hub + Local Memos + Watch Controls + Contacts/Call +      │
│              RAM-Only WeChat/Call Notifications + Bluetooth OTA Updater   │
└───────────────┬───────────────────────────────────────────┬───────────────┘
                │ Thin JSON Bridge (Phone LAN / Wi-Fi)      │ TRANSPORT_BLUETOOTH (Phone Proxy)
                ▼                                           ▼
┌───────────────────────────────────────┐   ┌───────────────────────────────┐
│  PC Sidecar Bridge (Python 3.12)      │   │  Google Cloud Vertex AI       │
│  • ConversationService + agentapi Hub │   │  • Gemini Multimodal Audio    │
│  • 0 MB GPU VRAM (local audio optional│   │  • Function Calling + Search  │
│  • Token-Gated Provision & APK OTA    │   │  • Cloud TTS MP3 (No Crackle) │
└───────────────────────────────────────┘   └───────────────────────────────┘
```

---

## Key Features / 主要特性

- **Dual-Brain Seamless Routing（双脑无感切换）**:
  - **Home Brain（电脑总管）**: Query active Antigravity sessions, receive proactive completion alerts, hear spoken summaries, and dispatch follow-up voice instructions to any window via `ConversationService` & `agentapi`.
  - **Standalone Vertex Brain（独立云端大脑）**: Forces `TRANSPORT_BLUETOOTH` (`VertexNetworkRouter`) so Vertex AI / OAuth2 / Cloud TTS automatically ride your paired phone's VPN/proxy even if Watch Wi-Fi is connected to a local router—or with Watch Wi-Fi turned completely OFF to save battery.
- **Faster Bluetooth Voice Pipeline（蓝牙语音加速）**:
  - Background OAuth2 token pre-warming, 16kHz → 8kHz PCM WAV upload downsampling, and Cloud TTS `MP3` synthesis with 60fps reactive wave visualization.
- **Long-Sentence Friendly VAD（长句不断音）**:
  - `250ms` ambient noise floor calibration, `2.6s` pause tolerance, up to `45s` recording, live timer HUD, and manual tap-to-send protection.
- **Rotary Bezel Large-Font Menu（大字表圈旋转菜单）**:
  - Centered 3-slot focus card controlled via physical rotating bezel, swipe gestures, or touch zones.
- **Privacy-First Local Memos（纯本地备忘 · 仅语音显式同步）**:
  - Memos stay strictly in Watch private storage (`filesDir/watch_memos.json`) and never auto-sync on startup or reconnect; they only push to your chosen PC window when explicitly commanded by voice.
- **No-Wi-Fi Bluetooth OTA Self-Updater（免表端 Wi-Fi 自更新）**:
  - PC Sidecar serves `/api/apk/info` and `/api/apk/latest` over Bearer auth; the Watch installs updates directly via Android `PackageInstaller`.
- **24-Hour Offline Hourly Chimes（24 小时离线整点报时）**:
  - Built-in bundled MP3 chimes with quiet hours (`01:00–07:00` default) and Watch DND/Theater respect.

---

## Quick Start / 快速部署

### 1. PC Sidecar Setup (Python 3.12+)

```bash
# Copy example config and customize proxy/voice/vertex settings
cp config.example.json config.json

# Install dependencies in a virtual environment (example with uv)
uv venv --python 3.12 .venv
uv pip install --python .venv/Scripts/python.exe aiohttp faster-whisper edge-tts av psutil numpy
```

On first launch, `server/commander_server.py` automatically generates `config.local.json` (gitignored) with a random Bearer token. Add `"server_url": "http://<YOUR_PC_LAN_IP>:8792"` to `config.local.json` before building the Watch APK so the APK picks up your LAN address without hardcoding it in source files.

Run tests without starting the server:
```bash
.venv/Scripts/python.exe scripts/test_vertex_and_memos.py
```

Configure `sidecar.example.json` in your Antigravity sidecar directory (or run `python server/commander_server.py` directly) and allow TCP port `8792` in your local firewall if using Wi-Fi LAN.

### 2. Optional GCP Vertex AI Setup (Standalone Brain)

1. In Google Cloud Console, enable **Vertex AI API** (`aiplatform.googleapis.com`) and **Cloud Text-to-Speech API** (`texttospeech.googleapis.com`).
2. Create a minimal-privilege Service Account granting only:
   - `roles/aiplatform.user`
   - `roles/serviceusage.serviceUsageConsumer`
3. Export its JSON key to `vertex_sa.local.json` in the repository root (gitignored).
4. Once the Watch connects to your PC Commander, open the Watch long-press menu and tap **「拉取 / 同步 Vertex 凭证」** to transfer it securely into Watch private storage. You may remove `vertex_sa.local.json` from the PC afterward.

### 3. Build & Install Watch App (`watch-app/`)

1. Create `watch-app/signing/keystore.properties` (gitignored) pointing to your release keystore (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), or assemble a debug APK.
2. Build APK:
   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts/build_watch_apk.ps1
   ```
3. Install once via ADB (`-s <WATCH_SERIAL>`):
   ```bash
   adb -s <WATCH_SERIAL> install -r --user 0 releases/JarvisWatch-selfuse.apk
   # Optional: grant in-app self-update permission once for future Bluetooth OTA updates
   adb -s <WATCH_SERIAL> shell appops set com.selfuse.jarviswatch REQUEST_INSTALL_PACKAGES allow
   ```

---

## Security / 安全说明

See [SECURITY.md](SECURITY.md) for secret management, minimal GCP IAM roles, and on-device data isolation details. Never commit `config.json`, `config.local.json`, `vertex_sa.local.json`, `watch-app/signing/`, or built APKs.

## License

[MIT](LICENSE)
