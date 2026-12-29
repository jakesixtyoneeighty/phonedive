# Contributing to this fork

This worktree contains the Hey Mojo Android app, the upstream PhoneDive iOS app and an optional local Claude bridge. Keep changes on the requested platform. Follow the applicable user instructions and check the working tree before and after edits.

- [Architecture](docs/agents/architecture.md) traces activation, audio, authorization and storage.
- [Code style](docs/agents/code-style.md) covers Android Views, localization and tests.
- [Lessons learned](docs/agents/lessons-learned.md) records pitfalls with verification and the mic lifecycle.

## Local checks

Use JDK 21 and the Android SDK named by `ANDROID_HOME` or an ignored `android/local.properties`. The Gradle wrapper builds the single Kotlin app for ARM. From `android/`, run `./gradlew assembleDebug`, `./gradlew testDebugUnitTest` and `./gradlew lintDebug`. From the repository root, run `python3 -B -m unittest discover -s tools -p 'test_benchmark.py'` for the log parser. See [phone control checks](docs/phone-control-checks.md) for device scenarios and [notices](NOTICE.md) for provenance.

Preserve `app.phonedive`, preference names, Keystore aliases, exported component identities and wire identifiers. Check both English and Arabic. Use a disposable ARM emulator or an explicitly authorized test phone. Check package and signer before installing over existing data. Never clear user data to work around a mismatch. Debug builds can embed [local secrets](android/local.properties.example). Keep keys, personal audio, screen captures and logs out of source control. Document the source and license of synthetic test fixtures in the [detector guide](android/wakeword/README.md). The [Android CI workflow](.github/workflows/build-apk.yml) also has release and publishing steps. Local debug work does not authorize those actions.
