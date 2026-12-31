<img src="docs/assets/logo.svg" width="88" alt="DayTrace logo">

# DayTrace · 拾光日记

[简体中文](README.zh-CN.md) · 拾起时光，记录日常。

A quiet offline Android journal. Tap the center plus, type a line or choose photos, then save. Pick an earlier date to write about that day. No required title, account, ads, subscriptions or tracking.

**Development candidate · Android 0.1.2 (3).** There is no stable APK yet. [Releases](https://github.com/cs9527h/DayTrace/releases) · [Installation](docs/INSTALL.md) · [Known limitations](docs/KNOWN_ISSUES.md). Use synthetic data to try this build and keep an independent backup. See [release gates](docs/PROJECT_STATUS.md) and [signature verification](docs/RELEASING.md).

[Candidate checksum](docs/PROJECT_STATUS.md) · [What changed on screen](docs/UI_CHECKS.md)

## A day in the journal

An earlier signed candidate running on an Android 8.0 x86_64 emulator shows the calendar, quick entry with the system keyboard, timeline and full-screen photo. Entries and artwork are synthetic. The side bars come from the display override.

<p>
<img width="24%" src="docs/screens/api26/ux-month.png" alt="Calendar">
<img width="24%" src="docs/screens/api26/ux-ime.png" alt="Editor with system keyboard">
<img width="24%" src="docs/screens/api26/ux-timeline.png" alt="Same-day notes on the timeline">
<img width="24%" src="docs/screens/api26/ux-photo.png" alt="Full-screen photo">
</p>

These additional windows come from the Compose app running under Robolectric SDK 34 with native graphics and generated entries. [UI checks](docs/UI_CHECKS.md)

<p>
<img width="24%" src="docs/screens/jvm/calendar.png" alt="Calendar">
<img width="24%" src="docs/screens/jvm/timeline.png" alt="Timeline">
<img width="24%" src="docs/screens/jvm/settings.png" alt="Settings">
<img width="24%" src="docs/screens/jvm/night.png" alt="Dark mode with larger text">
</p>

- Browse by day, month or timeline. Search text, filter tags and dates, revisit photos, mark favorites and restore entries from trash.
- Save drafts locally, undo edits and add photos from the system picker or camera. Keep original bytes or choose lossy compression for new imports.
- Choose Simplified Chinese, Traditional Chinese or English. Adjust type size, switch themes and optionally enable a PIN or password and strong biometrics.
- Make a [complete ZIP backup](docs/BACKUP_RESTORE.md), preview merges or schedule folder backups. Export [JSON, Markdown, HTML and CSV](docs/DATA_FORMAT.md) for reading and portability.

Your data stays under your control. The app has no internet permission. A screen lock limits access to the UI. The database, media and ZIP archives have no application-level encryption. Verify a backup before uninstalling. Read [privacy](PRIVACY.md) and [security](SECURITY.md). Open the GitHub Releases page manually from Settings to check for updates. You can also batch rename, merge and remove tags in Settings. Cloud sync, automatic update checks and verified third-party imports remain on the [roadmap](ROADMAP.md).

## Build

Android 8.0+ (API 26), target 36, arm64-v8a and x86_64. Set ANDROID_HOME with SDK 36 and Build Tools 36.0.0 installed. Use JDK 17.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease
```

Debug installs separately as io.daytrace.app.debug. Release builds default to unsigned. Run `./gradlew :app:connectedDebugAndroidTest` on an empty disposable device. See [tests](docs/TEST_REPORT.md), [performance](docs/PERFORMANCE.md), [architecture](docs/ARCHITECTURE.md) and [contributing](CONTRIBUTING.md).

[Apache-2.0](LICENSE) · [Notices](NOTICE) · [Changelog](CHANGELOG.md)

[Asset register](docs/ASSET_REGISTER.md) · [GitHub Actions](https://github.com/cs9527h/DayTrace/actions/workflows/checks.yml)
