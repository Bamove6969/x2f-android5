// JNI bridge for com.x2f.demo.core.escrow.JniMoneroNativeBridge, contract v2.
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
//    NOT_BUILT (mapped in Kotlin by nativeSessionError, NativeMultisigSession.kt).

#include <jni.h>

#include <string>
#include <vector>

#ifdef X2F_HAVE_WALLET2
#include <cstdint>
#include <stdexcept>
#include <map>
#include <memory>
#include <mutex>

// wallet2.h first: serialization/binary_utils.h needs the serialization declarations it pulls in.
#include "wallet/wallet2.h"

#include "memwipe.h"
#include "multisig/multisig_kex_msg.h"
#include "serialization/binary_utils.h"
#include "string_tools.h"
#include "wipeable_string.h"
#endif

namespace {

// Must equal JniMoneroNativeBridge.CONTRACT_VERSION in Kotlin.
constexpr jint X2F_MONERO_CONTRACT_VERSION = 2;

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

jobjectArray notBuilt(JNIEnv* env) { return err(env, "NOT_BUILT", kNotBuiltMessage); }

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

bool networkOf(jint code, cryptonote::network_type& out) {
    switch (code) {
        case 0: out = cryptonote::MAINNET; return true;   // regtest wallets use the mainnet format too
        case 2: out = cryptonote::STAGENET; return true;
        default: return false;
    }
}

constexpr std::uint32_t kThreshold = 2;
constexpr size_t kPeers = 2;  // 2-of-3: the two other signers

struct Session {
    std::unique_ptr<tools::wallet2> wallet;
    epee::wipeable_string password;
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
        if (!readBytes(env, password, session->password) || session->password.empty()) return err(env, "BAD_ARGUMENT", "password");
        std::string keys, cache;
        if (!readBytes(env, keysData, keys) || !readBytes(env, cacheData, cache) || keys.empty() || cache.empty()) {
            wipe(keys);
            wipe(cache);
            return err(env, "BAD_SAVED_SESSION", "empty saved wallet data");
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

// ── settlement (not implemented in v2: Android does not run the release protocol yet) ────────────

// Decode only, never sign. A real implementation returns
// ["OK", txCount, fee, unlockTime, changeAmount, inputSum, addr0, amt0, ...] for the exact hex.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeDescribeMultisigTxSet(
    JNIEnv* env, jclass, jstring /*walletId*/, jstring /*unsignedTxHex*/) {
    return notBuilt(env);
}

// A real implementation must re-describe unsignedTxHex and refuse unless its destinations
// equal payoutAddresses/payoutAtomicAmounts exactly, then sign that exact hex.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeSignMultisigTxHex(
    JNIEnv* env, jclass, jstring /*walletId*/, jstring /*escrowAddress*/,
    jstring /*unsignedTxHex*/, jobjectArray /*payoutAddresses*/,
    jlongArray /*payoutAtomicAmounts*/) {
    return notBuilt(env);
}

}  // extern "C"
