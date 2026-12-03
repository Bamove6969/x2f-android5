package com.x2f.demo

import com.x2f.demo.core.escrow.NATIVE_STATUS_OK

/**
 * Test-only JNI hook of a host libx2f_monero.so built with -DX2F_TEST_HOOKS (app/src/main/cpp/README.md; never in an
 * app build). [tamper] rewrites one construction-data field of a tx set and re-encrypts it with the wallet's view key,
 * as any holder of the escrow's shared view key could, so the opt-in regtest test can forge sets for the sign gate.
 */
object Wallet2TestHooks {
    fun tamper(walletId: String, txSetHex: String, mode: String): String {
        val r = nativeTamperTxSet(walletId, txSetHex, mode)
        check(r != null && r.size == 2 && r[0] == NATIVE_STATUS_OK) { "tamper $mode: ${r?.toList()}" }
        return r[1]!!
    }

    @JvmStatic
    private external fun nativeTamperTxSet(walletId: String, txSetHex: String, mode: String): Array<String?>?
}
