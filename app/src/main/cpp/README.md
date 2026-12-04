# libx2f_monero (Stage-2 native Monero, JNI contract v7)

JNI library behind `NativeMoneroWalletEngine` (`WalletEngineMode.NATIVE_MONERO_JNI`).
Kotlin side: `app/src/main/java/com/x2f/demo/core/escrow/`

- `MoneroNativeBridge.kt`: the narrow contract (`MoneroNativeBridge`), the wire-format decoder,
  and `JniMoneroNativeBridge` (the `external fun` declarations).
- `NativeMoneroWalletEngine.kt`: the engine. It runs `evaluateCosign` in Kotlin before any
  native call, binds the tx set to the payouts (below), validates every native field, and
  fails closed with typed errors.

The background and the full call map are in the X2F repo: `docs/android-monero-jni-plan.md`.

## Current state

`x2f_monero_jni.cpp` implements **JNI contract v7** (v2's multisig setup + v3's settlement + v4's tx-key proofs + v5's daemon network read + v6's disconnect + v7's keys-only open). It compiles two ways:

- **Without a Monero build** (`-Px2f.nativeMonero=true` alone): links no Monero code. Every wallet call returns
  `["ERR", "NOT_BUILT", ...]`, so the engine throws `NativeMoneroException.NativeError` (prepare),
  refuses with `native-txset-unverified` (cosign, at the describe step), and the multisig session refuses
  `create` with `native-error:NOT_BUILT`. It never fakes success and never moves funds.
- **With a monero v0.18.5.1 Android build** (`-Px2f.nativeMonero=true -Px2f.moneroDir=<dir>`, see CMakeLists.txt
  for the layout): `X2F_HAVE_WALLET2` is defined and the multisig session calls run `tools::wallet2` directly.
  Since v3 that includes settlement: export/import of multisig info, build, describe, sign and submit of a
  release, and the daemon reads the party needs (refresh/balance, incoming, fee estimate, tx status, spent-by).
  Since v4 it also has the tx-key proof reads (`MultisigChainProofs`): the outgoing view, `get_tx_key`, and a
  `check_tx_key` over the daemon's copy of a tx. Since v5 every connect reads the daemon's network (`/get_info`) and
  Kotlin refuses a daemon that is not on the wallet's network; since v6 the wallet is then taken off that daemon
  (`nativeWalletDisconnect`). Since v7 `nativeWalletOpen` takes an empty cache: the wallet opens from its keys only
  (a trade restored from a backup, which never carries the cache: multisig nonces, R26) and rescans.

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

## JNI wire contract (version 7)

`nativeContractVersion()` must return `JniMoneroNativeBridge.CONTRACT_VERSION` (7); any other version makes the
library count as unavailable (`contractLoadState`), so a v1 to v6 library is never called (v2 had the setup
calls only; describe/sign answered `NOT_BUILT`; v3 had no tx-key proof calls; v4 had no daemon network read, so
its wallets could connect to a daemon of another network; v5 left a refused daemon set on the wallet; v6 refused an empty cache, so a restored backup could not open). Bump both together whenever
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

**Network.** Sessions default to `MoneroNetwork.MAINNET` (regtest wallets use the mainnet format too). The live
room's wallets are made for the build's network (`-Px2f.moneroNetwork`, `mainnet` or `stagenet`; see the top-level
README), and at every connect the daemon must report that same network (`nativeDaemonInfo`, v5).

**Closing.** wallet2 runs `unattended` (as monero-cpp does): its keys stay decrypted in native memory, never on
disk, until the wallet is closed. `MultisigSession.close()` (the web's `EscrowSession.close`) closes it:
`EscrowParty.stop()` (now `suspend`, run by `EscrowPartyChannel.stop()` under NonCancellable) calls it as
party.ts `stop()` does, and a party that fails closes its session at once. If Kotlin fails or is cancelled after `nativeWalletCreate` / `nativeWalletOpen` ran (an
off-contract answer, a cancelled caller), the engine closes that native wallet before the error goes on.

| JNI function | Args | OK fields | wallet2 |
|---|---|---|---|
| `nativeWalletCreate` | `walletId`, `networkType` (0 mainnet, 2 stagenet; 3 regtest only in a `-DX2F_ALLOW_REGTEST` host test build), `byte[] password` | none | `wallet2(nettype, 1, true)`, `set_offline()`, `generate("", password)` |
| `nativeWalletOpen` | `walletId`, `networkType`, `byte[] password`, `byte[] keys`, `byte[] cache` | none | `load("", password, keys, cache)`; an empty `cache` (v7) opens from the keys only and rescans; empty keys or failure: `BAD_SAVED_SESSION` |
| `nativeWalletSave` | `walletId` | `keysHex`, `cacheHex` | `dump_binary(get_keys_file_data(password, false))`, `dump_binary(get_cache_file_data())` |
| `nativeWalletClose` | `walletId` | none | drops the wallet, wipes the password |
| `nativePrepareMultisig` | `walletId` | `kexMessage` (`MultisigxV2R1…`), `signerKeyHex` | `get_multisig_first_kex_msg()`; refused once multisig |
| `nativeMakeMultisig` | `walletId`, `String[2]` peer round-1 messages, `threshold` (2) | `nextKexMessage` (`MultisigxV2Rn…`) | `make_multisig(password, peers, 2)`: **the round-2 message, never an address** for a 2-of-3 |
| `nativeExchangeMultisigKeys` | `walletId`, `String[2]` peer messages | `nextKexMessage` | `exchange_multisig_keys(password, peers)`; once ready it still returns the post-kex message |
| `nativeMultisigInfo` | `walletId` | `isMultisig`, `ready` (`0`/`1`), `threshold`, `total` | `multisig(&ready, &threshold, &total)` |
| `nativeMultisigAddress` | `walletId` | `address` | `get_address_as_str()`, only when multisig and ready (`NOT_READY` otherwise) |
| `nativeWalletConnect` (v3) | `walletId`, `daemonAddress`, `caFile` (`""`: none) | none | `init(address, untrusted, TLS below)`, `set_offline(false)`; a scan start above the daemon's height is lowered to 0 (regtest); network 3 (regtest) also `allow_mismatched_daemon_version` |
| `nativeWalletRefresh` (v3) | `walletId` | none | `refresh(false, 0, …, max_blocks = 5000)` (pool included); a scan that hit the cap is `DAEMON_UNAVAILABLE` "still scanning" (retried, never a partial balance); any failure `DAEMON_UNAVAILABLE` |
| `nativeWalletBalance` (v3) | `walletId` | `balance`, `unlocked`, `outputCount`, `chainHeight` | `balance(0)`, `unlocked_balance(0)`, `get_num_transfer_details()`, `get_blockchain_current_height()` (local) |
| `nativeIncomingTransfers` (v3) | `walletId` | `count`, then `txHash`, `amount`, `confirmations`, `unlocked`, `height` (`""` in the pool) per tx | `get_payments` + `get_unconfirmed_payments` of account 0, summed per tx, `is_transfer_unlocked` |
| `nativeExportMultisigInfo` (v3) | `walletId` | `hex` | `export_multisig()` |
| `nativeImportMultisigInfos` (v3) | `walletId`, `String[1..2]` hex | `outputsUpdated` | `import_multisig(blobs)` (then refresh); refused: `BAD_MULTISIG_INFO` |
| `nativeBuildMultisigTx` (v3) | `walletId`, `String[]` addresses, `long[]` amounts, `int[]` fee-bearer positions | `txSetHex`, `txKeyHex` (`""` if none), `fee` | `create_transactions_2(dsts, adjust_mixin(0), adjust_priority(0), {}, 0, {}, subtract)`, exactly 1 tx, `save_multisig_tx` |
| `nativeDescribeMultisigTxSet` | `walletId`, `unsignedTxHex` | `"1"`, `fee`, `unlockTime`, `changeAmount`, `inputSum`, then `address`, `amount` per destination | `load_multisig_tx` + `describeSet` (below); refused: `BAD_TX_SET` |
| `nativeSignMultisigTxHex` | `walletId`, `escrowAddress`, `unsignedTxHex`, `String[]` payout addresses, `long[]` amounts, `long` fee | `signedTxHex`, `txHash` | wallet address == `escrowAddress`, `load_multisig_tx` + `describeSet` again, no change, unlock 0, no paid `splitted_dsts` entry at `change_dts.addr`, fee == `fee`, inputs == payouts + `fee`, destinations == the payouts (multiset), then `sign_multisig_tx` + `save_multisig_tx`; `BAD_TX_SET` / `SIGN_REFUSED` |
| `nativeSubmitMultisigTxHex` (v3) | `walletId`, `signedTxHex` | `txHash` | `load_multisig_tx`, signers >= 2, exactly 1 tx, `commit_tx`; `TX_REJECTED` / `DAEMON_UNAVAILABLE` |
| `nativeFeeEstimate` (v3) | `walletId` | `fee`, `normalFee` (`""` if absent), `quantizationMask` | monerod json_rpc `get_fee_estimate` (10 grace blocks) via `invoke_http_json_rpc` |
| `nativeTxStatus` (v3) | `walletId`, `txHash` | `none`/`pool`/`block`, `height` | monerod `/gettransactions`, read as the web's `txPlaceOf` (anything else `DAEMON_UNAVAILABLE`) |
| `nativeSpentBy` (v3) | `walletId`, `txHash` | `0`/`1` | a confirmed outgoing tx of account 0 (`get_payments_out`) |
| `nativeOutgoingTransfers` (v4) | `walletId` | `count`, then `txHash`, `height` (`""` in the pool), `spentAtomic`, `feeAtomic` (`""` if unknown) per tx | `get_payments_out` + `get_unconfirmed_payments_out` (failed ones left out) of account 0; spent = `m_amount_in - m_change`, fee = `m_amount_in - m_amount_out` (as `wallet_rpc_server` `fill_transfer_entry`); local |
| `nativeTxKey` (v4) | `walletId`, `txHash` | `txKeyHex` (`""` when none) | `get_tx_key(txid, key, additional)`: main key, then each additional key, as hex. A secret: answered without an unwiped native copy |
| `nativeCheckTxKey` (v4) | `walletId`, `txHash`, `txKeyHex`, `String[1..16]` addresses | `inPool`, `feeAtomic`, then `received` per address | monerod `/gettransactions` (pruned, as wallet2's `check_tx_key_helper`), the tx parsed and its hash computed from the data (wallet2's `get_pruned_tx`, v2 txs only), then `check_tx_key_helper(tx, derivation, additional, address, received)` per address; `BAD_ARGUMENT` / `TX_NOT_FOUND` / `DAEMON_UNAVAILABLE` |
| `nativeDaemonInfo` (v5) | `walletId` | `nettype`, `mainnet`, `testnet`, `stagenet` (`0`/`1`) | monerod `/get_info` via `invoke_http_json` (allowed by X2F's node proxy); offline or no OK answer: `DAEMON_UNAVAILABLE`. Kotlin (`NativeMultisigSession.connect`) calls it right after `nativeWalletConnect` and refuses (`unsupported`, the wallet stays unconnected) unless `nettype` and all three flags name the wallet's network (`fakechain` for regtest), then calls `nativeWalletDisconnect` |
| `nativeWalletDisconnect` (v6) | `walletId` | none | `set_offline(true)`: called by Kotlin when the network check refuses (or cannot read) the daemon, so the wallet no longer points at it; every daemon call then answers `DAEMON_UNAVAILABLE` until the next `nativeWalletConnect` |

**`describeSet` (what a tx set pays, never trusting it).** Exactly one tx; its inputs are distinct unspent outputs
of this wallet (wallet2's transfer indices, as `sign_multisig_tx` itself assumes), each source bound one-to-one to
one of them by key image (`sources[].multisig_kLRki.ki` == the output's `m_key_image`; wallet2 keeps `sources` in
pick order and permutes `selected_transfers` into the tx's input order, so they are matched by key image, not by
index) with the amount this wallet holds there; fee = inputs - outputs and equals both the set's `fee` and the tx's
`rct_signatures.txnFee`; each `splitted_dsts` entry is reported on its own (never merged, so a duplicate shows),
except a last entry equal to `change_dts` (the change, or wallet2's zero-amount dummy for a one-output tx), reported
as `changeAmount`. **No reported destination may have `change_dts.addr`:** wallet2 derives every output to that
address as change, with the escrow's own view key (`multisig_tx_builder_ringct` `compute_keys_for_destinations` →
`generate_output_ephemeral_keys`: `dst_entr.addr == *change_addr` uses `a*R`), so a builder that sets
`change_dts = {payee address, 0}` would pay a payee an output it never sees. Honest change addresses are this
wallet's own (change > 0), the all-zero address (no change, 2+ outputs) or a random dummy (no change, 1 output).
Addresses are rendered for the wallet's network (`get_account_address_as_str`). `sign_multisig_tx` rebuilds the
tx from that same construction data, so what was described is what is signed.

**Bounds.** Tx sets (unsigned and signed) at most 4 MiB of hex, multisig infos at most 2 MiB, strictly lower-case
hex, checked in Kotlin (with the wallet2 magic prefix) before the call and again in C++.

**Daemon.** Wallets stay offline through setup. `NativeMoneroWalletEngine(daemonUri = …)` gives each session a
monerod (`http(s)://host[:port]`, no credentials) that it connects on first use; with no `daemonUri` (the app's
current wiring: no Monero daemon is configured anywhere yet) every daemon-backed settlement call refuses with
`unsupported` before any native call. `selectEscrowWalletEngine(nativeDaemonUri = …, nativeDaemonCaFile = …)`
passes it through.

**TLS.** Never autodetected (epee's autodetect falls back to plain text when the handshake fails). `https://` is
`ssl_support_t::e_ssl_support_enabled` with `ssl_verification_t::system_ca`: the chain must verify against the CAs
and the host name is checked (RFC 2818). `http://` (`e_ssl_support_disabled`) is accepted only for a loopback host
(`localhost`, or `127.0.0.0/8` as a canonical dotted quad: four decimal octets 0 to 255 with no leading zeros,
which C++ checks with `inet_pton` and requires to print back unchanged; `127.999.0.1` or `127.08.0.1` are not IPv4
literals and would go to DNS. Written without a trailing dot: `localhost.` skips the hosts file and goes to
DNS). Host names are compared case-insensitively, and ports must be 1 to 65535. A `.onion` host (in any case, with
or without trailing dots) is refused over either scheme: no SOCKS proxy is wired, so wallet2
would give the name to the system resolver. wallet2 is given the address rebuilt from exactly what was checked
(`scheme://host[:port]`, host lower-cased). Anything else is refused in Kotlin (`isDaemonAddress`,
`unsupported`) and again in C++ (`daemonTransport`, `BAD_ARGUMENT`). An Android build of OpenSSL has no CA store, so
`daemonCaFile` must name a PEM CA bundle (exported to `SSL_CERT_FILE`, which `set_default_verify_paths` reads; it is
written only when it changes, under the native lock, because `setenv` races a concurrent `getenv`); with
none every https handshake fails, closed. Writing that bundle (e.g. from `AndroidCAStore`) is not done here.

**The wallet thread (I15).** Every native call runs on one process-wide thread (`onNativeWalletLane`, a
single-thread executor); the caller only waits for it. wallet2 cannot be interrupted (a hung daemon holds a call
for `rpc_timeout`, 3.5 min, a `static constexpr`), so a caller that is cancelled or times out (the party's
`daemonTimeoutMs`, 20 s) returns at once while the call finishes on the thread, and a call still queued when its
caller goes away never runs; a caller cancelled meanwhile never gets the result (as with `withContext`). A close
is queued (`queueOnNativeWalletLane`) and always runs; its caller waits at most `NATIVE_CLOSE_WAIT_MS` (20 s) of real
time. A create/open is queued the same way and never cancelled once queued: the engine waits for it (bounded, else
`WALLET_BUSY`), so a caller cancelled during it never gets the session and returns only after the close of that
wallet ran (or its bound expired), and the call itself wipes the password/keys/cache buffers it was given. A refresh scans at most 5000 blocks per call.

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
| `DAEMON_UNAVAILABLE` (v3) | no daemon connected, no answer, refresh failed | `EscrowEngineException("daemon-unavailable")` (at build: `not-ready`) |
| `BAD_TX_SET`, `SIGN_REFUSED` (v3) | a set that does not decode / add up / match; wallet2 refused to sign | `EscrowEngineException("payout-mismatch")` (nothing signed) |
| `BUILD_REFUSED` (v3) | wallet2 refused to build | `build-failed` when the message is UNBUILDABLE (`destination amount is zero`), else `not-ready` (as the web) |
| `BUILD_FAILED` (v3) | not exactly one tx, no set | `EscrowEngineException("build-failed")` |
| `WALLET_NOT_OPEN`, `BAD_ARGUMENT`, `WALLET_ERROR`, `NOT_BUILT`, `LINK_ERROR`, `NATIVE_EXCEPTION`, `MALFORMED_RESULT`, `BAD_MULTISIG_INFO`, `TX_REJECTED`, `TX_NOT_FOUND` (v4) | | `NativeMoneroException.NativeError` (`native-error:<CODE>`; the party wraps a refused import as `payout-mismatch` / `bad-spend-info`) |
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

The multisig session's own path (`NativeMultisigSession.checkRelease` / `signRelease`) goes further, as the web's
does: `ReleaseMath.checkTxSet` against the outcome (every amount exact but the fee bearers', each short by exactly
its wallet2 share), `inputSum == balance == sum(outcome)` (a full sweep, refused while any of it is locked), and the
fee bounded by `feeCeiling` over the daemon's `get_fee_estimate` (the bound of the first check is reused offline at
sign time, as the web's review M3). Only then is `CheckedTxSet` made and the C++ sign called.

### Tx-key proofs (contract v4, `MultisigChainProofs`)

The web's `MoneroMultisigSession` optional reads, so a native *builder* takes its DONE as the web's does
(`EscrowParty.keyAllows`: its own saved tx key, from `nativeBuildMultisigTx`, must prove the tx in a block pays the
outcome). wallet2 v0.18.5.1 gives a multisig proposer the real tx key (`transfer_selected_rct` sets `ptx.tx_key`, and
the co-signers rebuild the tx with it); the submitter's `commit_tx` stores it (`get_tx_key`).

- `chainHeight` is `nativeWalletBalance`'s chain height; `txHeight` is `nativeTxStatus`'s block height (no new calls).
- `txKeyPays` (Kotlin) refuses before any native call a hash that is not 64 lower-case hex, a key that is not 1 to 17
  chunks of 64 lower-case hex each a reduced non-zero scalar (`ReleaseMath.isTxKey`, the web's `isTxKey`;
  `generate_key_derivation` asserts a reduced key), 0 or more than 16 addresses or one that is not 1 to 120 base58
  characters, and a negative or above-2^64 known fee. C++ checks the same again, parses each address for the
  wallet's network, and refuses additional keys unless there is exactly one per output (`check_tx_key_helper`
  indexes them by output). `DAEMON_UNAVAILABLE` and `TX_NOT_FOUND` are `unavailable` (the web: wallet2's "Failed to
  get transaction from daemon" covers both); every other refusal is no payment; an answer off the field contract is
  `native-malformed-result`. A key that does not fit the tx "receives" 0 (as wallet2), which the party never
  counts (`received > 0` per payout).
- A tx key is a secret: no error message carries it, C++ reads it into an `epee::wipeable_string`, wipes every
  `std::string` copy and the derivations, and answers `nativeTxKey` without leaving an unwiped copy. On the Kotlin
  side it lives only in the party state (KeystoreVault), as it did since v3's build.
- **Not ported:** `proveTx` (the moderator's: its `spendsEscrow` reads every input's ring from the daemon against
  this wallet's key images). An Android party is always a trader; `proveTx` answers null, so `proveSweep` is false.

## What is verified, and what is not

Verified in this repository's container:

- The stub build (`-Px2f.nativeMonero=true`, NDK 26.1.10909125) compiles `-Werror` for all three ABIs and
  exports exactly the 23 `Java_…` symbols `JniMoneroNativeBridge` declared (v3). For v4 the stub was rebuilt on
  the host only (`g++ -Wall -Wextra -Werror`): it exports the 26 symbols `JniMoneroNativeBridge` then declared. For
  v5 the stub was compiled `-Wall -Wextra -Werror` with the host g++ and with NDK 26.1.10909125's clang for all
  three ABIs (API 26): each exports the 27 symbols `JniMoneroNativeBridge` then declared. The `X2F_HAVE_WALLET2`
  body of `nativeDaemonInfo` was compiled against real wallet2 (v0.18.5.1, host build) and run against a
  `monerod --regtest` in review. For v6 the stub was compiled the same way (host g++ and NDK 26.1.10909125 clang,
  all three ABIs, `-Wall -Wextra -Werror`): each exports the 28 symbols `JniMoneroNativeBridge` now declares. The
  `X2F_HAVE_WALLET2` body of `nativeWalletDisconnect` (one `set_offline(true)`) was compiled against real wallet2
  (v0.18.5.1, host build, `-Wall -Wextra -Werror`; 28 bridge symbols plus the test hook) and run against a
  `monerod --regtest` in review: after a disconnect `nativeDaemonInfo` answers `DAEMON_UNAVAILABLE`
  ("no daemon connected"), a second disconnect is `OK`, `nativeWalletConnect` reconnects (`get_info` reads
  `fakechain` again), and a disconnect of a wallet that is not open answers `WALLET_NOT_OPEN`.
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

Without `-Px2f.nativeTestLibDir` that test is skipped (CI never has the library). Add `--rerun` (or
`--rerun-tasks`) when only the `.so` changed: Gradle does not track the library as a test input and otherwise
reports the tests up to date without running them.

- **v3 settlement against real wallet2 and a real `monerod --regtest`** (v0.18.5.1, host build). `Wallet2JniSettleTest`:
  three host wallets make a 2-of-3, one coinbase output is mined to the escrow (plus 70 blocks for decoys and the
  unlock), seller and buyer exchange multisig info, the seller builds a two-payout sweep, the buyer refuses a set
  checked against another outcome, a tampered set and non-hex (all `payout-mismatch`, nothing signed), the C++
  sign gate refuses forged inputs below Kotlin (see the recipe), then the buyer checks, signs and broadcasts; the tx is in the pool, then in a block, both wallets read balance 0 and `spentBy`, and a
  payee's own wallet receives exactly its payout minus the fee. v4 (same test): the seller's tx key (from build,
  equal to the one the buyer's wallet stored at submit) proves through `nativeCheckTxKey` exactly what each payee
  received and the tx's fee, another key proves 0, an unknown tx is `unavailable`, an unreduced key never reaches
  wallet2, `txHeight`/`chainHeight` agree with the chain, and the buyer's outgoing view holds the tx at its height.

### Host regtest settlement test

```
monerod --regtest --offline --fixed-difficulty 1 --data-dir <tmp> --rpc-bind-ip 127.0.0.1 --rpc-bind-port 28181 \
        --p2p-bind-port 28180 --zmq-rpc-bind-port 28182 --no-igd --non-interactive --detach
ANDROID_HOME=/opt/android-sdk gradle testDebugUnitTest -Px2f.nativeTestLibDir=<dir> \
        -Px2f.regtestDaemon=http://127.0.0.1:28181 --tests '*Wallet2JniSettleTest*' --rerun
```

A fresh regtest chain has too few outputs for a ring (`create_transactions_2`: "not enough outputs to use"); the
test pre-mines to height 300 itself through `generateblocks`. By hand:

```
curl -s http://127.0.0.1:28181/json_rpc -d '{"jsonrpc":"2.0","id":"0","method":"generateblocks","params":{"amount_of_blocks":300,"wallet_address":"<any mainnet address>"}}'
```

The library for this test is the host build above with `-DX2F_ALLOW_REGTEST -DX2F_TEST_HOOKS` added: regtest
wallets use network code 3 (`MoneroNetwork.REGTEST`), a MAINNET wallet that accepts the regtest hard forks as
wallet2's own `--regtest` makes it, and only a library built with `X2F_ALLOW_REGTEST` accepts that code (the app's
CMake build never defines it, so an app build refuses code 3 with `BAD_ARGUMENT`). `X2F_TEST_HOOKS` adds
`Wallet2TestHooks.nativeTamperTxSet`, which rewrites a set's `change_dts` or `unlock_time` and re-encrypts it, so the
test can show the C++ sign gate refusing forged sets on its own (`BAD_TX_SET`): destinations that differ from the
hex, another escrow's wallet, another fee, `change_dts` at a payee (B1), a change amount, an unlock time.
(`ninja -C monero/build/host daemon` builds monerod from the same tree.)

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
