package com.x2f.demo

import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.StagingMultisigSession
import java.security.MessageDigest

/** The shared [MultisigSessionContract] on the debug staging fake (the reference the native session must match). */
class StagingMultisigSessionContractTest : MultisigSessionContract() {
    override suspend fun newSession(label: String): MultisigSession =
        StagingMultisigSession(MessageDigest.getInstance("SHA-256").digest(label.toByteArray()))

    override suspend fun resume(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession =
        StagingMultisigSession.resume(saved)

    // Its round state is in the cache (tools/party-vectors' format): a keys-only save is bad-saved-session here.
    override val resumesFromKeysOnly = false

    override fun signerOf(prepared: String): String = prepared.removePrefix("StagingMsigR1")

    override fun isEscrowAddress(address: String): Boolean =
        address.length == 95 && address[0] == '4' && address.all { it in "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz" }
}
