package com.x2f.demo

import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.state.EscrowRunRecord
import com.x2f.demo.core.state.EscrowRunStore
import com.x2f.demo.core.state.GraceConfirmModel
import com.x2f.demo.core.state.LienGrace
import com.x2f.demo.core.state.LienWallet
import com.x2f.demo.core.state.LiensCopy
import com.x2f.demo.core.state.LiensModel
import com.x2f.demo.core.state.LiensScreenApi
import com.x2f.demo.core.state.MyLiens
import com.x2f.demo.core.state.OwedLien
import com.x2f.demo.core.state.OwedToMe
import com.x2f.demo.core.state.OwedToPart
import com.x2f.demo.core.state.RecoveryAddressModel
import com.x2f.demo.core.state.RecoveryAddressSigner
import com.x2f.demo.core.state.SignedRecoveryAddress
import com.x2f.demo.core.state.VaultRecoveryAddressSigner
import com.x2f.demo.core.state.asLiensScreenApi
import com.x2f.demo.core.state.isoNow
import com.x2f.demo.core.state.owedToPart
import com.x2f.demo.core.state.owesLead
import com.x2f.demo.core.state.parseLiens
import com.x2f.demo.core.state.pctOf
import com.x2f.demo.core.state.recoveryAddressBytes
import com.x2f.demo.core.state.recoveryAddressStatement
import com.x2f.demo.core.state.showOwedToIntro
import com.x2f.demo.model.DemoRoute
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.util.Base64
import java.util.Collections

private const val code = "7K9M-2QAB-CDEF-GH12"
private const val address = "4AdUndXHHZ6cfufTMvppY6JwXNouMBzSkbLYfpAV5Usx3skxNgYeYTRj5UzqtReoS44qo9mtmXCqY45DJ852K5Jv2684Rge"

/** Liens.tsx, liensApi.ts, liensCopy.ts and lienStatement.ts's recovery address, ported (Liens.kt). */
class LiensTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private fun j(s: String) = Json.parseToJsonElement(s)
    private fun b(n: Long) = BigInteger.valueOf(n)


    private val owes = """{"id":"l1","status":"active","amountAtomic":"1000","recoveredAtomic":"400","remainingAtomic":"600","rateBps":10000,"defaultRateBps":10000,"fromCode":"$code"}"""
    private val owedTo = """{"id":"l2","status":"active","amountAtomic":"1000","recoveredAtomic":"0","remainingAtomic":"1000","fromCode":"$code","recoveryAddressSet":false}"""

    private fun obj(s: String, vararg kv: Pair<String, String>): String {
        val o = j(s).jsonObject
        return JsonObject(o + kv.associate { (k, v) -> k to j(v) }).toString()
    }
    private fun without(s: String, k: String) = JsonObject(j(s).jsonObject - k).toString()
    private fun liens(owesItems: List<String> = emptyList(), owedItems: List<String> = emptyList()) =
        j("""{"owes":[${owesItems.joinToString(",")}],"owedTo":[${owedItems.joinToString(",")}]}""")

    // ------------------------------------------------------------------------------------------ parsing

    @Test
    fun parse_readsBothSides() {
        val m = parseLiens(liens(listOf(owes), listOf(owedTo)))
        assertEquals(OwedLien("l1", "active", b(1000), b(400), b(600), 10_000, code), m.owes.single())
        assertEquals(OwedToMe("l2", "active", b(1000), b(0), b(1000), code, false), m.owedTo.single())
        val g = """{"mode":"grace","method":"Bank transfer","graceUntil":"2026-12-12T10:00:00.000Z","lapsed":false,"paidOffPlatform":false}"""
        assertEquals(LienGrace("grace", "Bank transfer", "2026-12-12T10:00:00.000Z", false, false), parseLiens(liens(listOf(obj(owes, "grace" to g)))).owes.single().grace)
    }

    @Test
    fun parse_refusesTheWholeAnswer_forAnyMalformedField() {
        val bad = listOf(
            liens(listOf(obj(owes, "amountAtomic" to "1000"))),
            liens(listOf(obj(owes, "amountAtomic" to "\"01000\""))),
            liens(listOf(obj(owes, "amountAtomic" to "\"-1\""))),
            liens(listOf(obj(owes, "recoveredAtomic" to "\"1.5\""))),
            liens(listOf(obj(owes, "status" to "\"repaid\""))),
            liens(listOf(obj(owes, "rateBps" to "0"))),
            liens(listOf(obj(owes, "rateBps" to "10001"))),
            liens(listOf(obj(owes, "rateBps" to "\"10000\""))),
            liens(listOf(obj(owes, "rateBps" to "25.5"))),
            liens(listOf(obj(owes, "id" to "\"\""))),
            liens(listOf(without(owes, "fromCode"))),
            liens(listOf(obj(owes, "paidOffPlatform" to "false", "status" to "\"uncollectible\"", "remainingAtomic" to "\"0\""))),
            liens(listOf(obj(owes, "grace" to """{"mode":"later","method":"x","graceUntil":"2026-12-12T10:00:00.000Z","lapsed":false,"paidOffPlatform":false}"""))),
            liens(listOf(obj(owes, "grace" to """{"mode":"grace","method":"","graceUntil":"2026-12-12T10:00:00.000Z","lapsed":false,"paidOffPlatform":false}"""))),
            liens(listOf(obj(owes, "grace" to """{"mode":"grace","method":"x","graceUntil":"soon","lapsed":false,"paidOffPlatform":false}"""))),
            liens(listOf(obj(owes, "grace" to """{"mode":"grace","method":"x","graceUntil":"2026-12-12T10:00:00.000Z","paidOffPlatform":false}"""))),
            liens(listOf(obj(owes, "grace" to "null"))),
            liens(owedItems = listOf(without(owedTo, "recoveryAddressSet"))),
            liens(owedItems = listOf(obj(owedTo, "recoveryAddressSet" to "\"false\""))),
            liens(owedItems = listOf(obj(owedTo, "status" to "\"paid\""))),
            j("""{"owes":[]}"""),
            j("""{"owedTo":[]}"""),
            j("[]"),
        )
        bad.forEach { raw -> assertTrue(raw.toString(), runCatching { parseLiens(raw) }.isFailure) }
        // One good and one bad: nothing, never the good half.
        assertTrue(runCatching { parseLiens(liens(listOf(owes, obj(owes, "id" to "\"l3\"", "rateBps" to "0")))) }.isFailure)
    }

    @Test
    fun parse_theFiguresMustAddUp() {
        // recovered + remaining == amount while collecting.
        assertTrue(runCatching { parseLiens(liens(listOf(obj(owes, "remainingAtomic" to "\"601\"")))) }.isFailure)
        assertTrue(runCatching { parseLiens(liens(owedItems = listOf(obj(owedTo, "recoveredAtomic" to "\"1\"")))) }.isFailure)
        // Written off or paid off the platform: nothing left, never more recovered than owed.
        val off = obj(owes, "status" to "\"uncollectible\"", "remainingAtomic" to "\"0\"")
        assertEquals("uncollectible", parseLiens(liens(listOf(off))).owes.single().status)
        assertTrue(runCatching { parseLiens(liens(listOf(obj(owes, "status" to "\"uncollectible\"")))) }.isFailure)
        assertTrue(runCatching { parseLiens(liens(listOf(obj(owes, "status" to "\"uncollectible\"", "remainingAtomic" to "\"0\"", "recoveredAtomic" to "\"1001\"")))) }.isFailure)
        val paid = obj(owedTo, "paidOffPlatform" to "true", "remainingAtomic" to "\"0\"")
        assertTrue(parseLiens(liens(owedItems = listOf(paid))).owedTo.single().paidOffPlatform)
        assertTrue(runCatching { parseLiens(liens(owedItems = listOf(obj(owedTo, "paidOffPlatform" to "true")))) }.isFailure)
        val gracePaid = obj(owedTo, "remainingAtomic" to "\"0\"", "grace" to """{"mode":"grace","method":"x","graceUntil":"2026-12-12T10:00:00.000Z","lapsed":false,"paidOffPlatform":true}""")
        assertEquals(OwedToPart.PaidOffPlatform, owedToPart(parseLiens(liens(owedItems = listOf(gracePaid))).owedTo.single()))
    }

    // ------------------------------------------------------------------------------------------ copy

    @Test
    fun copy_rateAndLeads() {
        assertEquals("100%", pctOf(10_000))
        assertEquals("25.5%", pctOf(2_550))
        assertEquals("0.01%", pctOf(1))
        assertEquals("50%", pctOf(5_000))
        val l = OwedLien("l1", "active", b(1000), b(400), b(600), 10_000, code)
        assertTrue(owesLead(l).contains("all of it goes to them"))
        assertTrue(owesLead(l.copy(rateBps = 2_550)).contains("25.5% of what you receive"))
        assertEquals(LiensCopy.WRITTEN_OFF, owesLead(l.copy(status = "uncollectible")))
        assertEquals(LiensCopy.GRACE_PAID_DEBTOR, owesLead(l.copy(paidOffPlatform = true)))
        val g = LienGrace("grace", "Bank transfer", "2026-12-12T10:00:00.000Z", lapsed = true, paidOffPlatform = false)
        assertEquals(LiensCopy.graceOwesLapsed("Bank transfer"), owesLead(l.copy(grace = g)))
        assertTrue(owesLead(l.copy(grace = g.copy(lapsed = false))).startsWith("A moderator gave you until "))
        // A grace switched to collecting is the normal notice.
        assertEquals(LiensCopy.owesIntro("100%"), owesLead(l.copy(grace = g.copy(mode = "collect"))))
    }

    @Test
    fun owedTo_parts() {
        val l = OwedToMe("l2", "active", b(1000), b(0), b(1000), code, false)
        assertEquals(OwedToPart.Recovery(collecting = false), owedToPart(l))
        assertEquals(OwedToPart.WrittenOff, owedToPart(l.copy(status = "uncollectible", paidOffPlatform = true)))
        assertEquals(OwedToPart.PaidOffPlatform, owedToPart(l.copy(status = "repaid", paidOffPlatform = true)))
        assertEquals(OwedToPart.Repaid, owedToPart(l.copy(status = "repaid")))
        val g = LienGrace("grace", "x", "2026-12-12T10:00:00.000Z", false, false)
        assertEquals(OwedToPart.Grace, owedToPart(l.copy(grace = g)))
        assertEquals(OwedToPart.Recovery(collecting = true), owedToPart(l.copy(grace = g.copy(mode = "collect"))))
        assertTrue(showOwedToIntro(listOf(l.copy(status = "repaid"), l.copy(status = "suspended"))))
        assertFalse(showOwedToIntro(listOf(l.copy(status = "repaid"), l.copy(status = "uncollectible"))))
    }

    // ------------------------------------------------------------------------------------------ statement and signing

    @Test
    fun statement_isTheWebsGoldenVector() {
        // Made with libsodium-wrappers (crypto_sign_seed_keypair / crypto_sign_detached), seed 01..20.
        val seed = ByteArray(32) { (it + 1).toByte() }
        val (pk, sk) = ChatSodium.ed25519KeyPairFromSeed(seed)
        assertEquals("79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664", pk.joinToString("") { "%02x".format(it) })
        val st = recoveryAddressStatement(code, "seller", address, "2026-12-05T10:00:00.000Z")!!
        val bytes = recoveryAddressBytes(st)
        assertEquals(
            "x2f/lien-recovery-address/v1\u0000" +
                """{"address":"$address","creditorSide":"seller","fromCode":"$code","issuedAt":"2026-12-05T10:00:00.000Z","v":1}""",
            String(bytes, Charsets.UTF_8),
        )
        assertEquals(
            "23d03bfcc885d0a8affdec2680b0ada4a4a987bdd4dd6dafdba0f30a31bdbf287f2c6a2a879e4a2ae236f8e563dd50f81c4e58dcc58fdfaffd334385a0992905",
            ChatSodium.ed25519Sign(sk, bytes).joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun statement_refusesAnythingNotWellFormed() {
        assertNull(recoveryAddressStatement("7k9m2qabcdefgh12", "seller", address, "2026-12-05T10:00:00.000Z"))
        assertNull(recoveryAddressStatement(code, "moderator", address, "2026-12-05T10:00:00.000Z"))
        assertNull(recoveryAddressStatement(code, "seller", "", "2026-12-05T10:00:00.000Z"))
        assertNull(recoveryAddressStatement(code, "seller", "x".repeat(257), "2026-12-05T10:00:00.000Z"))
        assertNull(recoveryAddressStatement(code, "seller", address, "now"))
        assertEquals("2026-12-05T10:00:00.000Z", isoNow(java.time.Instant.parse("2026-12-05T10:00:00Z").toEpochMilli()))
    }

    private class MapVault : SignalsVault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = map[key]
        override fun contains(key: String) = map.containsKey(key)
        override fun write(key: String, value: String) { map[key] = value }
    }

    @Test
    fun signer_usesThisDevicesIdentityAndRole_fromTheTradesRecord() = runBlocking {
        val vault = MapVault()
        val store = EscrowRunStore(vault)
        val seed = ByteArray(32) { (it + 1).toByte() }
        store.save(EscrowRunRecord(code = code, role = "seller", identitySeed = Base64.getEncoder().encodeToString(seed), identityCreatedAt = 1, sizeAtomic = "1"))
        val signer = VaultRecoveryAddressSigner(store)
        val signed = signer.sign(code.lowercase(), address, "2026-12-05T10:00:00.000Z")!!
        assertEquals("seller", (signed.statement["creditorSide"] as JsonPrimitive).content)
        assertEquals(code, (signed.statement["fromCode"] as JsonPrimitive).content)
        assertEquals(
            "23d03bfcc885d0a8affdec2680b0ada4a4a987bdd4dd6dafdba0f30a31bdbf287f2c6a2a879e4a2ae236f8e563dd50f81c4e58dcc58fdfaffd334385a0992905",
            signed.sig,
        )
        // No record of that trade on this device: nothing signed.
        assertNull(signer.sign("AAAA-BBBB-CCCC-DDDD", address, "2026-12-05T10:00:00.000Z"))
        assertNull(signer.sign("not a code", address, "2026-12-05T10:00:00.000Z"))
        assertNull(signer.sign(code, "", "2026-12-05T10:00:00.000Z"))
        // A record whose role does not read is a bad record, never a guess.
        vault.map.replaceAll { _, v -> v.replace("\"seller\"", "\"moderator\"") }
        assertTrue(runCatching { signer.sign(code, address, "2026-12-05T10:00:00.000Z") }.exceptionOrNull() is LocalEscrowException)
    }

    // ------------------------------------------------------------------------------------------ models

    private class Fake : LiensScreenApi {
        var data: () -> MyLiens = { MyLiens(emptyList(), emptyList()) }
        var wallets: () -> List<LienWallet> = { listOf(LienWallet("w1", "Cake", address), LienWallet("w2", "Feather", "8" + address.drop(1))) }
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var onSet: (SignedRecoveryAddress) -> Unit = {}
        var onPaid: () -> Unit = {}
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun liens() = data()
        override suspend fun confirmPaid(id: String) {
            sent += "paid $id"
            gate?.await()
            onPaid()
        }
        override suspend fun wallets() = wallets.invoke()
        override suspend fun setRecoveryAddress(id: String, signed: SignedRecoveryAddress) {
            sent += "address $id ${(signed.statement["address"] as JsonPrimitive).content}"
            gate?.await()
            onSet(signed)
        }
    }

    @Test
    fun liensModel_failsThenRetries() {
        val api = Fake().apply { data = { throw java.io.IOException("down") } }
        val m = LiensModel(api, scope)
        m.load()
        assertTrue(m.state.value.failed)
        assertNull(m.state.value.data)
        api.data = { MyLiens(emptyList(), emptyList()) }
        m.load()
        assertFalse(m.state.value.failed)
        assertNotNull(m.state.value.data)
    }

    private val graceLien = OwedToMe("l2", "active", b(1000), b(0), b(1000), code, false, LienGrace("grace", "Bank transfer", "2026-12-12T10:00:00.000Z", false, false))

    @Test
    fun grace_confirmOnlyAfterTheCheck_once() {
        val api = Fake().apply { gate = CompletableDeferred() }
        var reloads = 0
        val m = GraceConfirmModel(graceLien, api, scope) { reloads++ }
        m.yes()
        assertTrue(api.sent.isEmpty())
        m.ask()
        m.yes()
        m.yes()
        m.notYet()
        assertEquals(listOf("paid l2"), api.sent)
        assertTrue(m.state.value.asking)
        api.gate!!.complete(Unit)
        assertEquals(1, reloads)
        // A lien that is not in grace is never confirmed here.
        val other = GraceConfirmModel(graceLien.copy(grace = graceLien.grace!!.copy(mode = "collect")), Fake(), scope) {}
        other.ask()
        other.yes()
        assertFalse(other.state.value.busy)
    }

    @Test
    fun grace_failureSays() {
        val api = Fake().apply { onPaid = { throw java.io.IOException("down") } }
        val m = GraceConfirmModel(graceLien, api, scope) {}
        m.ask()
        m.yes()
        assertTrue(m.state.value.failed)
        assertFalse(m.state.value.busy)
    }

    private val lien = OwedToMe("l2", "active", b(1000), b(0), b(1000), code, false)

    @Test
    fun recovery_signsThePickedWalletsAddress_thenSends() {
        val api = Fake()
        val signed = mutableListOf<Pair<String, String>>()
        val signer = RecoveryAddressSigner { c, a, at ->
            signed += c to a
            SignedRecoveryAddress(recoveryAddressStatement(c, "seller", a, at)!!, "ab".repeat(64))
        }
        var sets = 0
        val m = RecoveryAddressModel(lien, api, signer, scope, onSet = { sets++ }, now = { "2026-12-05T10:00:00.000Z" })
        assertTrue(m.state.value.open)
        assertEquals(2, m.state.value.wallets?.size)
        m.use()
        assertTrue(api.sent.isEmpty())
        m.pick("w9")
        assertNull(m.state.value.picked)
        m.pick("w2")
        m.use()
        assertEquals(listOf(code to "8" + address.drop(1)), signed)
        assertEquals(listOf("address l2 8${address.drop(1)}"), api.sent)
        assertFalse(m.state.value.open)
        assertEquals(1, sets)
    }

    @Test
    fun recovery_noRecordHere_sendsNothing_andSaysWhichDevice() {
        val api = Fake()
        val m = RecoveryAddressModel(lien, api, { _, _, _ -> null }, scope, onSet = {})
        m.pick("w1")
        m.use()
        assertTrue(api.sent.isEmpty())
        assertEquals(LiensCopy.addressNoRecord(code), m.state.value.note)
        assertTrue(m.state.value.open)
    }

    @Test
    fun recovery_refusals_andOneAtATime() {
        val signer = RecoveryAddressSigner { c, a, at -> SignedRecoveryAddress(recoveryAddressStatement(c, "buyer", a, at)!!, "ab".repeat(64)) }
        val body = ApiErrorBody(error = "recovery-address-refused")
        val api = Fake().apply { onSet = { throw X2fApiException(409, X2fApiError.from(body, null), body, "POST", "/x") } }
        val m = RecoveryAddressModel(lien, api, signer, scope, onSet = {})
        m.pick("w1")
        m.use()
        assertEquals(LiensCopy.ADDRESS_TAKEN, m.state.value.note)
        api.onSet = { throw java.io.IOException("down") }
        m.use()
        assertEquals(LiensCopy.ADDRESS_FAILED, m.state.value.note)
        val slow = Fake().apply { gate = CompletableDeferred() }
        val m2 = RecoveryAddressModel(lien, slow, signer, scope, onSet = {})
        m2.pick("w1")
        m2.use()
        m2.use()
        assertEquals(1, slow.sent.size)
    }

    @Test
    fun recovery_alreadySet_closedUntilChange() {
        val api = Fake()
        var loads = 0
        api.wallets = { loads++; listOf(LienWallet("w1", "Cake", address)) }
        val m = RecoveryAddressModel(lien.copy(recoveryAddressSet = true), api, { _, _, _ -> null }, scope, onSet = {})
        assertFalse(m.state.value.open)
        assertEquals(0, loads)
        m.pick("w1")
        m.use()
        assertTrue(api.sent.isEmpty())
        m.change()
        assertTrue(m.state.value.open)
        assertEquals(1, loads)
    }

    @Test
    fun lienScreenIsSecure() {
        assertTrue(DemoRoute.LIENS in SENSITIVE_ROUTES)
    }

    // ------------------------------------------------------------------------------------------ routes

    @Test
    fun endpoints_callTheWebsRoutes() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                requests += "${req.method.value} ${req.url.encodedPath} $body"
                val (status, text) = when ("${req.method.value} ${req.url.encodedPath}") {
                    "GET /v1/account/liens" -> HttpStatusCode.OK to liens(listOf(owes), listOf(owedTo)).toString()
                    "GET /v1/wallets" -> HttpStatusCode.OK to
                        """[{"id":"w1","app":"cake","label":"Cake","address":"$address","addressEnd":"684Rge","usableFrom":"2026-11-01T00:00:00.000Z","usable":true},
                            {"id":"w2","app":"cake","label":"New","address":"$address","addressEnd":"684Rge","usableFrom":"2026-12-09T00:00:00.000Z","usable":false},
                            {"id":"w3","app":"cake","label":"Member","addressEnd":"684Rge","usableFrom":"2026-11-01T00:00:00.000Z","usable":true}]"""
                    "POST /v1/account/liens/l2/paid" -> HttpStatusCode.OK to """{"status":"repaid","repaidOffPlatformAt":"2026-12-05T10:00:00.000Z"}"""
                    "POST /v1/account/liens/l2/recovery-address" -> HttpStatusCode.NoContent to ""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asLiensScreenApi()
        assertEquals(1, api.liens().owes.size)
        assertEquals(listOf(LienWallet("w1", "Cake", address)), api.wallets())
        api.confirmPaid("l2")
        val st = recoveryAddressStatement(code, "seller", address, "2026-12-05T10:00:00.000Z")!!
        api.setRecoveryAddress("l2", SignedRecoveryAddress(st, "ab".repeat(64)))
        assertTrue(requests.toString(), requests.contains("POST /v1/account/liens/l2/paid {}"))
        val posted = requests.first { it.startsWith("POST /v1/account/liens/l2/recovery-address ") }.substringAfter("recovery-address ")
        assertEquals(JsonObject(mapOf("statement" to st, "sig" to JsonPrimitive("ab".repeat(64)))), j(posted))
    }
}
