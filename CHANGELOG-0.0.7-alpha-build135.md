# 0.0.7-alpha-build135 (development / test only)

- Preserve desired-running state; sticky foreground service restores from saved settings, with at most three recovery attempts per 15-minute window and a minimum 30-second gap. Manual stop and task removal with background work disabled clear desired state. Foreground reopening is a fallback when Android did not restart the service. Respect a newer system-recorded explicit user stop and boot-autostart preference. OEM restrictions can still prevent background restarts.
- Serialize ownership of the native listener across recreated Service instances. Record service/application/native lifecycle separately.
- Local no-backup, bounded lifecycle journal (up to 300 events, seven days), live Android process-exit query, power/memory/foreground and health status, last network ring checkpoints from current and previous processes. Checkpoints use the existing health loop (no new polling or network requests); copy or save report as text manually. No automatic uploads.
- Exact idle keep-alive deadline of 25 seconds rather than the old coarse 30-second check. Existing read/route timeouts and background profiles unchanged.
- Enforce ASCII hex secret validation, serialize initial key generation, keep existing valid secrets and use verified native connection link; aggregate handshake rejection warnings, retain total and pending counts. No authentication relaxation.
- Retain the same application ID, permanent signing key, and ARM64/ARMv7 variants. Test build only; no public release.
