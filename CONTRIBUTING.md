# Development and release rules

- Develop on develop; build signed test APKs in GitHub Actions Artifacts. Do not publish a release or merge untested functionality to main without explicit owner approval.
- Increase versionCode for each test build. Keep the package and permanent certificate; do not overwrite public release APKs.
- Every change to a setting, defaults, network behavior, or background behavior must review the corresponding simple and technical help text and recommended values.
- For new user-facing technical settings, add a HelpTopic and a contextual help icon. Remove obsolete help when removing a setting. Keep English and Russian setting_help.xml resources in sync.
- Review existing help on changes to Android service, routing, update mechanism, pool and power profiles, including limitations. Do not claim guarantees not supported by code.
- Before publication, verify both languages, both difficulty levels, both themes, modal dismissal and scrolling, saved difficulty after restart, and relevant functional regression tests. Confirm the tested APK and its signature; approval is required before publication.
