# Hey Mojo for Android

Mojo by sixtyoneeighty. This Android fork of [PhoneDive by tamtom](https://github.com/tamtom/phonedive) lets you ask for help by voice or text and watch the assistant work on your phone. The [iPhone app](ios/README.md) retains its original name and workflow.

- **Start a request.** Tap the microphone, type in the editable composer, or choose an example and edit it before sending. Tap the provider name to switch providers or models.
- **Wake by voice.** Choose **Hey Mojo** in the microphone menu and tap to arm it for this session. When **Say “Hey Mojo”** appears, say the phrase and wait for **Listening** before the command. This pause protects the beginning of the first word. Detection stays on the phone. The command that follows may use network speech recognition or your selected provider. See the [model, evaluation and Pixel checks](android/wakeword/README.md).
- **Stay in control.** The ring reacts to input level while listening. A moving segment and a text label show work in progress. Review the action and target, then confirm or cancel. With approvals enabled, silence cancels a prompt. Gemini Live and Skydive require a button press to approve. Detection depends on what the provider and the phone can see. Stop before opening private data.
- **Stop anywhere.** Use Stop on home, the floating control over another app or the session notification. Use Type Only to skip microphone setup. With Volume Down push-to-talk enabled, hold it to speak during an active voice session. Double-tap to stop a task or disarm wake mode.
- **Use your language.** Choose English or Arabic for the interface and choose speech languages separately.

Your provider may charge for access. [Test phone controls](docs/phone-control-checks.md) and review the [notices](NOTICE.md) before using the models. The [original demo](docs/assets/demo-android.gif) and [earlier screen examples](docs/assets/screenshots.webp) show upstream PhoneDive.

---

## Supported AI Providers

| Provider | Mode | Highlights | Auth |
|---|---|---|---|
| **Skydive** | Live screen, voice or typed requests | Experimental OpenAI integration, separate from the ChatGPT planner | Eligible account with Skydive access |
| **Gemini Live** | Full-duplex voice + vision | Real-time `BidiGenerateContent` WebSocket, live screen frames, silent-action mode, session resumption | Free / paid Gemini API key |
| **OpenAI Realtime** | Full-duplex voice + vision | `gpt-realtime` WebSocket GA protocol, Whisper transcription locked to your language, live tool calls | OpenAI API key |
| **OpenRouter** | Streaming multimodal turns | Searchable live model picker (100+ vision models, pricing tags, latency-sorted routing, backup model failover) | OpenRouter API key |
| **ChatGPT** | Streaming multimodal turns | Official OpenAI SIWC PKCE OAuth (`Responses API`) with live model & reasoning pickers | Your ChatGPT subscription |
| **DeepSeek** | Fast streaming turns | Line-by-line execution with prompt-cache-friendly layout & adaptive thinking | DeepSeek API key |
| **Gemini Flash** | Streaming multimodal turns | Fast vision + OCR planning with adaptive thinking | Gemini API key |
| **Claude Code** | Local streaming bridge | Runs your local `claude` CLI over `127.0.0.1:8765` (Termux or USB `adb reverse`) | Your Claude Pro/Max login |

---

## Android vs iOS Engine

| Capability | Android (`android/`) | iOS (`ios/`) |
|---|---|---|
| **Screen Vision** | Accessibility tree + API 34+ screenshots + Set-of-Marks (`#N`) + split-screen awareness | On-device screen capture + Apple Vision OCR + Set-of-Marks (`#N`) |
| **Touch & Typing** | `AccessibilityService` + `AccessibilityInputConnection` | Embedded loopback `NEPacketTunnelProvider` + Rust `idevice` HID & Unicode paste |
| **Voice & Echo Defense** | Optional Android 13+ audio pipe, echo filtering, Silero VAD and offline “Hey Mojo” | Full-duplex Live AEC/NS + Apple `SFSpeechRecognizer` + Gemini STT |
| **App Launching** | PackageManager & Android Intents + split-screen launch + cross-script matching | Direct `AppService` launch + `InstProxyShim` full installed-app discovery |
| **Triggers & Overlay** | Floating microphone and Stop, Volume Down, Quick Settings tile, widget, default assistant | Dynamic Island & Lock Screen Live Activity, Control Center widget, Action Button & Siri `AppIntents` |

---

## Quick Start

### Android 11 or later on ARM

Build the debug APK with the checked-in Gradle wrapper, JDK 21 and Android SDK 37. Set `ANDROID_HOME` or supply the SDK path in `android/local.properties`. Keep developer keys out of any debug build you share.

```bash
cd android
./gradlew assembleDebug testDebugUnitTest lintDebug
```

The file is `android/app/build/outputs/apk/debug/app-debug.apk` from the repository root. This fork keeps `app.phonedive` and the original storage keys. Only update an existing installation with a matching signer. A different signer requires a separate test device or emulator to avoid losing data. Upstream PhoneDive downloads and updates are separate from this build.

Open Hey Mojo, enable **Hey Mojo Controls** in Accessibility, choose a provider and select your microphone preference. A provider can require sign-in, an API key or a local bridge. Review any screen-sharing prompt before continuing. You can change providers, microphone mode, permissions and shortcuts later in Settings.

#### Finding Hey Mojo Controls

| Phone brand | Location in **Settings → Accessibility** |
|---|---|
| **Samsung** | **Installed apps** |
| **Xiaomi, Redmi, POCO** | **Downloaded apps** |
| **OnePlus, Oppo, Realme** | **Downloaded apps** or **Installed services** |
| **Pixel, Motorola, Nothing** | **Downloaded apps** |
| **Vivo, iQOO** | **Installed services** |

> **Switch greyed out or "Restricted setting" (Android 13+)?**
> 1. Open **Settings → Apps → Hey Mojo**.
> 2. Tap the **⋮** menu (top right) → **Allow restricted settings** and confirm with your PIN/fingerprint.
> 3. Return to **Accessibility** and turn **Hey Mojo Controls** on.

### iPhone (iOS 27+)

Install PhoneDive from the [public TestFlight beta](https://testflight.apple.com/join/A5Wsd5dq). It needs iOS 27 or later. Pair on a trusted Wi-Fi network and check the target before connecting an assistant. The local VPN can interrupt another VPN. Review the Developer Mode and download prompts.

#### Build from source with Xcode 27

```bash
# 1. Configure your personal Bundle ID and Apple Developer Team ID (gitignored)
cp ios/Config/Local.xcconfig.example ios/Config/Local.xcconfig

# 2. Bootstrap & build native Rust runtime, generate Xcode project, and install to connected iPhone
bash tools/ios-build.sh
```

1. On your iPhone, enable **Settings → Privacy & Security → Developer Mode**.
2. Open **PhoneDive → Pair** once (starts the local loopback tunnel and pairs on-device). After first-time pairing, unplug your Mac — PhoneDive runs standalone on your iPhone.

See [ios/README.md](ios/README.md) for detailed iOS build options and [docs/termux.md](docs/termux.md) for running the Claude bridge on-device.

---

## Security & Privacy

- **Encrypted Local Secrets:** API keys and OAuth tokens are stored strictly on-device in **Android Keystore (AES-GCM)** and **iOS Keychain**. Local config files (`android/local.properties`, `ios/Config/Local.xcconfig`) are gitignored and never checked in.
- **Screen sharing.** AI services may receive visible notifications, screen content, requests and shared audio. Review the selected assistant, bridge and optional backups before starting. End the session before opening private content.
- **Wake audio.** The on-device detector keeps its rolling history local. After a hit, the app can include up to 160 ms of audio after an independently verified wake boundary so the recognizer gets the first command word. This can include part of the last syllable of “Mojo.” A live session may share screen content even when its microphone is off. Hands-Free is a separate, continuous listening choice.
- **Local-Only Bridge:** `bridge/claude-bridge.mjs` binds exclusively to `127.0.0.1`, disables Claude CLI tools/MCP, and strips API billing environment variables.

---

## Repository Structure

```text
phonedive/
├── .github/   # GitHub Actions CI & signed APK Release workflow
├── android/   # Kotlin Android app (AccessibilityService, AEC, Split-Screen, Vision/SoM, 8 AI options)
├── ios/       # Swift 6 iOS app, Live Activity widget, loopback tunnel & Rust idevice FFI
├── bridge/    # Optional localhost bridge for your own Claude Code CLI login
├── docs/      # Parity matrix, Termux guide & brand assets
└── tools/     # Android (dev.sh) and iOS (ios-build.sh, iphone.sh) developer CLI scripts
```

See [NOTICE.md](NOTICE.md) for attributions and bundled open-source models.
