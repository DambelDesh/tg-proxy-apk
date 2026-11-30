# 0.0.5.1-alpha

- In-app APK download with theme-aware progress, retry and cancellation. System installation confirmation and unknown-source permission are handled without opening the browser.
- Verify package, version, certificate and available size/checksum metadata before installation. Only HTTPS GitHub release assets accepted.
- Automatic update setting also enables background downloads through WorkManager; installation is user-confirmed. Attempts to resume the running proxy after package replacement, with fallback on next app launch.
- Same package and permanent certificate; versionCode 129. No proxy core or energy profile changes.
- Device testing required. Older versions can only open the release page; install this build once to test the in-app updater with a subsequent release.
