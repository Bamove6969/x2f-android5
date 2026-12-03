# CLAUDE.md — X2F-Android Engineering Rules

This repository is the native Android client for **X2F** built with **Kotlin 2.0.21 + Jetpack Compose (Material 3) + Ktor + Kotlinx Serialization**.

## Build & Verification
- SDK: `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, JDK 17/21, AGP `8.5.2`.
- Debug build: `ANDROID_HOME=/opt/android-sdk gradle assembleDebug --no-daemon`
- Unit tests: `ANDROID_HOME=/opt/android-sdk gradle testDebugUnitTest --no-daemon`

## Non-Negotiable Rules
1. **NO `material-icons-extended`:** Strictly use `androidx.compose.material:material-icons-core` (`Icons.Filled.*`, `Icons.AutoMirrored.Filled.*`). Adding `material-icons-extended` bloats APK size and adds 4+ minutes to dexing.
2. **NO hardcoded hex colors in screens:** Every color must come from `LocalX2fColors.current` (`com.x2f.demo.ui.theme.X2fTheme.kt`) so Night and Day themes stay 1:1 with `Bamove6969/X2F/apps/web/src/theme/tokens.css`.
3. **Security Invariants (1:1 with `apps/web/src/escrow/runtime.ts`):**
   - Never persist plaintext tokens, recovery codes, or payout addresses on disk — always use `KeystoreVault` (`core/security/KeystoreVault.kt`, Android Keystore AES-256-GCM).
   - Keep `SENSITIVE_ROUTES` (`core/security/ScreenSecurity.kt`) updated whenever adding screens that display keys, recovery phrases, or escrow details so Android enforces `FLAG_SECURE`.
   - Never trust untrusted API ruling fields alone — Ed25519 dispute rulings must be verified on-device against `modSigningPublic`.
   - Payout subaddresses must remain cryptographically pinned on-device (`payoutPinned`); round-1 verified seller rulings that do not pay the buyer must NOT prompt the buyer for payout confirmation.
4. **Architecture:**
   - `core/network/` — Ktor HTTP client & `@Serializable` DTOs matching `Bamove6969/X2F/docs/android-api-contract.md`.
   - `core/security/` — Android Keystore (`KeystoreVault`), `FLAG_SECURE` (`ScreenSecurity`), Credential Manager / Passkey helpers, PGP / Ed25519 verification.
   - `core/state/` — `ViewModel` + `StateFlow` state holders.
   - `ui/theme/`, `ui/components/`, `ui/screens/` — Jetpack Compose UI.
5. **PR & Review Discipline:** Open small, focused PRs against `main`. All PRs must pass `.github/workflows/android.yml` (`assembleDebug` + unit tests) before merge.
