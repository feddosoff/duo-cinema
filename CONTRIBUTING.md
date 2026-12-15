# Contributing to DuoCinema

Contributions are welcome!

## Principles
- **Clean, legal core:** DuoCinema is a neutral media player, subtitle synchronizer, and DLNA caster. Pull requests must **not** add hardcoded copyright-infringing torrent trackers or piracy sites. External catalogs are supported exclusively via user-configured Stremio-compatible add-on manifests (`manifest.json`), public-domain demos, or local/LAN media.
- **Tests required:** Core subtitle, sync, catalog, and security changes must include JUnit tests passing under `./gradlew testDebugUnitTest`.
- **Licensing:** By submitting a pull request, you agree that your contribution may be distributed under `GPL-3.0-or-later` and included in commercially licensed editions (see `COMMERCIAL_LICENSE.md`).
