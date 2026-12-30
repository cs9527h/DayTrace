<div align="center">
  <img src="docs/assets/logo.svg" width="96" alt="DayTrace logo">

  <h1>DayTrace · 拾光日记</h1>
  <p>A little space for everyday memories.</p>
  <p>拾起时光，记录日常。</p>

  <p><a href="README.zh-CN.md">简体中文</a> · <a href="https://github.com/cs9527h/DayTrace/releases">Releases</a> · <a href="https://github.com/cs9527h/DayTrace/issues">Feedback</a></p>

  <p><a href="https://github.com/cs9527h/DayTrace/actions/workflows/checks.yml"><img src="https://github.com/cs9527h/DayTrace/actions/workflows/checks.yml/badge.svg?branch=main" alt="Android verification"></a> · Android 8.0+ · Apache-2.0</p>
</div>

DayTrace is a lightweight, offline Android journal. Open the calendar, tap the plus button, write a few words or attach a photo, and save. No required title, account, subscription, ads or tracking.

## Get DayTrace

**Development preview — no public stable APK yet.** Android version 0.1.0 (1), candidate identifier v0.1.0-rc.1. The source is public; a public signed release is pending device and release verification. Follow the [official Releases page](https://github.com/cs9527h/DayTrace/releases) for published assets. Do not install unsigned CI artifacts as updates.

[Installation & device checks](docs/INSTALL.md) · [Candidate status](docs/PROJECT_STATUS.md) · [Known limitations](docs/KNOWN_ISSUES.md)

## A day in the journal

<p align="center">
  <img width="23%" src="docs/screens/api26/ux-month.png" alt="Monthly calendar">
  <img width="23%" src="docs/screens/api26/ux-ime.png" alt="Quick entry above the keyboard">
  <img width="23%" src="docs/screens/api26/ux-timeline.png" alt="Journal timeline">
  <img width="23%" src="docs/screens/api26/ux-photo.png" alt="Full-screen photo">
</p>

*Actual Android 8 emulator screenshots of the earlier signed candidate (35e3e79), with synthetic entries. They do not depict the latest visual redesign. See [visual verification](docs/UI_CHECKS.md) and the [redesign draft](https://github.com/cs9527h/DayTrace/pull/11).*

## Features

- **Write freely:** quick entries, backdated notes, drafts, undo/redo, camera and photo picker; optional mood, weather and tags.
- **Revisit memories:** calendar, daily view, timeline, full-screen photos, search, favorites and trash.
- **Make it yours:** light/dark themes, adjustable type, Simplified Chinese, Traditional Chinese and English.
- **Keep your records:** [ZIP backup and restore](docs/BACKUP_RESTORE.md), scheduled folder backups, [JSON / Markdown / HTML / CSV exports](docs/DATA_FORMAT.md).
- **Offline by design:** no INTERNET permission; optional screen lock with device-supported strong biometrics.

The app lock protects access to the interface, not the underlying files. Diaries, photos and ordinary ZIP backups have no additional application-level encryption. Keep a verified independent backup. Third-party keyboards, cameras and document providers have their own privacy practices. Cloud sync and verified third-party imports are not implemented.

[Privacy](PRIVACY.md) · [Security](SECURITY.md) · [Roadmap](ROADMAP.md)

## Build from source

JDK 17 · Android SDK 36 · Build Tools 36.0.0 · min API 26 · arm64-v8a and x86_64. Set ANDROID_HOME and use the checked-in Gradle wrapper.

```sh
git clone https://github.com/cs9527h/DayTrace.git
cd DayTrace
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows use `gradlew.bat`. Debug installs separately as `io.daytrace.app.debug`. Release builds default to unsigned; use `./gradlew :app:assembleRelease` for local build verification. Run `./gradlew :app:connectedDebugAndroidTest` only on a disposable test device.

## Contribute

Ideas, reproducible bug reports and focused pull requests are welcome. Please use fictional journal entries and redact device logs before sharing anything publicly.

[Report a bug or suggest a feature](https://github.com/cs9527h/DayTrace/issues/new/choose) · [Contribution guide](CONTRIBUTING.md) · [Architecture](docs/ARCHITECTURE.md) · [Test report](docs/TEST_REPORT.md) · [Performance](docs/PERFORMANCE.md)

## License

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for third-party notices, [asset register](docs/ASSET_REGISTER.md) for artwork provenance, and [changelog](CHANGELOG.md) for project history. The license does not grant rights to unrelated third-party assets or trademarks.
