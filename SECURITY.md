# Security Policy — DuoCinema

## Built-In Security Boundaries
- **LAN-only cleartext HTTP (`network_security_config.xml`)**: plain HTTP is permitted strictly for private LAN ranges (`127.0.0.1`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`) required by UPnP/DLNA renderers. All public internet traffic requires HTTPS.
- **Per-session 128-bit LAN media token**: local media endpoints (`/s/<token>/...`) and remote-control API (`POST /companion/control` via `X-DuoCinema-Token`) reject unauthenticated requests on shared Wi-Fi networks.
- **Hardware-backed credential storage**: optional user API tokens (OpenSubtitles, user-supplied Debrid keys) are encrypted at rest with Android Keystore (`AES-256-GCM`).
- **Zero telemetry & zero Play Services**: DuoCinema contains no analytics SDKs, no ad networks, and no Google Play Services binaries.

## Reporting a Vulnerability
Please report security issues privately through GitHub Security Advisories rather than opening a public issue.
