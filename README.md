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

### Live escrow build properties

The live trade room's escrow (the 2-of-3 party, as the web's escrow worker) runs only in a build given all of these
`-P` properties, the Android side of the web's `VITE_*` worker config. Each is checked when Gradle configures the
build (a value off its pattern fails the build) and again by the app. Every missing or refused value fails closed:
without the moderation key or X2F's wallets no live room opens ("Unconfigured build"); without a relay, node proxy
or network the room opens but no escrow party runs, and every live trade's escrow shows "Escrow stopped / The escrow
can't be set up on this device" (the web's `RUNTIME_FAILED`) with "I've paid", Release and the payout confirmation
refused.

| Property | Web | Value |
| --- | --- | --- |
| `x2f.modSigningPublic` | `VITE_MOD_SIGNING_PUBLIC` | The moderation Ed25519 public key, 64 lower-case hex. |
| `x2f.feeWallet`, `x2f.payrollWallet` | `VITE_FEE_WALLET`, `VITE_PAYROLL_WALLET` | X2F's fee and payroll wallets. |
| `x2f.relayUrl` | `VITE_RELAY_URL` | The escrow relay: `wss://host[:port][/path]` only. |
| `x2f.nodeProxyUrl` | `VITE_NODE_PROXY_URL` | X2F's node proxy (`apps/node-proxy`), the only Monero daemon the escrow wallets use: a bare origin, `https://host[:port]`, or `http://` only to `localhost` or a `127.x.x.x` literal (local testing). No path, query, user info or `.onion`. With https, the wallets verify it against the device's system CAs (never user-installed ones). |
| `x2f.moneroNetwork` | `VITE_MONERO_NETWORK` | `mainnet` or `stagenet` (the web's `regtest` is refused). The wallets are made for it, addresses are checked against its prefixes (mainnet `4`/`8`, stagenet `5`/`7`), and at every connect the daemon must report the same network (`get_info`), or nothing is read from or sent to it. |

```bash
ANDROID_HOME=/path/to/android-sdk gradle assembleDebug -Px2f.nativeMonero=true \
  -Px2f.modSigningPublic=<64 hex> -Px2f.feeWallet=<address> -Px2f.payrollWallet=<address> \
  -Px2f.relayUrl=wss://relay.example -Px2f.nodeProxyUrl=https://node.example -Px2f.moneroNetwork=stagenet
```

## Live sign-up and sign-in (staging)

Turn on live mode in **Settings** and set the server URL. Then **Sign in** (`LOGIN`) and **Create account** (`SETUP_USERNAME`) talk to that server
through `core/state/LiveAuthViewModel.kt`: passkey sign-up (`/v1/register/webauthn/*`), passkey or recovery-code sign-in,
new-device approval (`/v1/login/approval/:id/poll`), the Terms (shown in full for the server's version before any accept), the second login method (an authenticator app), the
recovery code (shown once on a `FLAG_SECURE` screen, never stored) and logout. The session lives only in the
Keystore-encrypted cookie jar.

What the staging API needs (Bamove6969/X2F `docs/android-auth.md`; nothing here changes the server):

| Setting | Value |
| --- | --- |
| Server URL in the app | `https://<the site's web origin>`, exactly one of the API's `X2F_ORIGINS` (the app sends it as `Origin`, and session proofs sign it). HTTPS only: every cookie is `__Host-`. |
| `X2F_ANDROID_APK_KEY_HASHES` | `android:apk-key-hash:<43-char base64url SHA-256 of this build's signing certificate>`; a debug build is signed with the debug keystore and has its own. Get it with `keytool -printcert -jarfile app-debug.apk`, then `echo <SHA256_HEX_NO_COLONS> \| xxd -r -p \| base64 \| tr '+/' '-_' \| tr -d '='`. |
| `X2F_ANDROID_PACKAGE` | `com.x2f.demo` (the API then serves `/.well-known/assetlinks.json`; a reverse proxy on the `X2F_RP_ID` host must pass it through, over HTTPS, without redirects). |
| `X2F_TERMS_VERSION` | `2026-11-26b`, the version of the Terms text this build carries (`model/TermsText.kt`, copied from the web's `termsText.ts`). For any other version the app shows "update the app" and accepts nothing. |
| `X2F_DEVICE_BOUND_SESSIONS` | `on` or `off` (default). The app always sends `X2F-Session-Key` (its Android Keystore P-256 key) on the requests that open a session; with `off` the server ignores it, with `on` the session is bound and the app renews the proof on 401 `session-proof-required`. |

Without the key hash the server answers 401 `webauthn-failed`; without the asset-links file Android refuses the request
before anything is sent (`NotAllowedError`).
