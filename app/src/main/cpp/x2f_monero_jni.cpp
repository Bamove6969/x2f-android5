// JNI bridge for com.x2f.demo.core.escrow.JniMoneroNativeBridge, contract v4 (v2 + settlement + tx-key proofs).
//
// Two builds of this file:
//  - Default (-Px2f.nativeMonero=true without -Px2f.moneroDir): X2F_HAVE_WALLET2 is not defined and nothing
//    of Monero is linked. Every wallet call returns ["ERR", "NOT_BUILT", <message>] so the Kotlin engine fails
//    closed. Nothing here ever reports success, creates keys, or signs.
//  - With a monero v0.18.5.1 Android build (CMakeLists.txt, X2F_MONERO_DIR): X2F_HAVE_WALLET2 is defined and the
//    multisig session calls run tools::wallet2 directly (not the wallet2_api wrapper: only wallet2 exposes
//    get_keys_file_data / get_cache_file_data and load-from-buffer, which is what monero-ts getData() and
//    openWallet({keysData, cacheData}) use on the web side).
//
// Wire format (decoded by decodeNativeResult in MoneroNativeBridge.kt):
//   success: ["OK", field0, field1, ...]
//   failure: ["ERR", code, message]
//
// Contract v2 rules (see app/src/main/cpp/README.md):
//  - The first argument of every multisig call is a wallet id from nativeWalletCreate / nativeWalletOpen. The
//    wallet and its password live only in this process's memory until nativeWalletClose. Nothing is written to
//    disk: wallet2 is always given the empty wallet path, and nativeWalletSave returns wallet2's encrypted
//    buffers for Kotlin to keep inside the KeystoreVault-sealed party state.
//  - Passwords arrive as byte[] (Kotlin wipes its copy after the call); they are copied into an
//    epee::wipeable_string and the temporary buffer is wiped.
//  - No C++ exception ever crosses JNI: every entry point catches everything.
//  - Error codes: BAD_MULTISIG, NOT_READY, BAD_SAVED_SESSION, WALLET_NOT_OPEN, BAD_ARGUMENT, WALLET_ERROR,
//    NOT_BUILT, and for the v3 settlement calls DAEMON_UNAVAILABLE, BAD_MULTISIG_INFO, BAD_TX_SET, BUILD_REFUSED,
//    BUILD_FAILED, SIGN_REFUSED, TX_REJECTED (mapped in Kotlin by nativeSessionError and NativeMultisigSession).
//  - v3: a wallet is offline until nativeWalletConnect gives it a daemon (setup never needs one). Settlement runs
//    only on a finished 2-of-3 wallet. Every hex argument is bounded and strictly lower-case hex before wallet2
//    sees it. A tx set is signed only after this file decoded it again and matched it to the payouts Kotlin
//    checked (see nativeSignMultisigTxHex).
//  - v4: the tx-key proof reads (nativeOutgoingTransfers, nativeTxKey, nativeCheckTxKey). A tx secret key is a
//    secret: it is never part of an error message, and every native copy of it is wiped or scrubbed (secret_key).
//  - v5: nativeDaemonInfo (monerod /get_info), which Kotlin checks against the wallet's network at every connect.
//  - v6: nativeWalletDisconnect (set_offline(true)), which Kotlin calls when that check refuses the daemon.

#include <jni.h>

#include <string>
#include <vector>

#ifdef X2F_HAVE_WALLET2
#include <arpa/inet.h>

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <list>
#include <stdexcept>
#include <map>
#include <memory>
#include <mutex>
#include <unordered_map>

// wallet2.h first: serialization/binary_utils.h needs the serialization declarations it pulls in.
#include "wallet/wallet2.h"

#include "memwipe.h"
extern "C" {
#include "crypto/crypto-ops.h"  // sc_check, sc_isnonzero (already declared through wallet2.h; #pragma once)
}
#include "multisig/multisig_kex_msg.h"
#include "serialization/binary_utils.h"
#include "string_tools.h"
#include "wipeable_string.h"
#endif

namespace {

// Must equal JniMoneroNativeBridge.CONTRACT_VERSION in Kotlin.
constexpr jint X2F_MONERO_CONTRACT_VERSION = 7;

constexpr const char* kNotBuiltMessage =
    "x2f_monero was built without wallet2; native Monero escrow is unavailable in this build";

// Every field goes through NewStringUTF, which takes modified UTF-8: keep it to printable ASCII so a wallet2
// error message can never make the JVM abort.
std::string asciiOnly(const std::string& in) {
    std::string out;
    out.reserve(in.size());
    for (unsigned char c : in) out.push_back(c >= 0x20 && c < 0x7f ? static_cast<char>(c) : '?');
    if (out.size() > 200) out.resize(200);
    return out;
}

jobjectArray makeResult(JNIEnv* env, const std::vector<std::string>& parts) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(parts.size()), stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (result == nullptr) return nullptr;
    for (size_t i = 0; i < parts.size(); ++i) {
        jstring s = env->NewStringUTF(parts[i].c_str());
        if (s == nullptr) return nullptr;
        env->SetObjectArrayElement(result, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return result;
}

jobjectArray err(JNIEnv* env, const char* code, const std::string& message) {
    return makeResult(env, {"ERR", code, asciiOnly(message)});
}

[[maybe_unused]] jobjectArray notBuilt(JNIEnv* env) { return err(env, "NOT_BUILT", kNotBuiltMessage); }

#ifdef X2F_HAVE_WALLET2

jobjectArray ok(JNIEnv* env, std::vector<std::string> fields) {
    fields.insert(fields.begin(), "OK");
    return makeResult(env, fields);
}

// A JNI call that failed may leave a Java exception pending (OutOfMemoryError); no further JNI call (building
// the ["ERR", ...] answer) is allowed while it is, so it is cleared and the call answers BAD_ARGUMENT instead.
bool clearPending(JNIEnv* env) {
    if (!env->ExceptionCheck()) return false;
    env->ExceptionClear();
    return true;
}

bool readString(JNIEnv* env, jstring s, std::string& out) {
    if (s == nullptr) return false;
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (chars == nullptr) {
        clearPending(env);
        return false;
    }
    out.assign(chars);
    env->ReleaseStringUTFChars(s, chars);
    return true;
}

bool readStrings(JNIEnv* env, jobjectArray arr, std::vector<std::string>& out) {
    if (arr == nullptr) return false;
    const jsize n = env->GetArrayLength(arr);
    out.clear();
    for (jsize i = 0; i < n; ++i) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        if (clearPending(env)) return false;
        std::string value;
        const bool good = readString(env, s, value);
        if (s != nullptr) env->DeleteLocalRef(s);
        if (!good) return false;
        out.push_back(std::move(value));
    }
    return true;
}

// Copies a Java byte[] into out, through a buffer that is wiped before it is freed.
template <typename Out>
bool readBytes(JNIEnv* env, jbyteArray arr, Out& out) {
    if (arr == nullptr) return false;
    const jsize n = env->GetArrayLength(arr);
    std::vector<char> tmp(static_cast<size_t>(n));
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte*>(tmp.data()));
    if (clearPending(env)) {
        memwipe(tmp.data(), tmp.size());
        return false;
    }
    out = Out(tmp.data(), tmp.size());
    memwipe(tmp.data(), tmp.size());
    return true;
}

std::string toHex(const std::string& bytes) {
    static const char* digits = "0123456789abcdef";
    std::string out;
    out.reserve(bytes.size() * 2);
    for (unsigned char c : bytes) {
        out.push_back(digits[c >> 4]);
        out.push_back(digits[c & 0x0f]);
    }
    return out;
}

void wipe(std::string& s) {
    if (!s.empty()) memwipe(&s[0], s.size());
    s.clear();
}

// Appends the hex of a POD (a secret key) to out, which the caller reserve()d for it: no reallocation leaves an
// unwiped copy behind, and no temporary string holds it (as pod_to_hex's would).
template <typename T>
void appendPodHex(std::string& out, const T& pod) {
    static const char* digits = "0123456789abcdef";
    const unsigned char* p = reinterpret_cast<const unsigned char*>(&pod);
    for (size_t i = 0; i < sizeof(T); ++i) {
        out.push_back(digits[p[i] >> 4]);
        out.push_back(digits[p[i] & 0x0f]);
    }
}

// Wipes a secret string however its scope ends (an exception included).
struct WipeOnExit {
    std::string& s;
    ~WipeOnExit() { wipe(s); }
};

bool networkOf(jint code, cryptonote::network_type& out) {
    switch (code) {
        case 0: out = cryptonote::MAINNET; return true;
        case 2: out = cryptonote::STAGENET; return true;
#ifdef X2F_ALLOW_REGTEST
        // v3, host test builds only (-DX2F_ALLOW_REGTEST; CMakeLists.txt never defines it, so an app build refuses
        // code 3 as BAD_ARGUMENT): regtest (monerod --regtest), a MAINNET wallet as wallet2's own --regtest makes it
        // (Session::regtest).
        case 3: out = cryptonote::MAINNET; return true;
#endif
        default: return false;
    }
}

constexpr std::uint32_t kThreshold = 2;
constexpr size_t kPeers = 2;  // 2-of-3: the two other signers

struct Session {
    std::unique_ptr<tools::wallet2> wallet;
    epee::wipeable_string password;
    bool regtest = false;  // network code 3: accepts a daemon whose hard forks all start at height 1
};

std::mutex g_lock;  // one wallet call at a time (Kotlin also serialises on one lane, invariant I15)
std::map<std::string, std::unique_ptr<Session>> g_sessions;

Session* find(const std::string& id) {
    auto it = g_sessions.find(id);
    return it == g_sessions.end() ? nullptr : it->second.get();
}

// A wallet held in memory only. unattended=true as monero-cpp does: wallet2 then keeps the keys decrypted in
// process memory (never on disk) and does not ask for the password per action; the password still seals every
// keys buffer that leaves (get_keys_file_data). Offline: setup needs no daemon.
std::unique_ptr<tools::wallet2> newWallet(cryptonote::network_type nettype) {
    std::unique_ptr<tools::wallet2> w(new tools::wallet2(nettype, 1, true));
    w->set_offline(true);
    return w;
}

template <typename F>
jobjectArray guarded(JNIEnv* env, F&& body) {
    try {
        std::lock_guard<std::mutex> lock(g_lock);
        return body();
    } catch (const std::exception& e) {
        return err(env, "WALLET_ERROR", e.what());
    } catch (...) {
        return err(env, "WALLET_ERROR", "unknown native error");
    }
}

template <typename F>
jobjectArray withSession(JNIEnv* env, jstring walletId, F&& body) {
    return guarded(env, [&]() -> jobjectArray {
        std::string id;
        if (!readString(env, walletId, id) || id.empty()) return err(env, "BAD_ARGUMENT", "wallet id");
        Session* s = find(id);
        if (s == nullptr) return err(env, "WALLET_NOT_OPEN", "no wallet is open under that id");
        return body(*s);
    });
}

#endif  // X2F_HAVE_WALLET2

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeContractVersion(JNIEnv*, jclass) {
    return X2F_MONERO_CONTRACT_VERSION;
}

// ── v2 wallet lifecycle ───────────────────────────────────────────────────────────────────────

// wallet2::generate("", password): a fresh random wallet in memory. OK fields: none.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletCreate(
    JNIEnv* env, jclass, jstring walletId, jint networkType, jbyteArray password) {
#ifdef X2F_HAVE_WALLET2
    return guarded(env, [&]() -> jobjectArray {
        std::string id;
        cryptonote::network_type nettype;
        auto session = std::unique_ptr<Session>(new Session());
        if (!readString(env, walletId, id) || id.empty() || find(id) != nullptr) return err(env, "BAD_ARGUMENT", "wallet id");
        if (!networkOf(networkType, nettype)) return err(env, "BAD_ARGUMENT", "network");
        session->regtest = networkType == 3;
        if (!readBytes(env, password, session->password) || session->password.empty()) return err(env, "BAD_ARGUMENT", "password");
        session->wallet = newWallet(nettype);
        session->wallet->generate("", session->password);
        g_sessions[id] = std::move(session);
        return ok(env, {});
    });
#else
    (void)walletId; (void)networkType; (void)password;
    return notBuilt(env);
#endif
}

// wallet2::load("", password, keys, cache) from nativeWalletSave's buffers. OK fields: none.
// v7: an empty cache opens the wallet from its keys only (a trade restored from a backup, which never carries the
// cache: R26). wallet2::load_wallet_cache treats an empty buffer as "cache missing" and starts from the genesis
// block, so the wallet rescans from its refresh height and holds no multisig nonce from before.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletOpen(
    JNIEnv* env, jclass, jstring walletId, jint networkType, jbyteArray password, jbyteArray keysData,
    jbyteArray cacheData) {
#ifdef X2F_HAVE_WALLET2
    return guarded(env, [&]() -> jobjectArray {
        std::string id;
        cryptonote::network_type nettype;
        auto session = std::unique_ptr<Session>(new Session());
        if (!readString(env, walletId, id) || id.empty() || find(id) != nullptr) return err(env, "BAD_ARGUMENT", "wallet id");
        if (!networkOf(networkType, nettype)) return err(env, "BAD_ARGUMENT", "network");
        session->regtest = networkType == 3;
        if (!readBytes(env, password, session->password) || session->password.empty()) return err(env, "BAD_ARGUMENT", "password");
        std::string keys, cache;
        if (!readBytes(env, keysData, keys) || !readBytes(env, cacheData, cache) || keys.empty()) {
            wipe(keys);
            wipe(cache);
            return err(env, "BAD_SAVED_SESSION", "empty saved wallet keys");
        }
        session->wallet = newWallet(nettype);
        try {
            session->wallet->load("", session->password, keys, cache);
        } catch (const std::exception& e) {
            wipe(keys);
            wipe(cache);
            return err(env, "BAD_SAVED_SESSION", std::string("could not open (corrupt data or wrong password): ") + e.what());
        }
        wipe(keys);
        wipe(cache);
        g_sessions[id] = std::move(session);
        return ok(env, {});
    });
#else
    (void)walletId; (void)networkType; (void)password; (void)keysData; (void)cacheData;
    return notBuilt(env);
#endif
}

// get_keys_file_data(password, false) and get_cache_file_data(), binary-serialized, as lowercase hex.
// Both are encrypted by wallet2 (keys: chacha20 under the password; cache: under the wallet's cache key).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletSave(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        boost::optional<tools::wallet2::keys_file_data> keys = s.wallet->get_keys_file_data(s.password, false);
        boost::optional<tools::wallet2::cache_file_data> cache = s.wallet->get_cache_file_data();
        if (!keys || !cache) return err(env, "BAD_SAVED_SESSION", "wallet returned no data to save");
        std::string keysBuf, cacheBuf;
        if (!::serialization::dump_binary(keys.get(), keysBuf) || !::serialization::dump_binary(cache.get(), cacheBuf)) {
            wipe(keysBuf);
            wipe(cacheBuf);
            return err(env, "BAD_SAVED_SESSION", "could not serialize the wallet data");
        }
        jobjectArray out = ok(env, {toHex(keysBuf), toHex(cacheBuf)});
        wipe(keysBuf);
        wipe(cacheBuf);
        return out;
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletClose(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return guarded(env, [&]() -> jobjectArray {
        std::string id;
        if (!readString(env, walletId, id) || id.empty()) return err(env, "BAD_ARGUMENT", "wallet id");
        if (g_sessions.erase(id) == 0) return err(env, "WALLET_NOT_OPEN", "no wallet is open under that id");
        return ok(env, {});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// ── multisig setup (v1 names, v2 semantics: the first argument is the wallet id) ───────────────

// get_multisig_first_kex_msg(). OK fields: message ("MultisigxV2R1..."), its signer pubkey (64 hex).
// Refused once the wallet is multisig: the spend key it is derived from has been replaced by then.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativePrepareMultisig(
    JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (s.wallet->multisig()) return err(env, "BAD_MULTISIG", "This wallet is already multisig");
        const std::string message = s.wallet->get_multisig_first_kex_msg();
        const multisig::multisig_kex_msg parsed{message};
        return ok(env, {message, epee::string_tools::pod_to_hex(parsed.get_signing_pubkey())});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// make_multisig(password, peers, 2). OK fields: the next round's kex message (round 2, "MultisigxV2Rn...").
// wallet2 never gives a 2-of-3 an address here: two exchange_multisig_keys rounds follow.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeMakeMultisig(
    JNIEnv* env, jclass, jstring walletId, jobjectArray peerMultisigInfos, jint threshold) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::vector<std::string> peers;
        if (!readStrings(env, peerMultisigInfos, peers)) return err(env, "BAD_ARGUMENT", "peer messages");
        if (threshold != static_cast<jint>(kThreshold) || peers.size() != kPeers) {
            return err(env, "BAD_MULTISIG", "expected 2 peers and threshold 2");
        }
        if (s.wallet->multisig()) return err(env, "BAD_MULTISIG", "This wallet is already multisig");
        try {
            return ok(env, {s.wallet->make_multisig(s.password, peers, kThreshold)});
        } catch (const std::runtime_error& e) {
            // A message that does not parse, is not round 1, or repeats a signer: wallet2 throws (CHECK_AND_ASSERT_
            // THROW_MES, tools::error::*) before the wallet changes (initialize_kex runs before any state is
            // touched). Anything else (bad_alloc, ...) is not the peers' fault: WALLET_ERROR via guarded().
            return err(env, "BAD_MULTISIG", e.what());
        } catch (const std::logic_error& e) {
            return err(env, "BAD_MULTISIG", e.what());
        }
    });
#else
    (void)walletId; (void)peerMultisigInfos; (void)threshold;
    return notBuilt(env);
#endif
}

// exchange_multisig_keys(password, peers). OK fields: the next kex message (once ready, wallet2 still returns
// the post-kex verification message).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeExchangeMultisigKeys(
    JNIEnv* env, jclass, jstring walletId, jobjectArray peerKexMessages) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::vector<std::string> peers;
        if (!readStrings(env, peerKexMessages, peers)) return err(env, "BAD_ARGUMENT", "peer messages");
        bool ready = false;
        if (!s.wallet->multisig(&ready) || ready) return err(env, "BAD_MULTISIG", "not in a kex round");
        // Never zero messages: wallet2 then just repeats the post-kex message (its "KLUDGE" early return).
        if (peers.size() != kPeers) return err(env, "BAD_MULTISIG", "expected 2 peers");
        try {
            return ok(env, {s.wallet->exchange_multisig_keys(s.password, peers, false)});
        } catch (const std::runtime_error& e) {
            // kex_update refuses messages of another round, from unknown signers, or too few signers. Other
            // exceptions are WALLET_ERROR (guarded()).
            return err(env, "BAD_MULTISIG", e.what());
        } catch (const std::logic_error& e) {
            return err(env, "BAD_MULTISIG", e.what());
        }
    });
#else
    (void)walletId; (void)peerKexMessages;
    return notBuilt(env);
#endif
}

// multisig(&ready, &threshold, &total). OK fields: isMultisig, ready ("0"/"1"), threshold, total.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeMultisigInfo(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        bool ready = false;
        std::uint32_t threshold = 0, total = 0;
        if (!s.wallet->multisig(&ready, &threshold, &total)) return ok(env, {"0", "0", "0", "0"});
        return ok(env, {"1", ready ? "1" : "0", std::to_string(threshold), std::to_string(total)});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// The primary address, only of a finished multisig wallet (Kotlin also checks the 2-of-3 shape first).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeMultisigAddress(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        bool ready = false;
        if (!s.wallet->multisig(&ready) || !ready) return err(env, "NOT_READY", "not a finished multisig wallet");
        return ok(env, {s.wallet->get_address_as_str()});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

}  // extern "C"

// ── contract v3: settlement (export/import, build, describe, sign, submit, and the daemon reads) ──────────────
//
// The tx-set calls never trust the set: nativeDescribeMultisigTxSet reports what wallet2 decodes from the exact
// hex (its construction data, cross-checked against the tx's own fee and this wallet's outputs), Kotlin checks
// that against the outcome, and nativeSignMultisigTxHex decodes the same hex AGAIN here and refuses unless its
// destinations equal the payouts Kotlin passed, before wallet2 signs that exact set.

#ifdef X2F_HAVE_WALLET2
namespace {

constexpr size_t kMaxTxSetHex = 4u * 1024u * 1024u;       // MAX_TX_SET_HEX in NativeMultisigSession.kt
constexpr size_t kMaxMultisigInfoHex = 2u * 1024u * 1024u;  // MAX_MULTISIG_INFO_HEX
constexpr size_t kMaxDaemonAddress = 256;
constexpr size_t kMaxIncoming = 1000;
constexpr size_t kMaxOutgoing = 1000;
constexpr size_t kMaxTxOutputs = 16;      // MAX_OUTPUTS in NativeMultisigSession.kt (a tx has at most 16 outputs)
constexpr size_t kMaxAddressChars = 120;  // MAX_ADDRESS_CHARS
constexpr std::uint64_t kMaxRefreshBlocks = 5000;  // per nativeWalletRefresh call

bool isOnion(const std::string& host) {
    return host.size() >= 6 && host.compare(host.size() - 6, 6, ".onion") == 0;
}

// "localhost", or an address in 127.0.0.0/8 written as a canonical dotted quad (four decimal octets 0..255, no
// leading zeros). Anything inet_pton does not take as an IPv4 literal (127.999.0.1, 127.08.0.1) would reach DNS
// through wallet2's resolver, so it is refused; and the literal must print back as itself, so what is checked here is
// exactly what wallet2 parses.
bool isLoopback(const std::string& host) {
    if (host == "localhost") return true;
    in_addr parsed{};
    if (inet_pton(AF_INET, host.c_str(), &parsed) != 1) return false;
    char back[INET_ADDRSTRLEN] = {};
    if (inet_ntop(AF_INET, &parsed, back, sizeof back) == nullptr || host != back) return false;
    return (ntohl(parsed.s_addr) >> 24) == 127;
}

// http(s)://host[:port][/] (isDaemonAddress in NativeMultisigSession.kt). https sets https; http only for a
// loopback host. A .onion host is refused either way: no SOCKS proxy is wired (wallet2 would resolve it through
// the system resolver, which leaks the name and fails). Anything else is refused. canonical is the address wallet2
// gets, rebuilt from exactly what was checked: scheme://host[:port] with the host lower-cased.
bool daemonTransport(const std::string& address, bool& https, std::string& canonical) {
    std::string rest;
    if (address.compare(0, 8, "https://") == 0) {
        https = true;
        rest = address.substr(8);
    } else if (address.compare(0, 7, "http://") == 0) {
        https = false;
        rest = address.substr(7);
    } else {
        return false;
    }
    if (!rest.empty() && rest.back() == '/') rest.pop_back();
    std::string host = rest, port;
    const size_t colon = rest.rfind(':');
    if (colon != std::string::npos) {
        port = rest.substr(colon + 1);
        if (port.empty() || port.size() > 5 || !std::all_of(port.begin(), port.end(), [](char c) { return c >= '0' && c <= '9'; })) return false;
        const unsigned long number = std::stoul(port);
        if (number == 0 || number > 65535) return false;
        host = rest.substr(0, colon);
    }
    if (host.empty()) return false;
    for (char& c : host) {
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-')) return false;
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');  // DNS names are case-insensitive
    }
    // wallet2 gets the name as written, so the trailing (root) dot is stripped only to refuse .onion in any spelling;
    // the http loopback allowance takes only a name without it ("localhost." skips the hosts file and goes to DNS,
    // which could answer with a remote host).
    std::string rooted = host;
    while (!rooted.empty() && rooted.back() == '.') rooted.pop_back();  // "x.onion." is x.onion
    if (rooted.empty() || rooted == "onion" || isOnion(rooted)) return false;
    if (!https && !isLoopback(host)) return false;
    canonical = (https ? "https://" : "http://") + host + (port.empty() ? "" : ":" + port);
    return true;
}

bool readyTwoOfThree(Session& s) {
    bool ready = false;
    std::uint32_t threshold = 0, total = 0;
    return s.wallet->multisig(&ready, &threshold, &total) && ready && threshold == kThreshold && total == kThreshold + 1;
}

// Lower-case hex of at most maxHex characters, decoded into out. Anything else is refused.
bool fromHex(const std::string& hex, size_t maxHex, std::string& out) {
    if (hex.empty() || hex.size() % 2 != 0 || hex.size() > maxHex) return false;
    for (char c : hex) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return epee::string_tools::parse_hexstr_to_binbuff(hex, out);
}

bool isHashHex(const std::string& hex) {
    if (hex.size() != 64) return false;
    for (char c : hex) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

bool addU64(std::uint64_t a, std::uint64_t b, std::uint64_t& out) {
    if (a > UINT64_MAX - b) return false;
    out = a + b;
    return true;
}

struct Described {
    std::uint64_t fee = 0, unlockTime = 0, change = 0, inputSum = 0;
    std::vector<std::pair<std::string, std::uint64_t>> dests;
};

// What one multisig tx set pays, decoded by wallet2 (load_multisig_tx: decrypted with the shared view key and
// parsed), from the construction data the signers rebuild the tx from (sign_multisig_tx refuses a tx that does not
// match it). Exactly one tx. The inputs must be outputs of this wallet (wallet2 indexes them in its own transfers)
// that are unspent, and their amounts as this wallet knows them must be what the set claims. Every destination is
// reported on its own (never merged), the change entry apart; the fee is inputs - outputs and must equal both the
// set's own fee and the tx's rct fee. Returns an empty string, or why the set is refused.
std::string describeSet(Session& s, const tools::wallet2::multisig_tx_set& set, Described& d) {
    if (set.m_ptx.size() != 1) return "expected 1 transaction, got " + std::to_string(set.m_ptx.size());
    const tools::wallet2::pending_tx& ptx = set.m_ptx[0];
    const tools::wallet2::tx_construction_data& cd = ptx.construction_data;
    if (cd.sources.empty() || cd.splitted_dsts.empty()) return "no inputs or no outputs";
    std::uint64_t claimed = 0;
    for (const auto& src : cd.sources) {
        if (!addU64(claimed, src.amount, claimed)) return "input amounts overflow";
    }
    // Each input is bound to one distinct output of this wallet by its key image (wallet2 puts the key image of
    // selected_transfers' output in sources[].multisig_kLRki.ki; sources keep the order they were picked in while
    // selected_transfers is permuted into the tx's input order, so the two are matched by key image, not index),
    // and the amount the set claims for it must be the amount this wallet holds there.
    if (cd.selected_transfers.size() != cd.sources.size()) return "inputs differ from this wallet's outputs";
    std::unordered_map<crypto::key_image, std::uint64_t> owned;
    for (size_t idx : cd.selected_transfers) {
        if (idx >= s.wallet->get_num_transfer_details()) return "an input is not an output of this wallet";
        const tools::wallet2::transfer_details& td = s.wallet->get_transfer_details(idx);
        if (td.m_spent) return "an input is already spent";
        if (!owned.emplace(td.m_key_image, td.amount()).second) return "an output of this wallet is spent twice";
    }
    for (const auto& src : cd.sources) {
        const auto it = owned.find(rct::rct2ki(src.multisig_kLRki.ki));
        if (it == owned.end() || it->second != src.amount) return "inputs differ from this wallet's outputs";
        owned.erase(it);
    }
    std::uint64_t out = 0;
    for (const auto& dst : cd.splitted_dsts) {
        if (!addU64(out, dst.amount, out)) return "output amounts overflow";
    }
    if (out > claimed) return "outputs exceed inputs";
    const std::uint64_t fee = claimed - out;
    if (ptx.fee != fee) return "the set's fee differs from inputs - outputs";
    if (ptx.tx.version < 2 || ptx.tx.rct_signatures.txnFee != fee) return "the tx's fee differs from inputs - outputs";
    // splitted_dsts ends with the change entry when there is change, or with a zero-amount dummy to this wallet when
    // the tx has one destination (transfer_selected_rct): only that last entry is taken as change.
    size_t n = cd.splitted_dsts.size();
    const auto& last = cd.splitted_dsts.back();
    if (n > 1 && last.addr == cd.change_dts.addr && last.amount == cd.change_dts.amount &&
        last.is_subaddress == cd.change_dts.is_subaddress) {
        --n;
    }
    // wallet2 derives every output whose address equals change_dts.addr as change, with the escrow's own view key
    // (multisig_tx_builder_ringct compute_keys_for_destinations -> generate_output_ephemeral_keys): the payee would
    // never see it. So no reported destination may share the change address. The honest change addresses are this
    // wallet's own (change > 0), the all-zero address (no change, 2+ destinations) or a random dummy (no change,
    // 1 destination); only the stripped last entry above may carry it.
    for (size_t i = 0; i < n; ++i) {
        if (cd.splitted_dsts[i].addr == cd.change_dts.addr) return "a destination is the change address";
    }
    d.fee = fee;
    d.unlockTime = cd.unlock_time;
    d.change = cd.change_dts.amount;
    d.inputSum = claimed;
    d.dests.clear();
    for (size_t i = 0; i < n; ++i) {
        const auto& dst = cd.splitted_dsts[i];
        d.dests.emplace_back(cryptonote::get_account_address_as_str(s.wallet->nettype(), dst.is_subaddress, dst.addr), dst.amount);
    }
    return std::string();
}

// The daemon error classes of wallet2 (no answer, busy, refused RPC, a failed block/outs fetch).
template <typename F>
jobjectArray daemonGuard(JNIEnv* env, const char* failCode, F&& body) {
    try {
        return body();
    } catch (const tools::error::wallet_rpc_error& e) {
        return err(env, "DAEMON_UNAVAILABLE", e.what());
    } catch (const tools::error::refresh_error& e) {
        return err(env, "DAEMON_UNAVAILABLE", e.what());
    } catch (const tools::error::get_outs_error& e) {
        return err(env, "DAEMON_UNAVAILABLE", e.what());
    } catch (const std::exception& e) {
        return err(env, failCode, e.what());
    }
}

// ["OK", secret] built without leaving an unwiped copy of secret behind (an initializer list would copy it twice);
// secret is wiped too.
jobjectArray okSecret(JNIEnv* env, std::string& secret) {
    std::vector<std::string> parts(2);
    parts[0] = "OK";
    parts[1].swap(secret);
    jobjectArray out = makeResult(env, parts);
    wipe(parts[1]);
    return out;
}

// A scalar as the tx-key check takes it: reduced (generate_key_derivation asserts it) and non-zero.
bool isTxScalar(const crypto::secret_key& k) {
    const unsigned char* bytes = reinterpret_cast<const unsigned char*>(k.data);
    return sc_check(bytes) == 0 && sc_isnonzero(bytes) != 0;
}

// wallet2's get_pruned_tx (file-local in wallet2.cpp), stricter: the tx of one /gettransactions entry, parsed, with
// its hash computed from the data (a whole tx, or the pruned base + the prunable hash of a v2 tx); never the hash the
// daemon claims. False for anything else (v1 txs included: their pruned hash cannot be computed).
bool txOfEntry(const cryptonote::COMMAND_RPC_GET_TRANSACTIONS::entry& e, cryptonote::transaction& tx, crypto::hash& hash) {
    cryptonote::blobdata bd;
    if (!e.as_hex.empty() || (!e.pruned_as_hex.empty() && !e.prunable_as_hex.empty())) {
        if (!epee::string_tools::parse_hexstr_to_binbuff(e.as_hex.empty() ? e.pruned_as_hex + e.prunable_as_hex : e.as_hex, bd)) return false;
        if (!cryptonote::parse_and_validate_tx_from_blob(bd, tx)) return false;
        hash = cryptonote::get_transaction_hash(tx);
        return true;
    }
    if (e.pruned_as_hex.empty() || e.prunable_hash.empty()) return false;
    crypto::hash ph;
    if (!epee::string_tools::hex_to_pod(e.prunable_hash, ph)) return false;
    if (!epee::string_tools::parse_hexstr_to_binbuff(e.pruned_as_hex, bd) || bd.empty() || bd[0] <= 1) return false;
    if (!cryptonote::parse_and_validate_tx_base_from_blob(bd, tx)) return false;
    return cryptonote::get_pruned_transaction_hash(tx, ph, hash);
}

}  // namespace
#endif  // X2F_HAVE_WALLET2

extern "C" {

// wallet2::init(daemonAddress, no login, no proxy, 0, untrusted, TLS as below) and set_offline(false). OK fields:
// none. A daemon that does not answer here is not an error: the calls that need it refuse (DAEMON_UNAVAILABLE).
// TLS is never autodetected (autodetect falls back to plain text when the handshake fails): https:// requires TLS
// verified against the system CAs with an RFC 2818 host name check (epee ssl_verification_t::system_ca), and
// http:// is accepted only for a loopback host; .onion is refused (no Tor proxy is wired). caFile, when not
// empty, is the PEM CA bundle OpenSSL's default verify paths read (SSL_CERT_FILE): an Android build has no OpenSSL
// CA store of its own, so without one every https daemon fails the handshake (closed).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletConnect(
    JNIEnv* env, jclass, jstring walletId, jstring daemonAddress, jstring caFile) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string address, ca;
        if (!readString(env, daemonAddress, address) || address.empty() || address.size() > kMaxDaemonAddress) {
            return err(env, "BAD_ARGUMENT", "daemon address");
        }
        if (caFile != nullptr && (!readString(env, caFile, ca) || ca.size() > kMaxDaemonAddress || (!ca.empty() && ca[0] != '/'))) {
            return err(env, "BAD_ARGUMENT", "CA file");
        }
        bool https = false;
        std::string canonical;
        if (!daemonTransport(address, https, canonical)) return err(env, "BAD_ARGUMENT", "daemon address: https, or http only to a loopback host (no .onion)");
        // Written only when it changes (in practice once per process, under g_lock): setenv is not safe against a
        // concurrent getenv on another thread, so it is not rewritten on every connect.
        if (https && !ca.empty()) {
            const char* current = std::getenv("SSL_CERT_FILE");
            if ((current == nullptr || ca != current) && setenv("SSL_CERT_FILE", ca.c_str(), 1) != 0) return err(env, "BAD_ARGUMENT", "CA file");
        }
        const epee::net_utils::ssl_options_t tls{https ? epee::net_utils::ssl_support_t::e_ssl_support_enabled
                                                       : epee::net_utils::ssl_support_t::e_ssl_support_disabled};
        if (!s.wallet->init(canonical, boost::none, "", 0, false, tls)) return err(env, "DAEMON_UNAVAILABLE", "daemon address refused");
        s.wallet->set_offline(false);
        // Regtest only (as wallet2's own --regtest, wallet2::make_basic): its hard forks all start at height 1.
        if (s.regtest) s.wallet->allow_mismatched_daemon_version(true);
        // A wallet made offline starts scanning at a height estimated from the clock (wallet2 generate). On a chain
        // shorter than that estimate (regtest) it would skip every block, so the start is lowered to 0 then. It is
        // only ever lowered (more scanning, never a missed output).
        std::string heightErr;
        const std::uint64_t height = s.wallet->get_daemon_blockchain_height(heightErr);
        if (heightErr.empty() && s.wallet->get_refresh_from_block_height() > height) s.wallet->set_refresh_from_block_height(0);
        return ok(env, {});
    });
#else
    (void)walletId; (void)daemonAddress; (void)caFile;
    return notBuilt(env);
#endif
}

// wallet2::refresh(false) (the pool included), at most kMaxRefreshBlocks blocks per call so one call holds the
// wallet lane for a bounded scan. OK fields: none, and only once the wallet reached the daemon's height: a capped
// scan is DAEMON_UNAVAILABLE ("still scanning", retried), never a partial balance. Any failure is
// DAEMON_UNAVAILABLE (retried).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletRefresh(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        std::uint64_t fetched = 0;
        bool received = false;
        try {
            s.wallet->refresh(false, 0, fetched, received, true, true, kMaxRefreshBlocks);
        } catch (const std::exception& e) {
            return err(env, "DAEMON_UNAVAILABLE", e.what());
        }
        if (fetched >= kMaxRefreshBlocks) return err(env, "DAEMON_UNAVAILABLE", "still scanning");
        return ok(env, {});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// Local reads, no daemon: balance(0), unlocked_balance(0), the number of outputs this wallet holds (spent included:
// an upper bound on a sweep's inputs), and the wallet's chain height. OK fields: those four, decimal.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletBalance(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        return ok(env, {
            std::to_string(s.wallet->balance(0, false)),
            std::to_string(s.wallet->unlocked_balance(0, false)),
            std::to_string(s.wallet->get_num_transfer_details()),
            std::to_string(s.wallet->get_blockchain_current_height()),
        });
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// Every tx paying account 0, confirmed (get_payments) and in the pool (get_unconfirmed_payments), summed per tx.
// OK fields: count, then per tx: txHash, amount, confirmations, unlocked ("0"/"1"), height ("" in the pool).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeIncomingTransfers(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        struct In { std::uint64_t amount; std::uint64_t height; std::uint64_t unlockTime; bool pool; };
        std::vector<std::pair<std::string, In>> rows;
        auto add = [&](const std::string& hash, std::uint64_t amount, std::uint64_t height, std::uint64_t unlock, bool pool) -> bool {
            for (auto& r : rows) {
                if (r.first == hash) return addU64(r.second.amount, amount, r.second.amount);
            }
            rows.push_back({hash, In{amount, height, unlock, pool}});
            return true;
        };
        std::list<std::pair<crypto::hash, tools::wallet2::payment_details>> confirmed;
        s.wallet->get_payments(confirmed, 0, (std::uint64_t)-1, boost::optional<std::uint32_t>(0));
        for (const auto& p : confirmed) {
            if (!add(epee::string_tools::pod_to_hex(p.second.m_tx_hash), p.second.m_amount, p.second.m_block_height, p.second.m_unlock_time, false)) {
                return err(env, "WALLET_ERROR", "incoming amounts overflow");
            }
        }
        std::list<std::pair<crypto::hash, tools::wallet2::pool_payment_details>> pool;
        s.wallet->get_unconfirmed_payments(pool, boost::optional<std::uint32_t>(0));
        for (const auto& p : pool) {
            if (!add(epee::string_tools::pod_to_hex(p.second.m_pd.m_tx_hash), p.second.m_pd.m_amount, 0, p.second.m_pd.m_unlock_time, true)) {
                return err(env, "WALLET_ERROR", "incoming amounts overflow");
            }
        }
        if (rows.size() > kMaxIncoming) return err(env, "WALLET_ERROR", "too many incoming transactions");
        const std::uint64_t top = s.wallet->get_blockchain_current_height();
        std::vector<std::string> fields{std::to_string(rows.size())};
        for (const auto& r : rows) {
            const bool pool = r.second.pool;
            const std::uint64_t confirmations = (!pool && top > r.second.height) ? top - r.second.height : 0;
            const bool unlocked = !pool && s.wallet->is_transfer_unlocked(r.second.unlockTime, r.second.height);
            fields.push_back(r.first);
            fields.push_back(std::to_string(r.second.amount));
            fields.push_back(std::to_string(confirmations));
            fields.push_back(unlocked ? "1" : "0");
            fields.push_back(pool ? std::string() : std::to_string(r.second.height));
        }
        return ok(env, fields);
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// export_multisig(): this signer's partial key images and fresh nonces. OK fields: hex.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeExportMultisigInfo(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        const std::string info = s.wallet->export_multisig();
        if (info.empty() || info.size() * 2 > kMaxMultisigInfoHex) return err(env, "WALLET_ERROR", "export of an unexpected size");
        return ok(env, {epee::string_tools::buff_to_hex_nodelimer(info)});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// import_multisig(peers) (wallet2 then refreshes). OK fields: the number of outputs updated. A peer info wallet2
// refuses is BAD_MULTISIG_INFO; a daemon failure DAEMON_UNAVAILABLE.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeImportMultisigInfos(
    JNIEnv* env, jclass, jstring walletId, jobjectArray infosHex) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::vector<std::string> hexes;
        if (!readStrings(env, infosHex, hexes)) return err(env, "BAD_ARGUMENT", "multisig infos");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        if (hexes.empty() || hexes.size() > kPeers) return err(env, "BAD_MULTISIG_INFO", "expected 1 or 2 multisig infos");
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        std::vector<cryptonote::blobdata> blobs;
        for (const auto& h : hexes) {
            std::string blob;
            if (!fromHex(h, kMaxMultisigInfoHex, blob)) return err(env, "BAD_MULTISIG_INFO", "a multisig info is not hex of a bounded size");
            blobs.push_back(std::move(blob));
        }
        return daemonGuard(env, "BAD_MULTISIG_INFO", [&]() -> jobjectArray {
            return ok(env, {std::to_string(s.wallet->import_multisig(blobs))});
        });
    });
#else
    (void)walletId; (void)infosHex;
    return notBuilt(env);
#endif
}

// create_transactions_2(destinations in this order, default ring, default priority, account 0, subtract the fee
// from the given positions), then save_multisig_tx. OK fields: txSetHex, txKeyHex ("" when none), fee.
// BUILD_REFUSED (wallet2 refused; the message says why, e.g. "destination amount is zero"), BUILD_FAILED (not
// exactly one tx), DAEMON_UNAVAILABLE.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeBuildMultisigTx(
    JNIEnv* env, jclass, jstring walletId, jobjectArray addresses, jlongArray amounts, jintArray subtractFeeFrom) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::vector<std::string> addrs;
        if (!readStrings(env, addresses, addrs) || amounts == nullptr || subtractFeeFrom == nullptr) return err(env, "BAD_ARGUMENT", "destinations");
        const jsize n = env->GetArrayLength(amounts);
        const jsize nSub = env->GetArrayLength(subtractFeeFrom);
        if (addrs.empty() || addrs.size() > 16 || static_cast<size_t>(n) != addrs.size() || nSub < 1 || nSub > n) {
            return err(env, "BAD_ARGUMENT", "destinations");
        }
        std::vector<jlong> amts(static_cast<size_t>(n));
        std::vector<jint> subs(static_cast<size_t>(nSub));
        env->GetLongArrayRegion(amounts, 0, n, amts.data());
        env->GetIntArrayRegion(subtractFeeFrom, 0, nSub, subs.data());
        if (clearPending(env)) return err(env, "BAD_ARGUMENT", "destinations");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        std::vector<cryptonote::tx_destination_entry> dsts;
        for (size_t i = 0; i < addrs.size(); ++i) {
            cryptonote::address_parse_info info;
            if (!cryptonote::get_account_address_from_str(info, s.wallet->nettype(), addrs[i]) || info.has_payment_id) {
                return err(env, "BAD_ARGUMENT", "a payout is not a standard address or subaddress of this network");
            }
            if (amts[i] <= 0) return err(env, "BAD_ARGUMENT", "a payout amount is not positive");
            dsts.emplace_back(addrs[i], static_cast<std::uint64_t>(amts[i]), info.address, info.is_subaddress);
        }
        tools::wallet2::unique_index_container subtract;
        for (jint i : subs) {
            if (i < 0 || i >= n || !subtract.insert(static_cast<std::uint32_t>(i)).second) return err(env, "BAD_ARGUMENT", "fee bearers");
        }
        return daemonGuard(env, "BUILD_REFUSED", [&]() -> jobjectArray {
            std::vector<tools::wallet2::pending_tx> ptxs;
            try {
                ptxs = s.wallet->create_transactions_2(dsts, s.wallet->adjust_mixin(0), s.wallet->adjust_priority(0), {}, 0, {}, subtract);
            } catch (const tools::error::zero_amount&) {
                return err(env, "BUILD_REFUSED", "destination amount is zero");
            }
            if (ptxs.size() != 1) return err(env, "BUILD_FAILED", "expected 1 transaction, got " + std::to_string(ptxs.size()));
            const tools::wallet2::pending_tx& ptx = ptxs[0];
            std::string txKey;
            WipeOnExit keyWiped{txKey};
            if (ptx.tx_key != crypto::null_skey) {
                txKey.reserve(64 * (1 + ptx.additional_tx_keys.size()));
                appendPodHex(txKey, unwrap(unwrap(ptx.tx_key)));
                for (const auto& k : ptx.additional_tx_keys) appendPodHex(txKey, unwrap(unwrap(k)));
            }
            const std::uint64_t fee = ptx.fee;
            const std::string set = s.wallet->save_multisig_tx(ptxs);
            if (set.empty() || set.size() * 2 > kMaxTxSetHex) return err(env, "BUILD_FAILED", "no multisig tx set of a bounded size");
            // ["OK", set, txKey, fee] without an initializer list (it would copy the key twice, unwiped).
            std::vector<std::string> parts(4);
            WipeOnExit sentKeyWiped{parts[2]};
            parts[0] = "OK";
            parts[1] = epee::string_tools::buff_to_hex_nodelimer(set);
            parts[2].swap(txKey);
            parts[3] = std::to_string(fee);
            return makeResult(env, parts);
        });
    });
#else
    (void)walletId; (void)addresses; (void)amounts; (void)subtractFeeFrom;
    return notBuilt(env);
#endif
}

// Decode only, never sign: ["OK", txCount, fee, unlockTime, changeAmount, inputSum, addr0, amt0, ...] for the exact
// hex (describeSet). BAD_TX_SET for a set that does not decode, is not exactly one tx, or does not add up.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeDescribeMultisigTxSet(
    JNIEnv* env, jclass, jstring walletId, jstring unsignedTxHex) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hex, blob;
        if (!readString(env, unsignedTxHex, hex)) return err(env, "BAD_ARGUMENT", "tx set");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        if (!fromHex(hex, kMaxTxSetHex, blob)) return err(env, "BAD_TX_SET", "the tx set is not hex of a bounded size");
        tools::wallet2::multisig_tx_set set;
        bool loaded = false;
        try {
            loaded = s.wallet->load_multisig_tx(blob, set);
        } catch (const std::exception& e) {
            return err(env, "BAD_TX_SET", e.what());
        }
        if (!loaded) return err(env, "BAD_TX_SET", "the tx set does not decode");
        Described d;
        const std::string why = describeSet(s, set, d);
        if (!why.empty()) return err(env, "BAD_TX_SET", why);
        std::vector<std::string> fields{"1", std::to_string(d.fee), std::to_string(d.unlockTime), std::to_string(d.change), std::to_string(d.inputSum)};
        for (const auto& dst : d.dests) {
            fields.push_back(dst.first);
            fields.push_back(std::to_string(dst.second));
        }
        return ok(env, fields);
    });
#else
    (void)walletId; (void)unsignedTxHex;
    return notBuilt(env);
#endif
}

// Signs exactly unsignedTxHex, only when this wallet is escrowAddress's and wallet2's own decode of that hex
// (describeSet) has no change, no unlock time, no paid output to the change address, the fee feeAtomic, inputs equal
// to the payouts plus that fee, and destinations that equal payoutAddresses/payoutAtomicAmounts as a multiset. OK fields: signedTxHex (save_multisig_tx of the signed set), txHash. BAD_TX_SET when it does not
// match; SIGN_REFUSED when wallet2 refuses to sign (stale nonces, already signed, ...).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeSignMultisigTxHex(
    JNIEnv* env, jclass, jstring walletId, jstring escrowAddress,
    jstring unsignedTxHex, jobjectArray payoutAddresses,
    jlongArray payoutAtomicAmounts, jlong feeAtomic) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string escrow, hex, blob;
        std::vector<std::string> addrs;
        if (!readString(env, escrowAddress, escrow) || !readString(env, unsignedTxHex, hex) ||
            !readStrings(env, payoutAddresses, addrs) || payoutAtomicAmounts == nullptr) {
            return err(env, "BAD_ARGUMENT", "sign arguments");
        }
        const jsize n = env->GetArrayLength(payoutAtomicAmounts);
        if (addrs.empty() || static_cast<size_t>(n) != addrs.size()) return err(env, "BAD_ARGUMENT", "payouts");
        std::vector<jlong> amts(static_cast<size_t>(n));
        env->GetLongArrayRegion(payoutAtomicAmounts, 0, n, amts.data());
        if (clearPending(env)) return err(env, "BAD_ARGUMENT", "payouts");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        if (s.wallet->get_address_as_str() != escrow) return err(env, "BAD_TX_SET", "this wallet is not that escrow's");
        if (!fromHex(hex, kMaxTxSetHex, blob)) return err(env, "BAD_TX_SET", "the tx set is not hex of a bounded size");
        tools::wallet2::multisig_tx_set set;
        bool loaded = false;
        try {
            loaded = s.wallet->load_multisig_tx(blob, set);
        } catch (const std::exception& e) {
            return err(env, "BAD_TX_SET", e.what());
        }
        if (!loaded) return err(env, "BAD_TX_SET", "the tx set does not decode");
        Described d;
        const std::string why = describeSet(s, set, d);
        if (!why.empty()) return err(env, "BAD_TX_SET", why);
        if (d.change != 0 || d.unlockTime != 0) return err(env, "BAD_TX_SET", "change output or unlock time");
        // Again here, on the set as it is signed (describeSet checks the same on what it reports): no output that
        // carries an amount may go to the change address, which wallet2 would derive with the escrow's view key.
        const auto& cd = set.m_ptx[0].construction_data;
        for (const auto& dst : cd.splitted_dsts) {
            if (dst.amount != 0 && dst.addr == cd.change_dts.addr) return err(env, "BAD_TX_SET", "a payout goes to the change address");
        }
        if (feeAtomic <= 0 || d.fee != static_cast<std::uint64_t>(feeAtomic)) return err(env, "BAD_TX_SET", "the fee differs from the checked fee");
        std::vector<std::pair<std::string, std::uint64_t>> expected;
        // From the checked fee, not the decoded one: inputs must be the checked payouts plus the checked fee.
        std::uint64_t expectedIn = static_cast<std::uint64_t>(feeAtomic);
        for (size_t i = 0; i < addrs.size(); ++i) {
            if (amts[i] <= 0) return err(env, "BAD_ARGUMENT", "a payout amount is not positive");
            expected.emplace_back(addrs[i], static_cast<std::uint64_t>(amts[i]));
            if (!addU64(expectedIn, static_cast<std::uint64_t>(amts[i]), expectedIn)) return err(env, "BAD_ARGUMENT", "payouts overflow");
        }
        if (d.inputSum != expectedIn) return err(env, "BAD_TX_SET", "the inputs are not the checked payouts plus the fee");
        std::vector<std::pair<std::string, std::uint64_t>> got = d.dests;
        std::sort(expected.begin(), expected.end());
        std::sort(got.begin(), got.end());
        if (got != expected) return err(env, "BAD_TX_SET", "the tx set does not pay exactly the checked payouts");
        std::vector<crypto::hash> txids;
        try {
            if (!s.wallet->sign_multisig_tx(set, txids)) return err(env, "SIGN_REFUSED", "wallet2 did not sign");
        } catch (const std::exception& e) {
            return err(env, "SIGN_REFUSED", e.what());
        }
        if (txids.size() != 1) return err(env, "SIGN_REFUSED", "signing gave no single complete tx");
        const std::string signedSet = s.wallet->save_multisig_tx(set);
        if (signedSet.empty() || signedSet.size() * 2 > kMaxTxSetHex) return err(env, "WALLET_ERROR", "no signed tx set of a bounded size");
        return ok(env, {epee::string_tools::buff_to_hex_nodelimer(signedSet), epee::string_tools::pod_to_hex(txids[0])});
    });
#else
    (void)walletId; (void)escrowAddress; (void)unsignedTxHex; (void)payoutAddresses; (void)payoutAtomicAmounts; (void)feeAtomic;
    return notBuilt(env);
#endif
}

// submit_multisig: a set signed by the threshold, exactly one tx, commit_tx (sendrawtransaction). OK fields: txHash.
// BAD_TX_SET, TX_REJECTED (the daemon refused it), DAEMON_UNAVAILABLE.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeSubmitMultisigTxHex(
    JNIEnv* env, jclass, jstring walletId, jstring signedTxHex) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hex, blob;
        if (!readString(env, signedTxHex, hex)) return err(env, "BAD_ARGUMENT", "signed tx set");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        if (!fromHex(hex, kMaxTxSetHex, blob)) return err(env, "BAD_TX_SET", "the signed set is not hex of a bounded size");
        tools::wallet2::multisig_tx_set set;
        bool loaded = false;
        try {
            loaded = s.wallet->load_multisig_tx(blob, set);
        } catch (const std::exception& e) {
            return err(env, "BAD_TX_SET", e.what());
        }
        if (!loaded) return err(env, "BAD_TX_SET", "the signed set does not decode");
        if (set.m_signers.size() < kThreshold) return err(env, "BAD_TX_SET", "not signed by enough signers");
        if (set.m_ptx.size() != 1) return err(env, "BAD_TX_SET", "expected 1 transaction");
        try {
            s.wallet->commit_tx(set.m_ptx[0]);
        } catch (const tools::error::tx_rejected& e) {
            return err(env, "TX_REJECTED", e.what());
        } catch (const tools::error::wallet_rpc_error& e) {
            return err(env, "DAEMON_UNAVAILABLE", e.what());
        }
        return ok(env, {epee::string_tools::pod_to_hex(cryptonote::get_transaction_hash(set.m_ptx[0].tx))});
    });
#else
    (void)walletId; (void)signedTxHex;
    return notBuilt(env);
#endif
}

// monerod json_rpc get_fee_estimate (10 grace blocks), as the web reads it. OK fields: fee (low, per byte),
// normal (fees[1], "" when the daemon gives no per-priority fees), quantizationMask.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeFeeEstimate(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        cryptonote::COMMAND_RPC_GET_BASE_FEE_ESTIMATE::request req = AUTO_VAL_INIT(req);
        cryptonote::COMMAND_RPC_GET_BASE_FEE_ESTIMATE::response res = AUTO_VAL_INIT(res);
        req.grace_blocks = 10;
        if (!s.wallet->invoke_http_json_rpc("/json_rpc", "get_fee_estimate", req, res) || res.status != CORE_RPC_STATUS_OK) {
            return err(env, "DAEMON_UNAVAILABLE", "fee estimate: no OK answer");
        }
        return ok(env, {std::to_string(res.fee), res.fees.size() >= 2 ? std::to_string(res.fees[1]) : std::string(), std::to_string(res.quantization_mask)});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// monerod /gettransactions for one hash, read as the web's txPlaceOf: "block" (with its height) only for that hash
// out of the pool at a height > 0, "pool", "none" only when the daemon names it missed. Anything else is
// DAEMON_UNAVAILABLE. OK fields: status, height ("" unless block).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeTxStatus(JNIEnv* env, jclass, jstring walletId, jstring txHash) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hash;
        if (!readString(env, txHash, hash) || !isHashHex(hash)) return err(env, "BAD_ARGUMENT", "tx hash");
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        cryptonote::COMMAND_RPC_GET_TRANSACTIONS::request req = AUTO_VAL_INIT(req);
        cryptonote::COMMAND_RPC_GET_TRANSACTIONS::response res = AUTO_VAL_INIT(res);
        req.txs_hashes.push_back(hash);
        req.decode_as_json = false;
        req.prune = true;
        if (!s.wallet->invoke_http_json("/gettransactions", req, res) || res.status != CORE_RPC_STATUS_OK) {
            return err(env, "DAEMON_UNAVAILABLE", "tx lookup: no OK answer");
        }
        for (const auto& e : res.txs) {
            if (e.tx_hash != hash) continue;
            if (e.in_pool) return ok(env, {"pool", ""});
            if (e.block_height > 0) return ok(env, {"block", std::to_string(e.block_height)});
            return err(env, "DAEMON_UNAVAILABLE", "tx lookup: the tx is neither in the pool nor in a block");
        }
        for (const auto& m : res.missed_tx) {
            if (m == hash) return ok(env, {"none", ""});
        }
        return err(env, "DAEMON_UNAVAILABLE", "tx lookup: the answer does not name the tx");
    });
#else
    (void)walletId; (void)txHash;
    return notBuilt(env);
#endif
}

// Whether this wallet records txHash as a confirmed outgoing tx of account 0 (get_payments_out: a tx that spent
// this wallet's outputs). Local. OK fields: "0"/"1".
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeSpentBy(JNIEnv* env, jclass, jstring walletId, jstring txHash) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hash;
        if (!readString(env, txHash, hash) || !isHashHex(hash)) return err(env, "BAD_ARGUMENT", "tx hash");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        std::list<std::pair<crypto::hash, tools::wallet2::confirmed_transfer_details>> out;
        s.wallet->get_payments_out(out, 0, (std::uint64_t)-1, boost::optional<std::uint32_t>(0));
        for (const auto& p : out) {
            if (epee::string_tools::pod_to_hex(p.first) == hash) return ok(env, {"1"});
        }
        return ok(env, {"0"});
    });
#else
    (void)walletId; (void)txHash;
    return notBuilt(env);
#endif
}

// v4. Every tx of account 0 this wallet records as outgoing: confirmed (get_payments_out) and pending in the pool
// (get_unconfirmed_payments_out, failed ones left out). Local. OK fields: count, then per tx: txHash, height ("" in
// the pool), spentAtomic (amount_in - change: the payouts plus the fee, as monero-ts outgoingAmount + fee), feeAtomic
// (amount_in - amount_out, "" when the wallet's figures do not give one).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeOutgoingTransfers(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        std::vector<std::string> fields{std::string()};
        std::vector<std::string> seen;
        size_t count = 0;
        // A row whose figures do not add up (change above amount_in) is left out, not the whole list: the web's
        // outgoing() never throws on one tx, and a refused list would stall every funds() poll. A confirmed row
        // without a block height is listed with none (as a pool one), so it can never prove a landing.
        auto add = [&](const std::string& hash, bool pool, std::uint64_t height, std::uint64_t in, std::uint64_t out, std::uint64_t change) {
            if (std::find(seen.begin(), seen.end(), hash) != seen.end()) return;
            if (change == (std::uint64_t)-1) change = 0;  // change may not be known (wallet_rpc_server fill_transfer_entry)
            if (change > in) return;
            seen.push_back(hash);
            fields.push_back(hash);
            fields.push_back(pool || height == 0 ? std::string() : std::to_string(height));
            fields.push_back(std::to_string(in - change));
            fields.push_back(out <= in ? std::to_string(in - out) : std::string());
            ++count;
        };
        std::list<std::pair<crypto::hash, tools::wallet2::confirmed_transfer_details>> confirmed;
        s.wallet->get_payments_out(confirmed, 0, (std::uint64_t)-1, boost::optional<std::uint32_t>(0));
        for (const auto& p : confirmed) {
            const auto& d = p.second;
            add(epee::string_tools::pod_to_hex(p.first), false, d.m_block_height, d.m_amount_in, d.m_amount_out, d.m_change);
        }
        std::list<std::pair<crypto::hash, tools::wallet2::unconfirmed_transfer_details>> pool;
        s.wallet->get_unconfirmed_payments_out(pool, boost::optional<std::uint32_t>(0));
        for (const auto& p : pool) {
            const auto& d = p.second;
            if (d.m_state == tools::wallet2::unconfirmed_transfer_details::failed) continue;
            add(epee::string_tools::pod_to_hex(p.first), true, 0, d.m_amount_in, d.m_amount_out, d.m_change);
        }
        if (count > kMaxOutgoing) return err(env, "WALLET_ERROR", "too many outgoing transactions");
        fields[0] = std::to_string(count);
        return ok(env, fields);
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// v4. wallet2 get_tx_key(txid): the tx secret key this wallet stores for txHash (commit_tx stores the submitter's),
// as hex: the main key, then each additional key. OK fields: txKeyHex ("" when it stores none). Local. A SECRET: the
// answer is built by okSecret and every native copy wiped (secret_key scrubs itself).
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeTxKey(JNIEnv* env, jclass, jstring walletId, jstring txHash) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hash;
        if (!readString(env, txHash, hash) || !isHashHex(hash)) return err(env, "BAD_ARGUMENT", "tx hash");
        if (!readyTwoOfThree(s)) return err(env, "NOT_READY", "not a finished 2-of-3 multisig wallet");
        crypto::hash txid;
        if (!epee::string_tools::hex_to_pod(hash, txid)) return err(env, "BAD_ARGUMENT", "tx hash");
        crypto::secret_key key;
        std::vector<crypto::secret_key> additional;
        std::string hex;
        if (!s.wallet->get_tx_key(txid, key, additional)) return okSecret(env, hex);
        if (additional.size() > kMaxTxOutputs) return err(env, "WALLET_ERROR", "more additional tx keys than a tx has outputs");
        WipeOnExit hexWiped{hex};
        hex.reserve(64 * (1 + additional.size()));
        appendPodHex(hex, unwrap(unwrap(key)));
        for (const auto& k : additional) appendPodHex(hex, unwrap(unwrap(k)));
        return okSecret(env, hex);
    });
#else
    (void)walletId; (void)txHash;
    return notBuilt(env);
#endif
}

// v4. What txHash pays each address with the tx secret key txKeyHex (main key, then one additional key per output
// when the tx has them), as monero-ts checkTxKey / wallet2 check_tx_key, over ONE read of the tx: monerod
// /gettransactions of that hash (as wallet2's check_tx_key_helper: pruned), the tx parsed and its hash computed from
// the data, then wallet2 check_tx_key_helper(tx, ...) per address (an amount whose commitment does not open is 0).
// OK fields: inPool ("0"/"1"), feeAtomic (the tx's rct fee), then received per address in order.
// Refusals before wallet2 sees anything: BAD_ARGUMENT for a hash, key (1..17 chunks of 64 lower-case hex chars, each
// a reduced non-zero scalar), address (1..16, each of this network) or additional-key count (0 or one per output:
// check_tx_key_helper indexes additional_derivations by output) that does not fit. TX_NOT_FOUND when the daemon names
// the tx missed; DAEMON_UNAVAILABLE when it cannot be read or gives an entry that is not that tx.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeCheckTxKey(
    JNIEnv* env, jclass, jstring walletId, jstring txHash, jstring txKeyHex, jobjectArray addresses) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hash, keyText;
        std::vector<std::string> addrs;
        if (!readString(env, txHash, hash) || !isHashHex(hash)) return err(env, "BAD_ARGUMENT", "tx hash");
        if (!readStrings(env, addresses, addrs) || addrs.empty() || addrs.size() > kMaxTxOutputs) return err(env, "BAD_ARGUMENT", "addresses");
        for (const auto& a : addrs) {
            if (a.empty() || a.size() > kMaxAddressChars) return err(env, "BAD_ARGUMENT", "addresses");
        }
        if (!readString(env, txKeyHex, keyText)) return err(env, "BAD_ARGUMENT", "tx key");
        // The key text goes into a wipeable string at once, as wallet_rpc_server on_check_tx_key reads it.
        const epee::wipeable_string keyStr(keyText.data(), keyText.size());
        wipe(keyText);
        if (keyStr.size() < 64 || keyStr.size() % 64 != 0 || keyStr.size() > 64 * (kMaxTxOutputs + 1)) return err(env, "BAD_ARGUMENT", "tx key");
        for (size_t i = 0; i < keyStr.size(); ++i) {
            const char c = keyStr.data()[i];
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return err(env, "BAD_ARGUMENT", "tx key");
        }
        crypto::secret_key key;
        std::vector<crypto::secret_key> additional;
        if (!epee::wipeable_string(keyStr.data(), 64).hex_to_pod(unwrap(unwrap(key))) || !isTxScalar(key)) return err(env, "BAD_ARGUMENT", "tx key");
        for (size_t offset = 64; offset < keyStr.size(); offset += 64) {
            additional.resize(additional.size() + 1);
            if (!epee::wipeable_string(keyStr.data() + offset, 64).hex_to_pod(unwrap(unwrap(additional.back()))) || !isTxScalar(additional.back())) {
                return err(env, "BAD_ARGUMENT", "tx key");
            }
        }
        std::vector<cryptonote::account_public_address> payees;
        for (const auto& a : addrs) {
            cryptonote::address_parse_info info;
            if (!cryptonote::get_account_address_from_str(info, s.wallet->nettype(), a)) return err(env, "BAD_ARGUMENT", "an address is not of this network");
            payees.push_back(info.address);
        }
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");

        cryptonote::COMMAND_RPC_GET_TRANSACTIONS::request req = AUTO_VAL_INIT(req);
        cryptonote::COMMAND_RPC_GET_TRANSACTIONS::response res = AUTO_VAL_INIT(res);
        req.txs_hashes.push_back(hash);
        req.decode_as_json = false;
        req.prune = true;
        if (!s.wallet->invoke_http_json("/gettransactions", req, res) || res.status != CORE_RPC_STATUS_OK) {
            return err(env, "DAEMON_UNAVAILABLE", "tx lookup: no OK answer");
        }
        const cryptonote::COMMAND_RPC_GET_TRANSACTIONS::entry* entry = nullptr;
        for (const auto& e : res.txs) {
            if (e.tx_hash == hash) entry = &e;
        }
        if (entry == nullptr) {
            for (const auto& m : res.missed_tx) {
                if (m == hash) return err(env, "TX_NOT_FOUND", "the daemon does not have the tx");
            }
            return err(env, "DAEMON_UNAVAILABLE", "tx lookup: the answer does not name the tx");
        }
        cryptonote::transaction tx;
        crypto::hash computed;
        if (!txOfEntry(*entry, tx, computed) || epee::string_tools::pod_to_hex(computed) != hash) {
            return err(env, "DAEMON_UNAVAILABLE", "tx lookup: the daemon's data is not that tx");
        }
        if (tx.version < 2 || tx.vout.empty()) return err(env, "BAD_ARGUMENT", "not a RingCT tx");
        if (!additional.empty() && additional.size() != tx.vout.size()) return err(env, "BAD_ARGUMENT", "the additional tx keys do not match the tx's outputs");

        std::vector<std::string> fields{entry->in_pool ? "1" : "0", std::to_string(tx.rct_signatures.txnFee)};
        for (const auto& payee : payees) {
            crypto::key_derivation derivation;
            std::vector<crypto::key_derivation> derivations(additional.size());
            bool derived = crypto::generate_key_derivation(payee.m_view_public_key, key, derivation);
            for (size_t i = 0; derived && i < additional.size(); ++i) {
                derived = crypto::generate_key_derivation(payee.m_view_public_key, additional[i], derivations[i]);
            }
            std::uint64_t received = 0;
            auto wipeDerivations = [&]() {
                memwipe(&derivation, sizeof(derivation));
                if (!derivations.empty()) memwipe(derivations.data(), derivations.size() * sizeof(crypto::key_derivation));
            };
            try {
                if (derived) s.wallet->check_tx_key_helper(tx, derivation, derivations, payee, received);
            } catch (...) {
                wipeDerivations();
                throw;  // guarded: WALLET_ERROR (Kotlin: not proven)
            }
            wipeDerivations();
            if (!derived) return err(env, "BAD_ARGUMENT", "an address does not derive with this key");
            fields.push_back(std::to_string(received));
        }
        return ok(env, fields);
    });
#else
    (void)walletId; (void)txHash; (void)txKeyHex; (void)addresses;
    return notBuilt(env);
#endif
}

// v6. Takes the wallet off its daemon (set_offline(true)): Kotlin calls it when the daemon's network check refuses
// the daemon, so the wallet no longer points at it. Every daemon call then refuses (DAEMON_UNAVAILABLE) until a new
// nativeWalletConnect. OK fields: none.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeWalletDisconnect(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        s.wallet->set_offline(true);
        return ok(env, {});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

// v5. monerod /get_info through the connected wallet (X2F's node proxy allows it): the daemon's network, which Kotlin
// checks against the wallet's at every connect before any other daemon read. OK fields: nettype ("mainnet",
// "stagenet", "testnet" or "fakechain"), then mainnet, testnet, stagenet ("0"/"1"). No daemon connected or no OK
// answer: DAEMON_UNAVAILABLE.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeDaemonInfo(JNIEnv* env, jclass, jstring walletId) {
#ifdef X2F_HAVE_WALLET2
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        if (s.wallet->is_offline()) return err(env, "DAEMON_UNAVAILABLE", "no daemon connected");
        cryptonote::COMMAND_RPC_GET_INFO::request req = AUTO_VAL_INIT(req);
        cryptonote::COMMAND_RPC_GET_INFO::response res = AUTO_VAL_INIT(res);
        if (!s.wallet->invoke_http_json("/get_info", req, res) || res.status != CORE_RPC_STATUS_OK) {
            return err(env, "DAEMON_UNAVAILABLE", "daemon info: no OK answer");
        }
        return ok(env, {res.nettype, res.mainnet ? "1" : "0", res.testnet ? "1" : "0", res.stagenet ? "1" : "0"});
    });
#else
    (void)walletId;
    return notBuilt(env);
#endif
}

}  // extern "C"

#if defined(X2F_HAVE_WALLET2) && defined(X2F_TEST_HOOKS)
// ── host tests only (-DX2F_TEST_HOOKS; CMakeLists.txt never defines it) ──────────────────────────────────────────
// Rewrites one field of a tx set's construction data and re-encrypts it with the wallet's view key (as any holder
// of the escrow's shared view key can), so the opt-in regtest tests can show the sign gate refuses a forged set.
// modes: "change-to-first-dest" (change_dts = the first destination's address, amount 0: the B1 attack),
// "change-amount" (change_dts.amount = 1), "unlock-time" (unlock_time = 10), "source-key-image" (the first input
// names another key image than the output it spends). OK fields: the tampered hex.
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_Wallet2TestHooks_nativeTamperTxSet(JNIEnv* env, jclass, jstring walletId, jstring unsignedTxHex, jstring mode) {
    return withSession(env, walletId, [&](Session& s) -> jobjectArray {
        std::string hex, blob, how;
        if (!readString(env, unsignedTxHex, hex) || !readString(env, mode, how) || !fromHex(hex, kMaxTxSetHex, blob)) {
            return err(env, "BAD_ARGUMENT", "tamper arguments");
        }
        tools::wallet2::multisig_tx_set set;
        if (!s.wallet->load_multisig_tx(blob, set) || set.m_ptx.size() != 1) return err(env, "BAD_TX_SET", "does not decode");
        auto& cd = set.m_ptx[0].construction_data;
        if (how == "change-to-first-dest") {
            cd.change_dts.addr = cd.splitted_dsts.at(0).addr;
            cd.change_dts.is_subaddress = cd.splitted_dsts.at(0).is_subaddress;
            cd.change_dts.amount = 0;
        } else if (how == "change-amount") {
            cd.change_dts.amount = 1;
        } else if (how == "unlock-time") {
            cd.unlock_time = 10;
        } else if (how == "source-key-image") {
            cd.sources.at(0).multisig_kLRki.ki = rct::identity();
        } else {
            return err(env, "BAD_ARGUMENT", "mode");
        }
        const std::string out = s.wallet->save_multisig_tx(set);
        if (out.empty()) return err(env, "WALLET_ERROR", "save");
        return ok(env, {epee::string_tools::buff_to_hex_nodelimer(out)});
    });
}
#endif
