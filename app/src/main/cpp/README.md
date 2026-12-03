# libx2f_monero (Stage-2 native Monero scaffold)

JNI library behind `NativeMoneroWalletEngine` (`WalletEngineMode.NATIVE_MONERO_JNI`).
Kotlin side: `app/src/main/java/com/x2f/demo/core/escrow/`

- `MoneroNativeBridge.kt`: the narrow contract (`MoneroNativeBridge`), the wire-format decoder,
  and `JniMoneroNativeBridge` (the `external fun` declarations).
- `NativeMoneroWalletEngine.kt`: the engine. It runs `evaluateCosign` in Kotlin before any
  signing call, validates every native field, and fails closed with typed errors.

The background and the full call map are in the X2F repo: `docs/android-monero-jni-plan.md`.

## Current state: stub only

`x2f_monero_jni.cpp` links no Monero code. Every wallet call returns
`["ERR", "NOT_BUILT", ...]`, so the engine throws `NativeMoneroException.NativeError` or
refuses with `native-error:NOT_BUILT`. It never fakes success and never moves funds.

## Build gating

The default build never runs CMake and does not need the NDK:

```
ANDROID_HOME=/opt/android-sdk gradle assembleDebug --no-daemon          # no native lib
```

With no `libx2f_monero.so` in the APK, `System.loadLibrary` fails,
`JniMoneroNativeBridge.loadState()` is `Unavailable`, and the engine refuses every call with
`native-wallet-unavailable`.

To build the stub library (needs NDK + CMake 3.22.1 from the SDK manager):

```
ANDROID_HOME=/opt/android-sdk gradle assembleDebug --no-daemon -Px2f.nativeMonero=true
# optional: pin the NDK
#   -Px2f.ndkVersion=26.1.10909125
```

ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64` (see `app/build.gradle.kts`).

## JNI wire contract (version 1)

`nativeContractVersion()` must return `JniMoneroNativeBridge.CONTRACT_VERSION`; a mismatch
makes the library count as unavailable. Bump both together whenever a signature or field
order changes.

| JNI function | Args | OK fields |
|---|---|---|
| `nativePrepareMultisig` | `tradeCode` | `localMultisigInfo` (must start `MultisigxV2R1`), `localPublicKeyHex` (64 lowercase hex) |
| `nativeMakeMultisig` | `tradeCode`, `String[2]` peer infos, `threshold` (2) | `escrowAddress` (valid Monero address), `threshold` ("2"), `totalSigners` ("3") |
| `nativeSignMultisigTxHex` | `tradeCode`, `escrowAddress`, `unsignedTxHex`, `String[]` payout addresses, `long[]` atomic amounts | `signedTxHex` (lowercase hex), `txHash` (64 lowercase hex) |

Every function returns `String[]`: `["OK", fields...]` or `["ERR", CODE, message]`.
Anything else is decoded as `MALFORMED_RESULT` and refused.

## Linking monero_c later (not done here)

No monero_c or Monero source is vendored in this repository. When Stage 2 proceeds:

1. **Phase 0 of the plan doc.** Pin a Monero tag and a monero_c tag that match the
   monero-ts version used by the web peers and the moderation service. Confirm every
   **(verify)** call in the plan doc's section 1 against the pinned
   `monero_libwallet2_api_c.h`.
2. **Build monero_c per ABI outside this repo** (its own `build_single.sh`-style
   cross-compile, for example `aarch64-linux-android`, `armv7a-linux-androideabi` and
   `x86_64-linux-android`), producing `libwallet2_api_c.so` and its header per ABI. Record
   the toolchain, tags and SHA-256 of each `.so` next to the build so builds are reproducible.
3. **Point CMake at it**: pass `-DX2F_MONERO_C_DIR=<dir>/<abi>` through
   `externalNativeBuild.cmake.arguments`, replace the `FATAL_ERROR` block in `CMakeLists.txt`
   with an `IMPORTED` library, `#define X2F_HAVE_MONERO_C`, and package the `.so` via
   `jniLibs`.
4. **Replace the stub bodies** one call at a time with `MONERO_Wallet_*` /
   `MONERO_WalletManager_*` calls. Keep the X2F checks in Kotlin (the engine already
   enforces them); C++ only marshals arguments and results. Each wallet must run on one
   thread (plan doc invariant I15), and a password is 32 random bytes per trade, held in
   `KeystoreVault`, never on disk in plaintext.
5. **Do not enable `-Px2f.nativeMonero=true` in CI** until the NDK is provisioned there and the
   regtest exit tests in the plan doc (phases 1 to 4) pass.
