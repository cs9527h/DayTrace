# Security

This is a pre-release build. Do not rely on it as the sole copy of a journal. See [privacy](PRIVACY.md), [format limits](docs/DATA_FORMAT.md), [restore behavior](docs/BACKUP_RESTORE.md) and [release controls](docs/RELEASING.md).

## Threat model

Android application isolation and device storage protection are the primary local boundary. The optional UI gate uses a 24-byte random salt, 600,000 iterations of PBKDF2-HMAC-SHA256, a per-installation Keystore HMAC and constant-time comparison. It is not disk encryption. A rooted device, malicious keyboard, compromised system, accessible backup or camera provider can expose content. Enabling biometrics trusts strong biometrics enrolled on the device.

Treat imports as untrusted. The parser checks size budgets, exact members, JSON nesting, hashes, identifiers and references. It never resolves an archive path into an application path. Hashes detect corruption and cannot authenticate a sender. Choose a new output instead of replacing the last good backup. Do not expose real journals to test tools.

## Reporting

Use private vulnerability reporting in the project repository when enabled. Until this is available, contact the maintainer privately. Do not disclose secrets, real media, personal archives or security details in a public issue. Provide a minimal synthetic reproducer, Android API, build identifier, impact and expected behavior. Preserve failed specimens outside Git. Suspend distribution if a serious data-loss or privacy issue is suspected.

## Release identity

Candidate certificate SHA-256 is `fd92fda4bcea233677ab8b9efe2debe4634ef43f8e9c0cd8ddbf390c3d303ef9`. Owner custody and offline restore verification are required before first publication. Never check signing files, passwords, base64 encodings or private test data into Git.

## Offline candidate audit

For the signed build from 90b8eff, the merged manifest disables platform backup and cleartext traffic. It requests no network, camera or general media access. The launcher is public. WorkManager's exported job service requires BIND_JOB_SERVICE, and its diagnostics receiver and the profile installer receiver require DUMP. The app's FileProvider is private and grants temporary access for camera output. The verification package includes the final manifest dump and native library alignment results.

An explicit tap can open GitHub Releases in another app. That browser and user-selected document providers operate under their own privacy policies. Use synthetic journals in all test reports.
