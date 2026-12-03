# libx2f_monero (Stage-2 native Monero scaffold)

JNI library behind `NativeMoneroWalletEngine` (`WalletEngineMode.NATIVE_MONERO_JNI`).
Kotlin side: `app/src/main/java/com/x2f/demo/core/escrow/`

- `MoneroNativeBridge.kt`: the narrow contract (`MoneroNativeBridge`), the wire-format decoder,
  and `JniMoneroNativeBridge` (the `external fun` declarations).
- `NativeMoneroWalletEngine.kt`: the engine. It runs `evaluateCosign` in Kotlin before any
  native call, binds the tx set to the payouts (below), validates every native field, and
  fails closed with typed errors.

The background and the full call map are in the X2F repo: `docs/android-monero-jni-plan.md`.

## Current state: stub only

`x2f_monero_jni.cpp` links no Monero code. Every wallet call returns
`["ERR", "NOT_BUILT", ...]`, so the engine throws `NativeMoneroException.NativeError`
(prepare, make) or refuses with `native-txset-unverified` (cosign, at the describe step). It never fakes success and never moves funds.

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
| `nativeDescribeMultisigTxSet` | `tradeCode`, `unsignedTxHex` | `txCount`, `fee`, `unlockTime`, `changeAmount`, `inputSum`, then `address`, `amount` per destination (decimal piconero). Decode only, never signs |
| `nativeSignMultisigTxHex` | `tradeCode`, `escrowAddress`, `unsignedTxHex`, `String[]` payout addresses, `long[]` atomic amounts (all from a `CheckedTxSet`) | `signedTxHex` (lowercase hex), `txHash` (64 lowercase hex) |

Every function returns `String[]`: `["OK", fields...]` or `["ERR", CODE, message]`.
Anything else is decoded as `MALFORMED_RESULT` and refused.

### Tx-set binding (plan doc 1.6, invariants I8 and I12)

`evaluateCosign` checks the payouts the caller *claims*. Nothing in it ties `unsignedTxHex`
to those payouts, so signing is gated twice:

1. **Kotlin.** `cosignTransaction` calls `nativeDescribeMultisigTxSet` on the exact hex and
   runs `CheckedTxSet.check` (port of X2F `checkTxSet`, `packages/escrow/src/verify.ts`):
   exactly 1 tx, no change output, unlock time 0, destinations exactly equal to the payouts,
   fee > 0 and at most `MAX_NETWORK_FEE` (0.01 XMR), `inputSum == payouts + fee`.
   `signMultisigTxHex` only accepts a `CheckedTxSet`, whose constructor is private, so it
   cannot be called with an unchecked set. A describe error or malformed description is
   refused as `native-txset-unverified`; a failed check as `txset-*`.
2. **C++.** The real `nativeSignMultisigTxHex` must decode `unsignedTxHex` itself and refuse
   unless its destinations equal `payoutAddresses`/`payoutAtomicAmounts` exactly, then sign
   that exact hex, never a re-fetched or rebuilt one.

Still to add before a real signer ships (plan doc Phase 1): the daemon-derived `feeCeiling`
(`get_fee_estimate`) and the `inputSum == balance` full-sweep check, which need balance and
fee-estimate inputs this contract does not carry yet.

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
   `MONERO_WalletManager_*` calls. The X2F policy checks stay in Kotlin (the engine already
   enforces them), but **C++ is not just a marshaller**: `nativeDescribeMultisigTxSet` must
   report what wallet2 actually decodes from the hex, and `nativeSignMultisigTxHex` must
   re-describe the hex and refuse unless it matches the passed payouts exactly (see
   "Tx-set binding"). Each wallet runs on one thread (plan doc invariant I15; the Kotlin
   lane is process-wide). The wallet password is 32 random bytes per trade, held in
   `KeystoreVault`, never on disk in plaintext.
5. **Contract v2: pass the password as `ByteArray`, not `String`.** Java strings are
   immutable and cannot be wiped; a `byte[]` can be zeroed in Kotlin after the call and
   copied then wiped (`memset_s`/`explicit_bzero`) in C++. Bump `CONTRACT_VERSION` and
   `X2F_MONERO_CONTRACT_VERSION` together when adding wallet open/create calls.
6. **Do not enable `-Px2f.nativeMonero=true` in CI** until the NDK is provisioned there and the
   regtest exit tests in the plan doc (phases 1 to 4) pass.
