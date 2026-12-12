<div align="center">

<img src="docs/assets/icon.svg" width="84" height="84" alt="HyperSearchPlus Icon" />

# hyper-search-plus

**All-in-one enhancement module for Xiaomi HyperOS Quick Search Box — Google Search in your default browser, local H5 cloud-suggestion blocking, zero-ad local Spotlight recommendations, and strict prefix-first ranking.**

[简体中文](README.md) | **English**

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![UI: HyperOS Light/Dark](https://img.shields.io/badge/UI-HyperOS%20Light%2FDark-3482ff.svg)](#modular-settings)
[![Offline CI](https://img.shields.io/badge/CI-Java%20%2B%20Hygiene-brightgreen.svg)](.github/workflows/ci.yml)

[Why This Exists](#why-this-exists) · [Modular Settings](#modular-settings) · [3-Step Quickstart](#3-step-quickstart) · [Offline Build](#offline-verification--build)

</div>

---

## Why This Exists

`hyper-search-plus` unifies two complementary HyperOS Quick Search Box (`com.android.quicksearchbox`) modules into a single Xposed/Vector package with an adaptive Light/Dark HyperOS-style modular settings UI inspired by [Leekin2/XApps](https://github.com/Leekin2/XApps):

1. **Google Web Search & Privacy**: Registers and auto-selects `google` (zero hot-loop disk writes), routes Google queries to your default browser (`V2.j1` / `V2.p1` compatible), and blocks `/searchapi/gsSugword` locally.
2. **Local Spotlight & Prefix-First Ranking**: Replaces cloud recommendations/ads with a 100% offline 4D model (Recency + 14-day Frequency + Circular Time-of-Day/Weekday + Zero-Battery Wi-Fi/Passive Location Context) and enforces 6 strict search tiers so prefix matches (`in` → `Ingress`) always outrank substrings (`Gemini`).

## Architecture

<p align="center">
  <img src="docs/assets/architecture-overview.svg" alt="hyper-search-plus Architecture" width="100%" />
</p>

## Modular Settings

Every feature has an independent runtime switch (zero overhead when disabled), plus System / Light / Dark instant theme switching, 4-dimension weight tuning, recommendation blacklist, and live Top-12 & search-rerank diagnostics.

## 3-Step Quickstart

1. Install `QsbSmartRank.apk` and enable it in Vector/LSPosed with scope **`com.android.quicksearchbox`**.
2. **Grant Usage Access (no ADB required, Android 17 ready)**: open **hyper-search-plus**, tap **Grant Usage Access** on the status card, and allow Usage Access for **hyper-search-plus** (Quick Search Box reads local launch events via a caller-whitelisted `UsageStatsProvider`, avoiding Android 17 `AppOpsService` ignoring `GET_USAGE_STATS` on host packages that do not declare `PACKAGE_USAGE_STATS`). Force-stop Quick Search Box once.
3. Toggle any module on/off and tap **Save**.

## Offline Verification & Build

```bash
make check
mkdir -p .envs/config && cp .env.example .envs/config/build.env
chmod 600 .envs/config/build.env
ALLOW_NEW_KEYSTORE=1 ./build.sh
```

## License & Disclaimer

Licensed under [Apache-2.0](LICENSE); see [NOTICE](NOTICE). Zero network permissions, zero plaintext query logging.
