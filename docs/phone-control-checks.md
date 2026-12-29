# Phone Control Checks and Benchmarks

Practical verification checklist for Hey Mojo on Android and PhoneDive on iPhone. Use this guide before inviting testers or comparing builds.

## 1. Automated offline checks

Run the relevant platform checks from the repository root before device testing.

```bash
# iOS logic, protocol replay, foreground gate, scroll guard and redacted report checks
(cd ios && swift test)

# Android debug build, tests and lint
(cd android && ./gradlew assembleDebug testDebugUnitTest lintDebug)

# Benchmark log parser checks (ignores raw/unrecognized text and failed samples)
python3 -B -m unittest discover -s tools -p 'test_benchmark.py'
```

These cover:

- Stationary holds (`computer.drag` + `computer.release` and direct `computer.hold`) mapping to bounded long presses (`0.9–5.0 s`) instead of taps, and rejecting stale releases (> 6 s) or incomplete holds after reset.
- Pointer-anchored scrolling (including keyboard-aware chat scrolling, horizontal carousels, pixel deltas > 40, and pointer expiry after 2 s).
- Fast centered vertical swipe extension vs preserved short, diagonal, slow and bottom-edge drags.
- `StableForeground` (280 ms continuous non-PhoneDive foreground verification) and `ScrollSequence` (chaining same-direction scrolls only).
- Android `ShareRequest` single-use, provider-bound MediaProjection authorization (cancellation, missing grant, duplicate callbacks).
- Redacted iOS diagnostics reports (verified against synthetic `SECRET` tokens).

## 2. Local tap verification (no AI account required)

Verify touch delivery locally before signing into any AI provider.

### Android

1. Open the local Hey Mojo debug build on a test device. Check the package and signing certificate before updating an existing installation.
2. Complete **Turn on phone control** under **Accessibility → Hey Mojo Controls**. Confirm the app advances when Accessibility connects.
3. Open **Settings → Routines, Notes & Options → Test tap control** outside an active session. Keep the full target visible and tap **Test one tap** without touching the target manually.
4. Confirm **Tap verified** appears. Under **Help & diagnostics → Preview support details**, verify that the controls and test indicators are true and that `PD_METRIC test_tap_ms=<ms> ok=1` appears.
5. Use **Run local speed & tap benchmark** in the same settings section for gesture, scrolling and typing checks. See the [offline checks and Pixel protocol](../android/wakeword/README.md) for the wake phrase.

#### Android home screen regressions

- At 100% and 150% text size, type a draft, open the provider sheet, dismiss it and then open the microphone modes. The keyboard should stay hidden across both sheets. Return to the composer, check the exact draft and confirm nothing ran. Press Send once to submit a harmless test command.
- With a recognizer that reports input levels, tap the mic in silence, apply a steady sound and return to silence. Check that the red ring expands and returns to its original size after decay. A silent start should never retain the pressed scale. Repeat with system animations off. Both the ring and the working indicator should hold still, with text and Stop still present.
- On an isolated emulator, test a speech service without its own microphone grant while Hey Mojo has permission. Expect one explanation and a typing action. With the service restored, press Stop over another app and verify the recording operation ends.

### iPhone (iOS 27+)

1. Install from your internal TestFlight invitation (or local Xcode build).
2. Join trusted Wi-Fi, keep the iPhone unlocked and open **Check my iPhone**.
3. Follow **Pair this iPhone** and verify the header moves from **Set up** → **Paired** → **Live** only when controls are actually connected (never **Ready** while disconnected).
4. Keep the target fully visible in the pairing sheet and run **Test one tap**. Verify both HID dispatch acceptance and an actual target touch inside the active attempt window. Confirm touching the target manually after a failed dispatch cannot pass the check.
5. Tap **Run local speed check** (or launch with `-selfcheck speed`) to measure local taps, 8-tap bursts, scroll distance/drift, typing, and frame-renderer timings with zero network calls.

## 3. First-use, consent and safety checks

Test each case on a physical phone in both English and Arabic:

| Check | Expected result |
|---|---|
| **Android share cancel** | Start Skydive (or fast screen capture), tap **Cancel** on the Android screen-sharing dialog. Confirm toast *"Sharing cancelled. No session started."* and zero active session, microphone or accessibility screenshots. |
| **Android optional screenshot consent** | In Settings → Optional permissions, **Use occasional screenshots** defaults to Off. Enabling it shows an explicit disclosure dialog; disabling it immediately stops an active Skydive session. |
| **Type Only mode (iOS & Android)** | Select **Type instead of speaking** during setup. Confirm microphone permission is never requested and a typed Skydive or planner request runs without mic access. Lock the iPhone during a Type Only Skydive session and confirm capture ends immediately. |
| **Volume Down (Android)** | Enable push-to-talk during a session. Check that a tap changes volume, a hold starts listening, and key-up ends the hold even without speech. Repeat after muting Hands-Free and verify that mute is restored. In Type Only the same hold must not open audio. Double-tap during approval and while armed to check cancellation and microphone release. |
| **Assistant choice & privacy copy** | Confirm **ChatGPT for individual requests** and **Live screen and voice with Skydive** are clearly separated (no "WebRTC" jargon on setup), backup failover defaults to **Off** for new installs, and privacy disclosure names who receives screen/notifications/audio. |
| **Guided Calculator practice** | Run **Open Calculator and press 8 × 7 then equals** (Arabic: **افتح الآلة الحاسبة واضغط ٨ × ٧ ثم يساوي**), verify **56** on screen, run **Now add 4** (**الآن أضف ٤**), verify **60**, then return and tap **Stop**. |
| **Confirmations never auto-proceed** | Trigger a payment/send/delete/sensitive confirmation and stay silent until timeout. Confirm the action is **declined**, never auto-approved. |
| **In-place iPhone shortcut start** | From another app (e.g. Calculator or Notes), trigger the Control Center / Action Button shortcut. Confirm ScreenCaptureKit picker opens in place, cancelling tears down pending state without touching an existing VPN, and approving stays in the current app instead of forcing Home. |

## 4. Measuring latency with `tools/benchmark.py`

Both clients emit structured, content-free timing lines:

- `PD_METRIC test_tap_ms=<ms> ok=<0|1>` — local self-test tap round-trip.
- `PD_METRIC channel_ms=<ms>` — Skydive start to open data channel.
- `PD_METRIC first_frame_ms=<ms>` — Skydive start to first sent screen frame.
- `PD_METRIC dispatch_ms=<ms> ok=<0|1>` — native gesture dispatch latency.
- `PD_METRIC scroll_wait_ms=<ms>` — post-scroll settle wait (chained vs unchained).

Summarize captured device logs (or copied Android support details) without retaining any other log text:

```bash
# Android logcat capture
adb logcat -d -s PhoneDive:I | python3 tools/benchmark.py

# Or from a saved log file (iOS Console / Xcode / adb logcat)
python3 tools/benchmark.py session.log
```

### Benchmark discipline

- Compare builds on the **same physical phone, OS version, provider, account tier, language, network and entry point**.
- Alternate builds (`A, B, A, B`), separate cold and warm starts, and collect at least **30 paired trials** per priority task before drawing speed conclusions.
- Keep Android hardware MediaProjection runs separate from screenshot-fallback runs, and never pool ChatGPT planner, Skydive, Gemini Live and OpenRouter runs.
- Report median, p95, failure counts (`failed`), wrong-tap rate and provider cost per completed task together. A faster scroll or startup change that increases wrong taps stays experimental.

## 5. Clean-phone TestFlight beta checklist (iOS)

Before opening an internal or external TestFlight group beyond the developer's own phone:

1. Build an internal-only IPA with a fresh build number:
   ```bash
   BUILD_NUMBER=3 tools/ios-beta.sh
   ```
   Confirm the script verifies empty developer seed keys in `Info.plist` before exporting `ios/DerivedData/Internal/export/PhoneDive.ipa`.
2. Validate on a **clean physical iPhone (iOS 27+)** that has not been paired with Xcode on that session:
   - TestFlight install, tunnel VPN permission prompt, Developer Mode guidance (document whether a Mac/Xcode connection was needed to reveal Developer Mode on that device), DDI download approval, local tap test, Type Only Skydive, voice Skydive, Dynamic Island / Live Activity, and Control Center in-place start.
   - Verify Large Text, VoiceOver, Arabic RTL layout and compact screen widths have no clipped buttons or recovery links.
