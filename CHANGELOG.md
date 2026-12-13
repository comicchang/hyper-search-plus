# Changelog

## v1.1.0 (2026-12-11)

- Fixed Android 17 `GET_USAGE_STATS` permission gap: declared `PACKAGE_USAGE_STATS` on `com.ooxxcc.qsbsmart`, added caller-whitelisted `UsageStatsProvider` for offline launch-event sync into `com.android.quicksearchbox`, and added a one-tap Usage Access settings button in `ConfigActivity`.
- Improved toggle switch checked-state contrast with an opaque high-contrast capsule style.

## v1.0.0 (2026-12-11)

- Initial release of `QsbSmartRank`:
  - Replaced cloud `getAppSuggest` and mini-game recommendations with a 4-dimensional on-device recommender (recency decay, 14-day frequency, circular 24 h + weekday/weekend time slot, Wi-Fi AP roaming & passive grid location).
  - Blocked recommendation install ads, mini-game slots, and optional notification forced pinning.
  - Enforced 6-tier strict prefix-first local app search ranking with cloud global popularity zeroed out.
  - Added `ConfigActivity` with live Top-12 score breakdown, weight tuning, blacklist, and search trace viewer.
  - Packaged with Apache-2.0, self-contained stubs, `.envs` config decoupling, JVM algorithm tests, and offline hygiene CI.
