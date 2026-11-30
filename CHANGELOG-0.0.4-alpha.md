# 0.0.4-alpha

- First distribution APK signed with the project's permanent PKCS#12 key.
- Existing package identifier com.amurcanov.tgwsproxy.dev retained; versionCode 127.
- Distribution APK is not debuggable. CI verifies signature and package before publishing; missing or invalid signing secrets stop the build.
- Previous debug-signed builds must be uninstalled once. Subsequent builds with this package and certificate can update in place.
- No changes to the proxy core, background profiles or interface. Automatic update checks remain available; installation still requires manual action.
- Public certificate report and APK SHA-256 checksum accompany the release. Never publish the private keystore or passwords.
