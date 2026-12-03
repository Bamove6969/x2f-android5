package com.x2f.demo

import com.x2f.demo.core.crypto.AttestationContext
import com.x2f.demo.core.crypto.AttestationErrorCode
import com.x2f.demo.core.crypto.AttestationKey
import com.x2f.demo.core.crypto.AttestationSelf
import com.x2f.demo.core.crypto.AttestationVerdict
import com.x2f.demo.core.crypto.AttestedTerms
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ConfirmedDeal
import com.x2f.demo.core.crypto.ModAttestation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.math.BigInteger

/**
 * [ModAttestation.verifyAttestation] against golden vectors made by running the web's own
 * `verifyAttestation` (Bamove6969/X2F packages/trade/src/attestation.ts) and the moderation
 * service's attestation builders (tools/attestation-vectors/android-attestation-vectors.mts):
 * every case must get the web's verdict and error code, and an accepted one the same participants,
 * terms and normalised trade the web runtime and chat engine then use.
 */
class ModAttestationVectorsTest {
    companion object {
        private lateinit var root: JsonObject

        @BeforeClass
        @JvmStatic
        fun load() {
            val text = ModAttestationVectorsTest::class.java.classLoader!!.getResourceAsStream("attestation-vectors.json")!!
                .readBytes().toString(Charsets.UTF_8)
            root = Json.parseToJsonElement(text).jsonObject
        }

        private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun big(e: JsonElement?): BigInteger? = str(e)?.let { BigInteger(it) }

        fun keysOf(e: JsonElement): List<AttestationKey> = e.jsonArray.map {
            val o = it.jsonObject
            AttestationKey(o.getValue("signPublic").jsonPrimitive.content, str(o["notBefore"]), str(o["notAfter"]))
        }

        fun selfOf(m: JsonObject): AttestationSelf {
            val deal = (m["deal"] as? JsonObject)?.let { d ->
                ConfirmedDeal(
                    poster = d.getValue("poster").jsonPrimitive.content,
                    takeAmountAtomic = big(d["takeAmountAtomic"])!!,
                    currency = d.getValue("currency").jsonPrimitive.content,
                    centsPerXmr = big(d["centsPerXmr"])!!,
                    maxFiatCents = big(d["maxFiatCents"])!!,
                    lienRecoveryAtomic = big(d["lienRecoveryAtomic"]),
                    sellerLienRecoveryAtomic = big(d["sellerLienRecoveryAtomic"]),
                    buyerFeeOwedAtomic = big(d["buyerFeeOwedAtomic"]),
                    sellerFeeOwedAtomic = big(d["sellerFeeOwedAtomic"]),
                )
            }
            val made = m["identityCreatedAt"]
            return AttestationSelf(
                trade = m.getValue("trade").jsonPrimitive.content,
                role = ChatRole.of(m.getValue("role").jsonPrimitive.content)!!,
                signPublic = m.getValue("signPublic").jsonPrimitive.content,
                boxPublic = m.getValue("boxPublic").jsonPrimitive.content,
                context = if (str(m["context"]) == "chat") AttestationContext.CHAT else AttestationContext.TRADE,
                deal = deal,
                ownAddress = str(m["ownAddress"]),
                payWindowMin = (m["payWindowMin"] as? JsonPrimitive)?.content?.toInt(),
                methodId = str(m["methodId"]),
                nowMs = m.getValue("now").jsonPrimitive.long,
                identityCreatedAtMs = if (made == null || made is JsonNull) null else made.jsonPrimitive.long,
                takenAt = str(m["takenAt"]),
            )
        }

        /** The attestation of a case: parsed from the served text when the case gives one. */
        fun attestationOf(c: JsonObject): JsonElement? =
            str(c["attestationText"])?.let { Json.parseToJsonElement(it) } ?: c["attestation"]

        /** The Kotlin terms written back as the web's JSON (decimal strings, numbers, absent keys left out). */
        fun termsJson(t: AttestedTerms): JsonObject = buildJsonObject {
            put("deal", buildJsonObject {
                put("poster", t.deal.poster)
                put("takeAmountAtomic", t.deal.takeAmountAtomic.toString())
                put("currency", t.deal.currency)
                put("centsPerXmr", t.deal.centsPerXmr.toString())
                put("maxFiatCents", t.deal.maxFiatCents.toString())
                put("methodId", t.deal.methodId)
                put("instructionsSha256", t.deal.instructionsSha256)
            })
            put("payWindowMin", t.payWindowMin)
            put("buyerPayout", t.buyerPayout)
            put("sellerRefund", t.sellerRefund)
            t.lienRecovery?.let { r -> put("lienRecovery", buildJsonObject { put("address", r.address); put("amountAtomic", r.amountAtomic.toString()) }) }
            t.sellerLienRecovery?.let { r -> put("sellerLienRecovery", buildJsonObject { put("address", r.address); put("amountAtomic", r.amountAtomic.toString()) }) }
            t.buyerFeeOwedAtomic?.let { put("buyerFeeOwedAtomic", it.toString()) }
            t.buyerFeeOwedRateBps?.let { put("buyerFeeOwedRateBps", it) }
            t.sellerFeeOwedAtomic?.let { put("sellerFeeOwedAtomic", it.toString()) }
            t.sellerFeeOwedRateBps?.let { put("sellerFeeOwedRateBps", it) }
        }

        /** Numbers compared as values (the web wrote 60, a served text may say 6e1). */
        fun sameJson(a: JsonElement, b: JsonElement): Boolean = when {
            a is JsonObject && b is JsonObject -> a.keys == b.keys && a.keys.all { sameJson(a.getValue(it), b.getValue(it)) }
            a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString && a !is JsonNull && b !is JsonNull ->
                a.content.toDoubleOrNull() != null && a.content.toDoubleOrNull() == b.content.toDoubleOrNull()
            else -> a == b
        }
    }

    @Test
    fun everyCaseGetsTheWebVerdict() {
        val cases = root.getValue("cases").jsonArray
        assertTrue("vector count", cases.size >= 150)
        val failures = mutableListOf<String>()
        for (ce in cases) {
            val c = ce.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val want = c.getValue("verdict").jsonObject
            val got = ModAttestation.verifyAttestation(attestationOf(c), c["sig"], keysOf(c.getValue("keys")), selfOf(c.getValue("me").jsonObject))
            if (want.getValue("ok").jsonPrimitive.boolean) {
                if (got !is AttestationVerdict.Verified) {
                    failures += "$name: web accepts, Android says $got"
                    continue
                }
                val v = got.attestation
                if (v.trade != want.getValue("trade").jsonPrimitive.content) failures += "$name: trade ${v.trade}"
                if (v.context.wire != want.getValue("context").jsonPrimitive.content) failures += "$name: context ${v.context}"
                if (v.issuedAt != want.getValue("issuedAt").jsonPrimitive.content) failures += "$name: issuedAt"
                if (v.issuedAtMs != want.getValue("issuedAtMs").jsonPrimitive.long) failures += "$name: issuedAtMs ${v.issuedAtMs}"
                val parts = want.getValue("participants").jsonObject
                for (role in ChatRole.entries) {
                    val p = parts.getValue(role.wire).jsonObject
                    val k = v.participants[role]
                    if (k.signPublic != p.getValue("signPublic").jsonPrimitive.content || k.boxPublic != p.getValue("boxPublic").jsonPrimitive.content) {
                        failures += "$name: participant $role"
                    }
                }
                val wantTerms = want.getValue("terms")
                val gotTerms = v.terms
                if (wantTerms is JsonNull) {
                    if (gotTerms != null) failures += "$name: terms on a chat"
                } else if (gotTerms == null || !sameJson(termsJson(gotTerms), wantTerms)) {
                    failures += "$name: terms ${gotTerms?.let { termsJson(it) }} != $wantTerms"
                }
            } else {
                val reason = want.getValue("reason").jsonPrimitive.content
                if (got !is AttestationVerdict.Refused || got.code.wire != reason) failures += "$name: web says $reason, Android says $got"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size} cases differ from the web:\n" + failures.joinToString("\n"))
    }

    @Test
    fun vectorsCoverEveryRefusalTheWebHas() {
        val verdicts = root.getValue("cases").jsonArray.map { it.jsonObject.getValue("verdict").jsonObject }
        val reasons = verdicts.filter { !it.getValue("ok").jsonPrimitive.boolean }.map { it.getValue("reason").jsonPrimitive.content }.toSet()
        assertEquals(AttestationErrorCode.entries.map { it.wire }.toSet(), reasons)
        assertTrue("accepted cases", verdicts.count { it.getValue("ok").jsonPrimitive.boolean } >= 20)
        assertEquals(ModAttestation.CLOCK_SKEW_MS, root.getValue("clockSkewMs").jsonPrimitive.long)
        assertEquals(ModAttestation.MAX_PAY_WINDOW_MIN.toLong(), root.getValue("maxPayWindowMin").jsonPrimitive.long)
    }

    @Test
    fun signatureOnlyMatchesTheWeb() {
        for (ce in root.getValue("signatureOnly").jsonArray) {
            val c = ce.jsonObject
            val got = ModAttestation.verifyAttestationSignature(c["attestation"], str(c["sig"]), keysOf(c.getValue("keys")))
            assertEquals(c.getValue("name").jsonPrimitive.content, c.getValue("ok").jsonPrimitive.boolean, got)
        }
    }

    @Test
    fun channelIdsMatchTheWeb() {
        for (ce in root.getValue("channels").jsonArray) {
            val c = ce.jsonObject
            assertEquals(c.toString(), c.getValue("channel").jsonPrimitive.content, ChatProtocolV2.channelFor(c.getValue("code").jsonPrimitive.content, c.getValue("kind").jsonPrimitive.content))
        }
    }

    @Test
    fun identityProofsMatchTheWeb() {
        for (ce in root.getValue("identityProofs").jsonArray) {
            val c = ce.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val code = c.getValue("code").jsonPrimitive.content
            val role = ChatRole.of(c.getValue("role").jsonPrimitive.content)!!
            val sp = c.getValue("signPublic").jsonPrimitive.content
            val bp = c.getValue("boxPublic").jsonPrimitive.content
            assertEquals("$name bytes", c.getValue("messageHex").jsonPrimitive.content, ModAttestation.identityProofBytes(code, role, sp, bp).joinToString("") { "%02x".format(it) })
            assertEquals(name, c.getValue("valid").jsonPrimitive.boolean, ModAttestation.identityProofValid(code, role, sp, bp, c.getValue("proof").jsonPrimitive.content))
        }
    }

    @Test
    fun signedIdentityProofVerifies() {
        val me = ChatIdentity.fromSeed(ByteArray(32) { it.toByte() })
        val proof = ModAttestation.signIdentityProof("K7QM-2XRT-9VHD-4NPW", ChatRole.SELLER, me)
        assertTrue(ModAttestation.identityProofValid("K7QM-2XRT-9VHD-4NPW", ChatRole.SELLER, me.signPublic, me.boxPublic, proof))
        assertFalse(ModAttestation.identityProofValid("K7QM-2XRT-9VHD-4NPW", ChatRole.BUYER, me.signPublic, me.boxPublic, proof))
    }

    @Test
    fun instructionsMatchTheWeb() {
        val valid = root.getValue("cases").jsonArray.first { it.jsonObject.getValue("name").jsonPrimitive.content == "valid-buyer" }.jsonObject
        val v = ModAttestation.verifyAttestation(valid["attestation"], valid["sig"], keysOf(valid.getValue("keys")), selfOf(valid.getValue("me").jsonObject))
        val terms = (v as AttestationVerdict.Verified).attestation.terms!!
        for (ce in root.getValue("instructions").jsonArray) {
            val c = ce.jsonObject
            val text = c.getValue("text").jsonPrimitive.content
            assertEquals(c.getValue("sha256").jsonPrimitive.content, ModAttestation.instructionsSha256(text))
            assertEquals(c.getValue("name").jsonPrimitive.content, c.getValue("matchesAttested").jsonPrimitive.boolean, ModAttestation.instructionsMatch(text, terms))
        }
    }

    @Test
    fun verifiedAttestationCarriesWhatTheRuntimeUses() {
        val c = root.getValue("cases").jsonArray.first { it.jsonObject.getValue("name").jsonPrimitive.content == "valid-seller" }.jsonObject
        val v = (ModAttestation.verifyAttestation(c["attestation"], c["sig"], keysOf(c.getValue("keys")), selfOf(c.getValue("me").jsonObject)) as AttestationVerdict.Verified).attestation
        assertEquals(ChatRole.SELLER, v.role)
        assertEquals(v.terms!!.buyerPayout, v.attestedTheirAddress)
        assertEquals(c["attestation"], v.attestation)
        assertEquals(setOf("escrow", "signals"), v.channels.keys)
        assertEquals(ModAttestation.attestationKeys("ab".repeat(32)), listOf(AttestationKey("ab".repeat(32), null, null)))
    }

    @Test
    fun refusalsMapToTheRuntimeFailures() {
        assertEquals("escrow-failed", ModAttestation.escrowFailureFor(AttestationErrorCode.BAD_TIME))
        assertEquals("deal-mismatch", ModAttestation.escrowFailureFor(AttestationErrorCode.WRONG_TERMS))
        for (c in listOf(AttestationErrorCode.BAD_SIGNATURE, AttestationErrorCode.NOT_ME, AttestationErrorCode.WRONG_TRADE, AttestationErrorCode.WRONG_CHANNEL)) {
            assertEquals("participants-mismatch", ModAttestation.escrowFailureFor(c))
        }
    }

    @Test
    fun theOlderCryptoVectorsAgreeToo() {
        // docs/android-crypto-vectors.json section 9, also made by the web's verifyAttestation.
        val text = javaClass.classLoader!!.getResourceAsStream("android-crypto-vectors.json")!!.readBytes().toString(Charsets.UTF_8)
        val section = Json.parseToJsonElement(text).jsonObject.getValue("attestation").jsonObject
        for (ce in section.getValue("cases").jsonArray) {
            val c = ce.jsonObject
            val want = c.getValue("verdict").jsonObject
            val got = ModAttestation.verifyAttestation(
                c["attestation"], c["sig"], ModAttestation.attestationKeys(c.getValue("modSigningPublic").jsonPrimitive.content), selfOf(c.getValue("me").jsonObject),
            )
            val name = c.getValue("name").jsonPrimitive.content
            if (want.getValue("ok").jsonPrimitive.boolean) assertTrue(name, got is AttestationVerdict.Verified)
            else assertEquals(name, want.getValue("reason").jsonPrimitive.content, (got as AttestationVerdict.Refused).code.wire)
        }
    }

    @Test
    fun neverThrowsAndNeverAcceptsOnGarbage() {
        val c = root.getValue("cases").jsonArray.first { it.jsonObject.getValue("name").jsonPrimitive.content == "valid-buyer" }.jsonObject
        val me = selfOf(c.getValue("me").jsonObject)
        val keys = keysOf(c.getValue("keys"))
        for (a in listOf(null, JsonNull, JsonPrimitive(1), Json.parseToJsonElement("""{"v":1e400}"""), Json.parseToJsonElement("{}"))) {
            assertEquals(AttestationVerdict.Refused(AttestationErrorCode.BAD_SIGNATURE), ModAttestation.verifyAttestation(a, c["sig"], keys, me))
        }
        assertEquals(AttestationVerdict.Refused(AttestationErrorCode.BAD_SIGNATURE), ModAttestation.verifyAttestation(c["attestation"], null as String?, keys, me))
        // A moderator role is never a trader's own slot.
        assertEquals(AttestationVerdict.Refused(AttestationErrorCode.NOT_ME), ModAttestation.verifyAttestation(c["attestation"], c["sig"], keys, me.copy(role = ChatRole.MOD)))
    }
}
