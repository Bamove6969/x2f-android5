package com.x2f.demo

import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.KeySyncCrypto
import com.x2f.demo.core.crypto.KeySyncException
import com.x2f.demo.core.crypto.ReaderKey
import com.x2f.demo.core.crypto.SyncReader
import com.x2f.demo.core.crypto.UnlockEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Escrow-key sync crypto (web apps/web/src/escrow/keySync.ts) against vectors made with the web's own libsodium,
 * WebCrypto and openpgp (keysync-vectors.json): a reader key or unlock made on either side opens on the other, and a
 * web-sealed trade copy opens here for its own code and version only.
 */
class KeySyncCryptoTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val v: JsonObject = Json.parseToJsonElement(
        KeySyncCryptoTest::class.java.classLoader!!.getResourceAsStream("keysync-vectors.json")!!.readBytes().decodeToString(),
    ).jsonObject

    private fun s(vararg path: String): String {
        var o: JsonObject = v
        for (p in path.dropLast(1)) o = o[p]!!.jsonObject
        return o[path.last()]!!.jsonPrimitive.content
    }

    private fun unhex(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun b64(s: String) = KeySyncCrypto.fromB64(s)
    private fun holder() = ReaderKey(s("holder", "public"), unhex(s("holder", "secret")))
    private fun member() = ReaderKey(s("member", "public"), unhex(s("member", "secret")))
    private val code get() = s("trade", "code")
    private val version get() = v["trade"]!!.jsonObject["version"]!!.jsonPrimitive.long
    private fun wrap(id: String) = (v["trade"]!!.jsonObject["wraps"] as JsonArray).map { it.jsonObject }.first { it["readerId"]!!.jsonPrimitive.content == id }["wrapped"]!!.jsonPrimitive.content
    private val prfEnv get() = UnlockEnvelope("prf", s("prf", "credentialId"), s("prf", "salt"), s("prf", "envelope"))

    private fun refused(code: String, block: () -> Unit) {
        try {
            block()
            fail("expected $code")
        } catch (e: KeySyncException) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun aReaderKeyIsLibsodiumsBoxPairAndAFreshOneIsItsOwn() {
        assertEquals(s("holder", "public"), ChatSodium.x25519Base(unhex(s("holder", "secret"))).joinToString("") { "%02x".format(it) })
        val a = KeySyncCrypto.newReaderKey()
        val b = KeySyncCrypto.newReaderKey()
        assertTrue(Regex("^[0-9a-f]{64}$").matches(a.boxPublic))
        assertEquals(32, a.boxSecret.size)
        assertNotEquals(a.boxPublic, b.boxPublic)
        // The secret never shows in a string.
        assertFalse(a.toString().contains(a.boxSecret.joinToString("") { "%02x".format(it) }))
        a.wipe()
        assertTrue(a.boxSecret.all { it == 0.toByte() })
    }

    @Test
    fun thePrfKeyIsWebCryptosHkdfOfThePrfOutput() {
        assertArrayEquals(unhex(s("prf", "hkdfKey")), KeySyncCrypto.prfKey(b64(s("prf", "output"))))
        refused(KeySyncException.NO_PRF) { KeySyncCrypto.prfKey(ByteArray(31)) }
    }

    @Test
    fun aWebPrfUnlockOpensHereOnlyWithItsOwnPrfOutputCredentialAndReader() {
        val out = b64(s("prf", "output"))
        val pair = KeySyncCrypto.openPrfEnvelope(prfEnv, s("holder", "public"), out)
        assertArrayEquals(unhex(s("holder", "secret")), pair.boxSecret)
        assertEquals(s("holder", "public"), pair.boxPublic)

        val other = out.copyOf().also { it[0] = (it[0] + 1).toByte() }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv, s("holder", "public"), other) }
        // The credential id is bound in: another ref does not open it.
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv.copy(ref = "b3RoZXI"), s("holder", "public"), out) }
        // A secret that does not derive the stored public key is refused.
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv, s("member", "public"), out) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv, s("holder", "public").uppercase(), out) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv.copy(method = "pgp"), s("holder", "public"), out) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv, s("holder", "public"), out.copyOf(16)) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv.copy(envelope = "!!"), s("holder", "public"), out) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPrfEnvelope(prfEnv.copy(envelope = "AAAA"), s("holder", "public"), out) }
    }

    @Test
    fun anAndroidPrfUnlockHasAFreshIvAndOpensWithTheSameOutput() {
        val reader = KeySyncCrypto.newReaderKey()
        val salt = ByteArray(32) { 9 }
        val out = ByteArray(32) { (it * 3).toByte() }
        val a = KeySyncCrypto.prfEnvelope(reader, "Y3JlZA", salt, out)
        val b = KeySyncCrypto.prfEnvelope(reader, "Y3JlZA", salt, out)
        assertEquals("prf", a.method)
        assertEquals("Y3JlZA", a.ref)
        assertArrayEquals(salt, b64(a.salt!!))
        assertNotEquals(a.envelope, b.envelope)
        // 12-byte iv, the 32-byte secret, a 16-byte tag.
        assertEquals(60, b64(a.envelope).size)
        assertArrayEquals(reader.boxSecret, KeySyncCrypto.openPrfEnvelope(a, reader.boxPublic, out).boxSecret)
        refused(KeySyncException.NO_PRF) { KeySyncCrypto.prfEnvelope(reader, "Y3JlZA", salt, ByteArray(31)) }
    }

    @Test
    fun aPgpUnlockIsTheArmoredMessageAndOpensFromThePastedHexOnly() {
        val env = UnlockEnvelope("pgp", "FP", null, s("pgp", "envelope"))
        assertEquals(s("pgp", "armored"), KeySyncCrypto.pgpEnvelopeText(env))
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.pgpEnvelopeText(env.copy(method = "prf")) }
        // The text the web's openpgp put in the message, as the person pastes it back.
        val decrypted = s("pgp", "decrypted")
        assertEquals(KeySyncCrypto.pgpEnvelopePlaintext(holder()), decrypted)
        val pub = s("holder", "public")
        assertArrayEquals(unhex(s("holder", "secret")), KeySyncCrypto.openPgpPaste(decrypted, pub).boxSecret)
        val hex = s("holder", "secret")
        assertArrayEquals(unhex(hex), KeySyncCrypto.openPgpPaste("  ${hex.uppercase()}  ", pub).boxSecret)
        assertArrayEquals(unhex(hex), KeySyncCrypto.openPgpPaste("key:$hex.", pub).boxSecret)
        // JS \b: no 64 hex inside a longer word, and not 65 hex.
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPgpPaste("x$hex", pub) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPgpPaste("${hex}a", pub) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPgpPaste(hex.drop(1), pub) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPgpPaste(hex, s("member", "public")) }
        refused(KeySyncException.BAD_UNLOCK) { KeySyncCrypto.openPgpPaste("", pub) }
    }

    @Test
    fun aWebTradeCopyOpensForEachReaderAsTheWebsOwnPayload() {
        for (r in listOf(holder() to "h", member() to "m")) {
            val plain = KeySyncCrypto.openTrade(code, version, s("trade", "ciphertext"), wrap(r.second), r.first)
            assertArrayEquals(b64(s("trade", "payload")), plain)
            val p = KeySyncCrypto.webPayload(code, plain)
            assertEquals("f0".repeat(32), p.password)
            assertEquals(code, p.record["code"]!!.jsonPrimitive.content)
            // store.ts `encode`: a bigint is { $b }, bytes are { $u }.
            assertEquals("1250000000000", p.record["sizeAtomic"]!!.jsonObject["\$b"]!!.jsonPrimitive.content)
            assertEquals("07".repeat(64), p.record["identity"]!!.jsonObject["signSecret"]!!.jsonObject["\$u"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun aTradeCopyOpensForItsOwnCodeVersionAndWrapOnly() {
        val ct = s("trade", "ciphertext")
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version + 1, ct, wrap("h"), holder()) }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade("ZZZZ-BBBB-CCCC-DDDD", version, ct, wrap("h"), holder()) }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version, ct, wrap("h"), member()) }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version, ct, s("trade", "shortWrap"), holder()) }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version, ct, "!!", holder()) }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version, "!!", wrap("h"), holder()) }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version, KeySyncCrypto.toB64(ByteArray(27)), wrap("h"), holder()) }
        val tampered = b64(ct).also { it[20] = (it[20].toInt() xor 1).toByte() }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade(code, version, KeySyncCrypto.toB64(tampered), wrap("h"), holder()) }
        // A payload naming another code (sealed under this code's AAD) opens but is refused by its own checks.
        val other = KeySyncCrypto.openTrade(code, version, s("trade", "otherCodeCiphertext"), wrap("h"), holder())
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.webPayload(code, other) }
    }

    @Test
    fun anAndroidCopyIsSealedToEveryReaderAndOpensForEach() {
        val a = KeySyncCrypto.newReaderKey()
        val b = KeySyncCrypto.newReaderKey()
        val plain = "secret-payload-marker".toByteArray()
        val copy = KeySyncCrypto.sealTrade("AAAA-BBBB-CCCC-DDDD", 7, plain, listOf(SyncReader("a", a.boxPublic), SyncReader("b", b.boxPublic)))
        assertEquals(listOf("a", "b"), copy.wraps.map { it.readerId })
        assertFalse(String(b64(copy.ciphertext), Charsets.ISO_8859_1).contains("secret-payload-marker"))
        for ((w, k) in copy.wraps.zip(listOf(a, b))) {
            assertEquals(80, b64(w.wrapped).size)
            assertArrayEquals(plain, KeySyncCrypto.openTrade("AAAA-BBBB-CCCC-DDDD", 7, copy.ciphertext, w.wrapped, k))
        }
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade("AAAA-BBBB-CCCC-DDDD", 8, copy.ciphertext, copy.wraps[0].wrapped, a) }
        // Each copy has its own content key.
        val again = KeySyncCrypto.sealTrade("AAAA-BBBB-CCCC-DDDD", 7, plain, listOf(SyncReader("a", a.boxPublic)))
        assertNotEquals(copy.ciphertext, again.ciphertext)
        refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade("AAAA-BBBB-CCCC-DDDD", 7, copy.ciphertext, again.wraps[0].wrapped, a) }
    }

    @Test
    fun aCopyWhoseContentKeyIsNot32BytesIsRefusedEvenWhenAesWouldTakeIt() {
        // Web openTrade: `contentKey.length !== 32` is bad-copy, so an AES-128 or AES-192 key never opens a copy.
        val r = KeySyncCrypto.newReaderKey()
        val pub = ByteArray(32) { r.boxPublic.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        for (n in listOf(16, 24)) {
            val key = ByteArray(n) { 3 }
            val aad = "${KeySyncCrypto.SYNC_VERSION_TAG}\u0000trade\u0000C\u00001".toByteArray()
            val ct = KeySyncCrypto.toB64(KeySyncCrypto.gcmSeal(key, "x".toByteArray(), aad))
            val wrapped = KeySyncCrypto.toB64(ChatSodium.boxSeal(key, pub))
            refused(KeySyncException.BAD_COPY) { KeySyncCrypto.openTrade("C", 1, ct, wrapped, r) }
        }
    }

    @Test
    fun nothingIsSealedWithNoReaderOrToAMixedUpKey() {
        refused(KeySyncException.LOCKED) { KeySyncCrypto.sealTrade("C", 1, byteArrayOf(1), emptyList()) }
        val good = KeySyncCrypto.newReaderKey().boxPublic
        for (bad in listOf(good.uppercase(), good.drop(2), "zz" + good.drop(2), "00".repeat(32))) {
            try {
                KeySyncCrypto.sealTrade("C", 1, byteArrayOf(1), listOf(SyncReader("ok", good), SyncReader("bad", bad)))
                fail("sealed to $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun theWebPayloadChecksAreExact() {
        fun p(json: String) = json.toByteArray()
        val c = "AAAA-BBBB-CCCC-DDDD"
        val pw = "ab".repeat(32)
        val ok = """{"v":1,"code":"$c","record":{"v":1,"code":"$c"},"password":"$pw"}"""
        assertEquals(pw, KeySyncCrypto.webPayload(c, p(ok)).password)
        assertNull(KeySyncCrypto.webPayload(c, p(ok.replace("\"$pw\"", "null"))).password)
        for (bad in listOf(
            ok.replaceFirst("\"v\":1", "\"v\":2"),
            ok.replaceFirst("\"v\":1", "\"v\":\"1\""),
            ok.replace("\"record\":{\"v\":1", "\"record\":{\"v\":2"),
            ok.replace("\"record\":{\"v\":1,\"code\":\"$c\"}", "\"record\":{\"v\":1,\"code\":\"OTHER\"}"),
            ok.replaceFirst("\"code\":\"$c\"", "\"code\":\"OTHER\""),
            ok.replace("\"$pw\"", "\"${pw.uppercase()}\""),
            ok.replace("\"$pw\"", "\"${pw.drop(2)}\""),
            ok.replace(",\"password\":\"$pw\"", ""),
            ok.replace("\"$pw\"", "5"),
            ok.replace("\"record\":{\"v\":1,\"code\":\"$c\"}", "\"record\":[]"),
            "[]",
            "not json",
        )) {
            refused(KeySyncException.BAD_COPY) { KeySyncCrypto.webPayload(c, p(bad)) }
        }
        assertTrue(KeySyncCrypto.webPayload(c, p(ok)).record["v"] is JsonPrimitive)
    }
}
