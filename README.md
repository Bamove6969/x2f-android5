# X2F-Android (Kotlin + Jetpack Compose Demo)

Native Android interactive prototype of **X2F** built with **Kotlin 2.0.21 + Jetpack Compose (Material 3)** using X2F's exact Night & Day design tokens.

## What's Included
- **90 interactive screens** (~18,164 lines of Kotlin) across 7 sections:
  1. **Onboarding & Auth (12)**
  2. **Marketplace & Offers (16)**
  3. **2-of-3 Escrow & Disputes (17)**
  4. **Security, Auth & Status (16)**
  5. **Wallets, Liens & Account (8)**
  6. **Staff & Moderation (13)**
  7. **Team & Owner Controls (8)**
- Live **Night / Day** theme toggle in the top bar
- 5-tab bottom navigation (`Browse`, `Trades`, `Offers`, `Wallets`, `More`)
- Searchable + section-filterable **90-screen Demo Directory** (`≡ 90` button in top right)

## Build Locally
```bash
ANDROID_HOME=/path/to/android-sdk gradle assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk` (`minSdk 26`, `targetSdk 35`).

> **Note:** This is an offline interactive UI/UX demo running on local fixture data (no live server, wallet, or credential calls).
