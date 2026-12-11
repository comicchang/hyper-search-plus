# Security Policy

## Reporting a Vulnerability

If you discover a security or privacy issue (e.g., query logging, SSID/location leakage, or credential exposure), please open a private security advisory or report directly to the maintainers rather than posting sensitive logs publicly.

## Scope & Safety Boundaries

- Never log plaintext user search queries, Wi-Fi SSIDs, or GPS coordinates to global `logcat`.
- All usage events and location context remain strictly inside app-private SQLite storage (`qsb_smart_usage.db`).
- Never commit signing keystores (`*.jks`, `*.keystore`) or `.envs/` config files.
