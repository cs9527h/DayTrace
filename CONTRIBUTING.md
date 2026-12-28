# Contributing

Start with AGENTS.md and docs/PROJECT_STATUS.md. Use JDK 17, SDK 36 and the checked-in Gradle wrapper. Work on a topic branch. Reproduce a problem with synthetic data before fixing it. Keep the three primary actions reachable with one hand.

Run JVM tests, lint and both APK builds. Run connected tests on fresh API 26 and API 36 devices, including a real arm64 device before publication. Include a reversible migration plan, previous-schema fixture and regression test with any schema change. Include anonymized screenshots of the running application for UI changes. Compare with docs/REFERENCE_ANALYSIS.md without uploading any reference material.

Never include personal journals, unredacted logs, credentials or generated signing keys. Document new dependencies, licenses, permissions, failure behavior and privacy impact. Contributions are distributed under Apache-2.0.
