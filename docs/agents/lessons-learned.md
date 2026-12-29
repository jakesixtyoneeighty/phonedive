# Lessons learned

## Debug checks are separate

A successful debug assembly and passing Android unit tests can still leave an Android 16 navigation error. The [CI job](../../.github/workflows/build-apk.yml) runs unit tests and assembles a release without running lint. Run `./gradlew lintDebug` from `android/` when changing [MainActivity](../../android/app/src/main/java/app/phonedive/MainActivity.kt) and verify the Back gesture closes settings before leaving the app.

## Keyboard and system bars

The keyboard clipped the microphone and status because the scrolling child measured against an unbounded height. [MojoHome](../../android/app/src/main/java/app/phonedive/MojoHome.kt) sizes the mark against the available viewport after measuring its caption. Accessibility overlays on the test emulator extended into the three-button navigation area. Compute the effective clearance in [OverlayPanels](../../android/app/src/main/java/app/phonedive/OverlayPanels.kt) and share the occupied height with home. Check both IME and navigation overlap at 100% and 150% font scale.

An editor retaining focus could reopen the keyboard behind the next sheet. [ModelSheet](../../android/app/src/main/java/app/phonedive/ModelSheet.kt) clears editor focus before showing a picker and leaves the draft in place. In a separate silent-input test, the microphone mark kept its pressed scale until the next level change. [MojoMicView](../../android/app/src/main/java/app/phonedive/MojoMicView.kt) redraws when its drawable state changes because it has no stateful background. Repeat the [home screen checks](../phone-control-checks.md#android-home-screen-regressions) when changing either component.

## Stop and replacement requests

Cancellation can unwind an old planner after a replacement has already begun. An unconditional cleanup could mark the new request idle or reopen the microphone. [TaskSlot](../../android/app/src/main/java/app/phonedive/TaskSlot.kt) assigns the new job before starting it. Invalidate the old owner before cancellation and check ownership again on delayed callbacks. [SessionRulesTest](../../android/app/src/test/java/app/phonedive/SessionRulesTest.kt) exercises synchronous replacement, Stop and typed sessions.

## First spoken frames

Starting the feature window empty suppressed predictions while the first 16 frames accumulated. [WakeStream](../../android/app/src/main/java/app/phonedive/WakeStream.kt) primes a new stream from local zeros and resets overlapping features after playback. Keep microphone samples out of this shared state. Use the [startup replay](../../android/wakeword/cold_start.py) and [stream tests](../../android/app/src/test/java/app/phonedive/WakeStreamTest.kt) after changing initialization.

## Command onset

In immediate-command trials, a wake event at the end of an 80 ms frame sometimes arrived after the first command word began. Starting command capture at that frame boundary clipped the word. [WakeStream](../../android/app/src/main/java/app/phonedive/WakeStream.kt) now checks a shorter real prefix with silence replacing its tail only after a real hit. Transfer audio after that verified cutoff exactly once. Never prepend unchecked history. [The handoff study](../../android/wakeword/handoff_results.json) measures this effect, including the cases with residual clipping. Repeat [the replay](../../android/wakeword/replay_android.py) and [timing tests](../../android/wakeword/test_handoff.py) when changing this boundary.

## Short push-to-talk holds

A short hold released before the first speech frame could leave Gemini waiting indefinitely. The hold flag was cleared before the speech loop saw the release. An empty final could also return a held request to an unlimited wait. Keep the request type and release state separate in [SpeechCapture](../../android/app/src/main/java/app/phonedive/SpeechCapture.kt). Release closes input, rejects a frame that spans key-up and prevents a retry from reopening the mic. Cover these cases in [SpeechCaptureTest](../../android/app/src/test/java/app/phonedive/SpeechCaptureTest.kt) and test a real down/up pair without depending on OS repeat events in [VolumePressTest](../../android/app/src/test/java/app/phonedive/VolumePressTest.kt).

## Cold typed requests

A cold typed command triggered a focus timeout on a heavily loaded emulator. The main-thread trace led from the send button through the planner to `Observation.describe`. [Agent](../../android/app/src/main/java/app/phonedive/Agent.kt) now reads accessibility nodes on an I/O worker and builds a prompt off main from [a request snapshot](../../android/app/src/main/java/app/phonedive/Prompt.kt). Preserve the original screen serial and cancel the early screen read with its owning task. [TurnSnapshotTest](../../android/app/src/test/java/app/phonedive/TurnSnapshotTest.kt) checks isolation, cancellation and screenshot cache identity. Retest a cold submission with a delayed response and use Stop while work is pending.

## Provider failures

A failed connection showed both the raw exception over Stop and the localized recovery card. The overlay and home were rendering the error independently. Use [SessionFault](../../android/app/src/main/java/app/phonedive/SessionFault.kt) for both, dismiss its temporary caption when home becomes visible and keep other captions below the measured header. An unchanged request typed on home can return to the editor after a failed connection if no action ran. Keep newer input and require Send again. [SessionFaultTest](../../android/app/src/test/java/app/phonedive/SessionFaultTest.kt) covers recovery labels and partial work.

## Android speech permissions

Android's speech service returned `ERROR_INSUFFICIENT_PERMISSIONS` when its own grant was absent on the emulator, even though Hey Mojo had microphone access. [Voice](../../android/app/src/main/java/app/phonedive/Voice.kt) checks the app grant before recommending app settings. If the grant is present, offer typing and avoid a duplicate overlay message while home shows the reason. [SpeechCaptureTest](../../android/app/src/test/java/app/phonedive/SpeechCaptureTest.kt) covers both grants.

## Type Only without microphone permission

On API 36 a typed calculation completed, then Android raised `ForegroundServiceDidNotStartInTimeException`. With no microphone permission or active screen-sharing grant, [VoiceService](../../android/app/src/main/java/app/phonedive/VoiceService.kt) had no type it could promote. Calling `stopSelf()` after requesting promotion still crashed the app. Check the two grants in [AgentService](../../android/app/src/main/java/app/phonedive/AgentService.kt) before requesting the service. [SessionRulesTest](../../android/app/src/test/java/app/phonedive/SessionRulesTest.kt) covers all four combinations. Verify Type Only with the grant denied and the answer panel left open for at least 15 seconds. See [Android foreground service troubleshooting](https://developer.android.com/develop/background-work/services/fgs/troubleshooting).

An immediate Stop could cause the same failure even with permission. Android had a pending foreground start while the service was being torn down. The bound controls now request a cancellable service start and [VoiceService](../../android/app/src/main/java/app/phonedive/VoiceService.kt) promotes immediately only for the owning session. Clear readiness before stopping the service. Repeat rapid start and Stop followed by normal offline arming and notification Stop. Check both the recording operation and the process lifetime.
