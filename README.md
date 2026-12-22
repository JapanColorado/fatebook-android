# Fatebook for Android

An unofficial Android client for [Fatebook](https://fatebook.io), the prediction-tracking platform. Built to make daily prediction logging frictionless on mobile.

<table>
  <tr>
    <td><img src="docs/screenshots/default-screen.png" width="200" alt="Question feed" /></td>
    <td><img src="docs/screenshots/prediction-card.png" width="200" alt="Question detail sheet" /></td>
    <td><img src="docs/screenshots/new-prediction.png" width="200" alt="Create prediction" /></td>
    <td><img src="docs/screenshots/stats.png" width="200" alt="Analytics" /></td>
  </tr>
</table>

## Features

- **Question feed** — Open / Due / Soon / Resolved filters, tag filter, search (titles, notes, tags, options and comments), sort, pull-to-refresh and infinite scroll. Swipe a due row to resolve or snooze it, with undo
- **Quick create** — title, resolve-by date with one-tap presets, a probability ruler with quick-set values and ±1-bit keys, tags and reusable templates. Also reachable from the share sheet, launcher shortcuts and the home-screen widget
- **Question detail sheet** — forecast history, comments, edit, delete, share, open in browser and Private / Unlisted / Public visibility
- **Resolve and update** — YES / NO / Ambiguous for binary questions; per-option forecasts and resolution for multiple-choice questions (created on the website)
- **Analytics** — Brier score computed the same way as fatebook.io, calibration chart, score over time, Brier by tag, streak and an 11-week activity heatmap
- **Notifications** — a daily reminder (skipped if you already predicted that day), ready-to-resolve alerts with YES / NO / +1 week actions, and a resolving-soon digest, each with its own toggle
- **Home-screen widget** — ready-to-resolve count and quick create
- **Offline-first** — the cache shows questions at once, and every change is applied locally and queued until there is a connection
- **Light and dark themes** following the system setting

<table>
  <tr>
    <td><img src="docs/screenshots/resolved.png" width="200" alt="Resolved questions" /></td>
    <td><img src="docs/screenshots/resolved-prediction-card.png" width="200" alt="Resolved question detail" /></td>
    <td><img src="docs/screenshots/settings.png" width="200" alt="Settings" /></td>
  </tr>
</table>

## Install

1. Add `https://github.com/JapanColorado/fatebook-android` in [Obtainium](https://github.com/ImranR98/Obtainium) to install it and get updates automatically (every push to `main` that passes CI publishes a signed release), or download the APK from [GitHub Releases](https://github.com/JapanColorado/fatebook-android/releases/latest) and open it on your device
2. Get your API key at [fatebook.io/api-setup](https://fatebook.io/api-setup)
3. Open the app and paste the key when onboarding asks for it

## Building

### Prerequisites

- [pixi](https://pixi.sh) package manager
- Android SDK at `~/.android/sdk`
- Android phone with USB debugging enabled

### Build & Install

```bash
pixi install           # Install JDK + Gradle via pixi
pixi run build         # Build release APK (signed if keystore.properties exists, else debug-signed)
pixi run install       # Build + install release APK on the connected device
pixi run run           # Install + launch
pixi run build-debug / install-debug / run-debug   # Debug variants (dev.russell.fatebook.debug)
pixi run logs          # Logcat for the running app
```

> Do not run `./gradlew` directly — the system only has a JRE. pixi provides the full JDK.

### Testing

```bash
pixi run test                   # JVM unit tests
pixi run test-all               # Unit tests + screenshot verify
pixi run test-screenshot-record # Regenerate Paparazzi golden images
pixi run test-screenshot-verify # Verify against golden images
pixi run lint                   # Lint checks
pixi run check                  # Lint + unit + screenshot tests (what CI runs)
```

Unit tests use JUnit + MockK + Turbine + Truth. Screenshot tests use [Paparazzi](https://github.com/cashapp/paparazzi) to render Compose UI on JVM — no emulator needed.

## Tech Stack

Kotlin, Jetpack Compose, Hilt, Retrofit + Moshi, Room, WorkManager, DataStore, EncryptedSharedPreferences

## Elsewhere

- Announced on the EA Forum and LessWrong: [New (Unofficial) Fatebook Android App](https://forum.effectivealtruism.org/posts/8t363y2uXe4sEXacM/new-unofficial-fatebook-android-app).
- The app's icon is in the [Arcticons](https://github.com/Arcticons-Team/Arcticons) icon pack ([PR #3379](https://github.com/Arcticons-Team/Arcticons/pull/3379)).

## How this was built

Built with [Claude Code](https://claude.com/claude-code), and most commits say so. I decide what to make, write the specification, review the changes and use the result every day.

## License

[MIT](LICENSE). A personal project, not affiliated with Fatebook/Sage.
