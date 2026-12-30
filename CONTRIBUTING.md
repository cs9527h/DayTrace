# Contributing / 贡献指南

Thank you for helping improve DayTrace. Chinese and English contributions are welcome. 欢迎使用中文或英文参与。

## Before making changes / 开发前

- Read [AGENTS.md](AGENTS.md), [project status](docs/PROJECT_STATUS.md) and [roadmap](ROADMAP.md).
- Search [existing issues](https://github.com/cs9527h/DayTrace/issues) before reporting a bug or suggesting a feature.
- For large UX, storage or dependency changes, discuss the scope in an issue first. Keep focused PRs on topic branches based on public `main`.
- Preserve the app's lightweight, offline-first experience: open, add, write, save. Avoid accounts, ads, tracking and unnecessary permissions.

## Development / 开发

Use JDK 17, Android SDK 36, Build Tools 36.0.0 and the checked-in Gradle wrapper.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
```

Use `gradlew.bat` on Windows. Run `./gradlew :app:connectedDebugAndroidTest` on a fresh disposable test device, never on your only copy of personal journals. Test relevant changes on API 26 and API 36; a real arm64 device remains necessary before publication. See [test report](docs/TEST_REPORT.md) and [architecture](docs/ARCHITECTURE.md).

## Pull requests / 提交规范

1. Fork or create a topic branch from public `main`. Do not force-push shared history.
2. Keep changes small and explain the user-facing benefit.
3. Include regression tests and actual screenshots or recordings for UI changes. Label the exact commit, device and limitations; never present mockups as running evidence.
4. Storage changes require compatible backups, migration/restore fixtures, rollback behavior and preservation of existing entries and photos.
5. Document new dependencies, permissions, license obligations and privacy impact. Do not add unreviewed third-party artwork or reference-product material.
6. Open a PR with test results and outstanding limitations. Release signing and publication are restricted to the project owner and existing release gates.

## Privacy & security / 隐私与安全

Use only synthetic journals, photos and backup fixtures in public issues, tests and screenshots. Never submit credentials, signing material, private reference captures or unredacted logs. Report vulnerabilities through [SECURITY.md](SECURITY.md), not public issues.

## License / 协议

Contributions are distributed under [Apache-2.0](LICENSE). Submit only material you have the right to contribute; identify third-party licenses and update [NOTICE](NOTICE) and [asset register](docs/ASSET_REGISTER.md) where applicable.
