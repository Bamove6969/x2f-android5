// JNI bridge for com.x2f.demo.core.escrow.JniMoneroNativeBridge.
//
// Stage-2 scaffold: wallet2 / monero_c is NOT linked. Every wallet call returns the
// wire-format error ["ERR", "NOT_BUILT", <message>] so the Kotlin engine fails closed.
// No call here ever reports success, creates keys, or signs anything.
//
// Wire format (decoded by decodeNativeResult in MoneroNativeBridge.kt):
//   success: ["OK", field0, field1, ...]
//   failure: ["ERR", code, message]

#include <jni.h>

namespace {

// Must equal JniMoneroNativeBridge.CONTRACT_VERSION in Kotlin.
constexpr jint X2F_MONERO_CONTRACT_VERSION = 1;

constexpr const char* kNotBuiltMessage =
    "x2f_monero was built without wallet2 (monero_c); native Monero escrow is "
    "unavailable in this build";

jobjectArray makeResult(JNIEnv* env, const char* status, const char* code, const char* message) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;
    jobjectArray result = env->NewObjectArray(3, stringClass, nullptr);
    if (result == nullptr) return nullptr;
    const char* parts[3] = {status, code, message};
    for (jsize i = 0; i < 3; ++i) {
        jstring s = env->NewStringUTF(parts[i]);
        if (s == nullptr) return nullptr;
        env->SetObjectArrayElement(result, i, s);
        env->DeleteLocalRef(s);
    }
    return result;
}

jobjectArray notBuilt(JNIEnv* env) {
    return makeResult(env, "ERR", "NOT_BUILT", kNotBuiltMessage);
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeContractVersion(JNIEnv*, jclass) {
    return X2F_MONERO_CONTRACT_VERSION;
}

JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativePrepareMultisig(
    JNIEnv* env, jclass, jstring /*tradeCode*/) {
    return notBuilt(env);
}

JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeMakeMultisig(
    JNIEnv* env, jclass, jstring /*tradeCode*/, jobjectArray /*peerMultisigInfos*/,
    jint /*threshold*/) {
    return notBuilt(env);
}

// Decode only, never sign. A real implementation returns
// ["OK", txCount, fee, unlockTime, changeAmount, inputSum, addr0, amt0, ...] for the exact hex.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeDescribeMultisigTxSet(
    JNIEnv* env, jclass, jstring /*tradeCode*/, jstring /*unsignedTxHex*/) {
    return notBuilt(env);
}

// A real implementation must re-describe unsignedTxHex and refuse unless its destinations
// equal payoutAddresses/payoutAtomicAmounts exactly, then sign that exact hex.
JNIEXPORT jobjectArray JNICALL
Java_com_x2f_demo_core_escrow_JniMoneroNativeBridge_nativeSignMultisigTxHex(
    JNIEnv* env, jclass, jstring /*tradeCode*/, jstring /*escrowAddress*/,
    jstring /*unsignedTxHex*/, jobjectArray /*payoutAddresses*/,
    jlongArray /*payoutAtomicAmounts*/) {
    return notBuilt(env);
}

}  // extern "C"
