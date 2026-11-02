# Contributing to DockOS

Thanks for helping. The most useful contribution right now is a **device report**: run
*Settings → Diagnostics* on your phone while docked, tap *Copy report*, and paste it into a
[Device report issue](https://github.com/Beeaann/DockOS/issues/new?template=device_report.yml).

## Development

- Kotlin + Jetpack Compose, single `app` module. JDK 17, Android SDK 34.
- Before opening a PR, run `./gradlew lintDebug testDebugUnitTest assembleDebug`. CI runs the same.
- Keep pure logic (like `DisplayProfiles`) free of Android types so it can be unit-tested on the JVM.

## Ground rules

- **Performance first.** DockOS is a gateway to games. No polling, no work while a game is in
  the foreground, and bounded caches. See the budgets in [docs/DESIGN.md](docs/DESIGN.md#performance-budgets).
- **Undo everything.** Any system change (resolution, panel power, home app) must be saved
  before it is made and restored on undock or exit, including after a crash.
- **Controller first.** Every console screen must be fully usable with a gamepad.
- **No copyrighted content.** Never bundle or download games, ROMs or BIOS files.

## Commits and PRs

- Small, focused PRs with a clear description of what changed and how you tested it, including the device and Android version.
- Reference the issue the PR addresses.
