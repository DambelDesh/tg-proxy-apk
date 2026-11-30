# 0.0.2-alpha (experimental)

- Background profiles: performance, balanced (default), battery saver and custom. Continuous WakeLock is opt-in via performance/custom. Check overnight delivery.
- Auto pool (default for fresh settings); existing fixed choices retained. Auto warms on demand, shrinks idle reserve; worker reserve remains capped.
- Event-driven log queue, slower notifications, skip notification statistics if notifications are disabled; removed LeakCanary.
- Network change monitoring, suppress new work while offline, reset CF transport scores on network changes. Passive connection latency ranking, not full Telegram RTT.
- Previous process exit reason logged on Android 11+. Existing service restart path retained, with a bounded native listener health check; exit reason is included in support reports.
- About page: donation button removed, attribution preserved, new author link. Stable release check uses this repository. Automatic check toggle defaults on; WorkManager schedules checks. Installation of test APK is manual.
- Version code 125. Debug APK may require uninstalling alpha01 because CI signing keys differ. Do not treat this pre-release as production-ready. No device tests have been run.
