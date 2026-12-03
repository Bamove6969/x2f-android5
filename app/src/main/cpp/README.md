# libx2f_monero (Stage-2 native Monero, JNI contract v2)

JNI library behind `NativeMoneroWalletEngine` (`WalletEngineMode.NATIVE_MONERO_JNI`).
Kotlin side: `app/src/main/java/com/x2f/demo/core/escrow/`

- `MoneroNativeBridge.kt`: the narrow contract (`MoneroNativeBridge`), the wire-format decoder,
  and `JniMoneroNativeBridge` (the `external fun` declarations).
- `NativeMoneroWalletEngine.kt`: the engine. It runs `evaluateCosign` in Kotlin before any
  native call, binds the tx set to the payouts (below), validates every native field, and
  fails closed with typed errors.

The background and the full call map are in the X2F repo: `docs/android-monero-jni-plan.md`.

## Current state

`x2f_monero_jni.cpp` implements **JNI contract v2**. It compiles two ways:

- **Without a Monero build** (`-Px2f.nativeMonero=true` alone): links no Monero code. Every wallet call returns
  `["ERR", "NOT_BUILT", ...]`, so the engine throws `NativeMoneroException.NativeError` (prepare),
  refuses with `native-txset-unverified` (cosign, at the describe step), and the multisig session refuses
  `create` with `native-error:NOT_BUILT`. It never fakes success and never moves funds.
- **With a monero v0.18.5.1 Android build** (`-Px2f.nativeMonero=true -Px2f.moneroDir=<dir>`, see CMakeLists.txt
  for the layout): `X2F_HAVE_WALLET2` is defined and the multisig session calls run `tools::wallet2` directly.
  The tx-set calls (`nativeDescribeMultisigTxSet`, `nativeSignMultisigTxHex`) still answer `NOT_BUILT`:
  Android does not run the release protocol yet.

v0.18.5.1 is the Monero version monero-ts 0.11.16 binds (X2F web, `packages/escrow`), so both sides speak the
same kex messages and saved-wallet format.

## Build gating

The default build never runs CMake and does not need the NDK:

```
ANDROID_HOME=/opt/android-sdk gradle assembleDebug --no-daemon          # no native lib
```

With no `libx2f_monero.so` in the APK, `System.loadLibrary` fails,
`JniMoneroNativeBridge.loadState()` is `Unavailable`, and the engine refuses every call with
`native-wallet-unavailable` (multisig sessions: `unsupported`).

To build the library (needs NDK + CMake 3.22.1 from the SDK manager):

```
ANDROID_HOME=/opt/android-sdk gradle assembleDebug --no-daemon -Px2f.nativeMonero=true
# optional: pin the NDK, link wallet2
#   -Px2f.ndkVersion=26.1.10909125 -Px2f.moneroDir=<monero build root with one dir per ABI>
```

ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64` (see `app/build.gradle.kts`).

## JNI wire contract (version 2)

`nativeContractVersion()` must return `JniMoneroNativeBridge.CONTRACT_VERSION` (2); any other version makes the
library count as unavailable (`contractLoadState`), so a v1 library is never called. Bump both together whenever
a signature or field order changes.

The multisig calls address a wallet by id. `nativeWalletCreate` / `nativeWalletOpen` put a wallet and its
password in native memory under that id until `nativeWalletClose`. Nothing is ever written to disk: wallet2 is
always given the empty path, and `nativeWalletSave` returns wallet2's own encrypted buffers, which Kotlin keeps
(base64, the web's `SavedSession {v: 1, keys, cache}`) only inside the party state in KeystoreVault.

The wallet password is 32 random bytes made once per install by `NativeWalletPasswords`, held only in
KeystoreVault (entry `x2f_native_wallet_password_v1`, 64 lowercase hex characters, the web's password form). It
is created write-if-absent under one process-wide lock and read back, so two password stores racing first use
(each `LiveTradeGraph` makes one) can never leave wallets saved under a password that was then overwritten. It
crosses JNI as `byte[]`; Kotlin wipes its array after the call, C++ copies it into an `epee::wipeable_string`
and wipes the temporary buffer. A store that fails is `native-password-store`.

**Deviation from the web (R27).** The web makes one wallet password per trade (`store.createPassword(code)`,
`apps/web/src/escrow/store.ts`), kept apart from the party state. Android's is one per install, because
`EscrowWalletEngine.createMultisigSession()` is given no trade. It is still kept apart from the party state
(its own vault entry) and never leaves the vault except into a native call. A per-trade password needs the
trade passed to `createMultisigSession` / `resumeMultisigSession` (and a migration for wallets saved under the
device password); not done here.

**Network.** Sessions default to `MoneroNetwork.MAINNET` (regtest wallets use the mainnet format too). The app
has no configured Monero network yet (no BuildConfig field or server setting carries one), so production wiring
uses the default; `NativeMoneroWalletEngine(network = …)` takes `STAGENET` once such a source exists.

**Closing.** wallet2 runs `unattended` (as monero-cpp does): its keys stay decrypted in native memory, never on
disk, until the wallet is closed. `MultisigSession.close()` (the web's `EscrowSession.close`) closes it:
`EscrowParty.stop()` (now `suspend`, run by `EscrowPartyChannel.stop()` under NonCancellable) calls it as
party.ts `stop()` does, and a party that fails closes its session at once. If Kotlin fails or is cancelled after `nativeWalletCreate` / `nativeWalletOpen` ran (an
off-contract answer, a cancelled caller), the engine closes that native wallet before the error goes on.

| JNI function | Args | OK fields | wallet2 |
|---|---|---|---|
| `nativeWalletCreate` | `walletId`, `networkType` (0 mainnet/regtest, 2 stagenet), `byte[] password` | none | `wallet2(nettype, 1, true)`, `set_offline()`, `generate("", password)` |
| `nativeWalletOpen` | `walletId`, `networkType`, `byte[] password`, `byte[] keys`, `byte[] cache` | none | `load("", password, keys, cache)`; failure: `BAD_SAVED_SESSION` |
| `nativeWalletSave` | `walletId` | `keysHex`, `cacheHex` | `dump_binary(get_keys_file_data(password, false))`, `dump_binary(get_cache_file_data())` |
| `nativeWalletClose` | `walletId` | none | drops the wallet, wipes the password |
| `nativePrepareMultisig` | `walletId` | `kexMessage` (`MultisigxV2R1…`), `signerKeyHex` | `get_multisig_first_kex_msg()`; refused once multisig |
| `nativeMakeMultisig` | `walletId`, `String[2]` peer round-1 messages, `threshold` (2) | `nextKexMessage` (`MultisigxV2Rn…`) | `make_multisig(password, peers, 2)`: **the round-2 message, never an address** for a 2-of-3 |
| `nativeExchangeMultisigKeys` | `walletId`, `String[2]` peer messages | `nextKexMessage` | `exchange_multisig_keys(password, peers)`; once ready it still returns the post-kex message |
| `nativeMultisigInfo` | `walletId` | `isMultisig`, `ready` (`0`/`1`), `threshold`, `total` | `multisig(&ready, &threshold, &total)` |
| `nativeMultisigAddress` | `walletId` | `address` | `get_address_as_str()`, only when multisig and ready (`NOT_READY` otherwise) |
| `nativeDescribeMultisigTxSet` | `walletId`, `unsignedTxHex` | `txCount`, `fee`, `unlockTime`, `changeAmount`, `inputSum`, then `address`, `amount` per destination | not implemented (`NOT_BUILT`) |
| `nativeSignMultisigTxHex` | `walletId`, `escrowAddress`, `unsignedTxHex`, `String[]` payout addresses, `long[]` amounts | `signedTxHex`, `txHash` | not implemented (`NOT_BUILT`) |

Every function returns `String[]`: `["OK", fields...]` or `["ERR", CODE, message]` (message: printable ASCII,
at most 200 chars). Anything else is decoded as `MALFORMED_RESULT` and refused. No C++ exception crosses JNI.

A 2-of-3 setup in wallet2 v0.18.5.1 is three message rounds (`multisig_setup_rounds_required(3, 2) = 3`):
prepare (round 1) → make (consumes round 1, returns round 2) → exchange (consumes round 2, returns round 3,
the post-kex verification round) → exchange (consumes round 3: ready). That is exactly the party's
`msig.prepare` → `msig.make` → `msig.kex:2` → `msig.addr` flow and the staging fake's.

### Error codes and how Kotlin maps them (`nativeSessionError`)

| Native code | When | `NativeMultisigSession` throws |
|---|---|---|
| `BAD_MULTISIG` | make/exchange messages wallet2 refuses (parse, round, duplicate or unknown signer, too few signers), make on a multisig wallet, exchange before make or after ready, not 2 peers | `EscrowEngineException("bad-multisig")` |
| `NOT_READY` | address of an unfinished wallet | `EscrowEngineException("not-ready")` |
| `BAD_SAVED_SESSION` | open of corrupt buffers or under another password; save with no data | `EscrowEngineException("bad-saved-session")` |
| `WALLET_NOT_OPEN`, `BAD_ARGUMENT`, `WALLET_ERROR`, `NOT_BUILT`, `LINK_ERROR`, `NATIVE_EXCEPTION`, `MALFORMED_RESULT` | | `NativeMoneroException.NativeError` (`native-error:<CODE>`) |
| any other code | outside this contract | `native-error:UNKNOWN_NATIVE_ERROR` (the code is never echoed by name) |

In C++, make/exchange report wallet2's refusals (`std::runtime_error` / `std::logic_error`: CHECK_AND_ASSERT
failures and `tools::error::*`) as `BAD_MULTISIG`; any other exception (e.g. `bad_alloc`) is `WALLET_ERROR`. A
Java exception left pending by a failed JNI read is cleared and the call answers `BAD_ARGUMENT`.

Kotlin checks what the web's `MoneroMultisigSession` checks before wallet2 sees it (exactly two peers, round-1
messages, three distinct signer keys own included; at exchange, two distinct round-n messages; the 2-of-3 shape
after make/exchange and before the address is read) with the same codes as `StagingMultisigSession`, and
validates every native field (anything off contract: `native-malformed-result`). The shared JVM contract test
(`MultisigSessionContract`) runs the same scenarios on both sessions.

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

## What is verified, and what is not

Verified in this repository's container:

- The stub build (`-Px2f.nativeMonero=true`, NDK 26.1.10909125) compiles `-Werror` for all three ABIs and
  exports exactly the 12 `Java_…` symbols `JniMoneroNativeBridge` declares.
- A host (x86_64 Linux) build of the stub loads in a JVM: `loadState()` is `Loaded` for v2, every v2 call
  resolves and answers `NOT_BUILT`; built with version 1 it is refused (`contract-version-mismatch`).
- **The `X2F_HAVE_WALLET2` path against real wallet2, on the host.** monero v0.18.5.1 built for Linux
  (`cmake -DBUILD_GUI_DEPS=ON -DBUILD_TESTS=OFF -DUSE_DEVICE_TREZOR=OFF`, `ninja wallet`; boost 1.83), this file
  compiled `-Wall -Wextra -Werror -DX2F_HAVE_WALLET2` and linked against all its static libraries (+ boost,
  OpenSSL, libsodium, unbound) into a host `libx2f_monero.so`. `Wallet2JniSessionTest` then runs three real
  wallet2 wallets through `JniMoneroNativeBridge` → `NativeMultisigSession` to one 2-of-3 mainnet address:
  prepare (same signer key, fresh signature each call), make returning a `MultisigxV2Rn` message, two exchange
  rounds, the refusals (duplicate/own/one peer at make, round-1 or outsider messages at exchange, make or
  exchange out of turn: `bad-multisig`; address before ready: `not-ready`), save mid-setup and continue on the
  reopened wallet, reopen a finished wallet to the same address, another password or corrupt keys:
  `bad-saved-session`, a closed wallet: `native-error:WALLET_NOT_OPEN`.

### Host wallet2 test

```
# monero v0.18.5.1 with submodules (randomx, supercop, rapidjson, trezor-common); host deps: boost, OpenSSL,
# libsodium, unbound, zmq, expat
cmake -S monero -B monero/build/host -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTS=OFF \
      -DUSE_DEVICE_TREZOR=OFF -DBUILD_GUI_DEPS=ON -DMANUAL_SUBMODULES=ON && ninja -C monero/build/host wallet
g++ -std=c++17 -shared -fPIC -DX2F_HAVE_WALLET2 -DAUTO_INITIALIZE_EASYLOGGINGPP -I$JAVA_HOME/include \
    -I$JAVA_HOME/include/linux -isystem monero/src -isystem monero/contrib/epee/include \
    -isystem monero/external/easylogging++ -isystem monero/external -isystem monero/build/host/generated_include \
    -isystem monero/build/host/translations app/src/main/cpp/x2f_monero_jni.cpp -o <dir>/libx2f_monero.so \
    -Wl,--start-group $(find monero/build/host -name '*.a' -not -path '*CMakeFiles*') -Wl,--end-group \
    -lboost_chrono -lboost_date_time -lboost_filesystem -lboost_program_options -lboost_regex \
    -lboost_serialization -lboost_system -lboost_thread -lboost_locale -lssl -lcrypto -lsodium -lunbound -lpthread
ANDROID_HOME=/opt/android-sdk gradle testDebugUnitTest -Px2f.nativeTestLibDir=<dir> --tests '*Wallet2JniSessionTest*'
```

Without `-Px2f.nativeTestLibDir` that test is skipped (CI never has the library).

Not verified: an **Android** (NDK) build of monero v0.18.5.1 and its dependencies for the three ABIs, linking it
through `X2F_MONERO_DIR` (the layout in `CMakeLists.txt` is a proposal until such a build exists), and running
on a device (unattended wallet2 on bionic, memory, the `c++_shared` STL against monero's). Also not run: a
cross-check that an Android wallet and two monero-ts wallets reach one address over the relay, and the regtest
exit tests in the plan doc.

## Linking Monero (history: the monero_c plan)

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
5. **Done in contract v2:** the password crosses as `ByteArray`, is zeroed in Kotlin after the call and
   copied then wiped in C++. Contract v2 links `tools::wallet2` itself rather than monero_c: only wallet2
   exposes the keys/cache buffers (`get_keys_file_data`, `load` from buffers) the web's saved session uses.
6. **Do not enable `-Px2f.nativeMonero=true` in CI** until the NDK is provisioned there and the
   regtest exit tests in the plan doc (phases 1 to 4) pass.
