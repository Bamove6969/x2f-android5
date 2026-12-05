package com.x2f.demo

import com.x2f.demo.ui.screens.tradeRoomUiOf
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatPrivateLanes
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatPublicKeys
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.ChatState
import com.x2f.demo.core.crypto.ModAttestation
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveChatProblem
import com.x2f.demo.core.state.LiveChatVault
import com.x2f.demo.core.state.LiveTradeConfig
import com.x2f.demo.core.state.LiveTradeGraph
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.ProtocolLiveChatCodec
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * The live trade chat end to end, over MockEngine and the real crypto: LiveTradeGraph.create wires
 * ApiLiveChatSessionSource + ProtocolLiveChatCodec; a fake API plays the server (identity proof and key
 * record checked as chat/routes.ts does, `stale-seq` enforced) and moderation (it signs the chat
 * attestation over the registered identities with a test key the build pins). The peer (seller), the
 * moderator, their lines, the chat key and the peer's key record are the web's golden vectors
 * (chat-v2-vectors.json); this device is the vectors' buyer when the test pins its seed.
 */
class LiveChatFlowTest {
    // ----- golden vectors ------------------------------------------------------------------------

    private val v = Json.parseToJsonElement(resource("chat-v2-vectors.json")).jsonObject
    private val att = Json.parseToJsonElement(resource("attestation-vectors.json")).jsonObject
    private val ids = v.getValue("identities").jsonArray.associate {
        val o = it.jsonObject
        o.getValue("label").jsonPrimitive.content to o.getValue("seed").jsonPrimitive.content
    }
    private val chatV = v.getValue("chat").jsonObject
    private val chat = chatV.getValue("code").jsonPrimitive.content
    private val channel = chatV.getValue("channel").jsonPrimitive.content
    private val tk = chatV.getValue("tk").jsonPrimitive.content.unhex()
    private val seller = ChatIdentity.fromSeed(ids.getValue("seller").unhex())
    private val mod = ChatIdentity.fromSeed(ids.getValue("mod").unhex())
    private val goldenBuyerSeed = ids.getValue("buyer")

    private fun resource(name: String) = javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }

    private fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun sealVector(name: String): JsonElement = Json.parseToJsonElement(
        v.getValue("seal").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == name }.getValue("envelopeJson").jsonPrimitive.content,
    )

    private fun keyRecordVector(name: String): JsonObject = Json.parseToJsonElement(
        v.getValue("keyRecord").jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
            .first { it.getValue("name").jsonPrimitive.content == name }.getValue("recordJson").jsonPrimitive.content,
    ).jsonObject

    private val modLine = Json.parseToJsonElement(v.getValue("modEnvelope").jsonObject.getValue("envelopeJson").jsonPrimitive.content)

    // ----- the build's pinned moderation key (a test key; real Ed25519) ---------------------------

    private val modKeys = ChatSodium.ed25519KeyPairFromSeed(ByteArray(32) { 7 })
    private val modPublic = modKeys.first.hex()
    private val otherKeys = ChatSodium.ed25519KeyPairFromSeed(ByteArray(32) { 9 })
    private val issuedAt = "2026-12-01T12:00:00.000Z"
    private val now = ModAttestation.isoMs(issuedAt)!! + 60_000

    /** The chat clock when set; [now] otherwise. */
    @Volatile private var clockMs: Long? = null

    // ----- fake API ------------------------------------------------------------------------------

    private class Env(val id: Long, val senderRole: String, val envelope: JsonElement, val to: String? = null)

    private val requests = Collections.synchronizedList(mutableListOf<Triple<HttpMethod, String, String?>>())

    /** The buyer's registered identity (what this device posted), or one pre-set by a test. */
    @Volatile private var registered: JsonObject? = null
    @Volatile private var mySignPublicOverride: String? = null
    @Volatile private var disputeOpen = false

    /** `GET /v1/trades/:code`. */
    @Volatile private var tradeView = TRADE_VIEW

    /** The view answers `mySignPublic: null` even once an identity is registered. */
    @Volatile private var hideMySignPublic = false

    /** `self`: the identity POST lands but its answer is a 409 `identity-exists`; `other`: another device's lands first. */
    @Volatile private var identityRace: String? = null

    /** `ok` | `pending` | `refused` | `wrong-key` | `golden` */
    @Volatile private var attestMode = "ok"
    @Volatile private var keyRecord: JsonObject? = null

    /** When set, a POST /key loses the race: this record lands first (the peer's) and the post is 409. */
    @Volatile private var peerWinsRace: JsonObject? = null

    /**
     * The API purged the chat: `all` its endpoints, or only `read` (GET envelopes) or `post` (POST
     * envelopes), answer 410; `404`: all answer 404 `not-found` (not a purge).
     */
    @Volatile private var purge: String? = null

    /** `GET /v1/chats/:chat/lane`: the buyer's lane record (moderation files it on the first grant), or none (404 `no-lane`). */
    @Volatile private var laneRecord: JsonObject? = null

    /** The view's `grants` (`{grant, accepted}` each) and `notice`, as the API serves them (unverified). */
    @Volatile private var viewGrants: List<JsonObject> = emptyList()
    @Volatile private var viewNotice: JsonElement? = null

    /** The chat view (`GET /v1/chats/:chat`, read on every chat refresh) gets no answer: a transient network failure. */
    @Volatile private var chatViewDown = false
    private val envelopes = Collections.synchronizedList(mutableListOf<Env>())
    private var nextId = 100L
    private val pageSize = 2

    private fun store(senderRole: String, envelope: JsonElement, to: String? = null): Long = synchronized(envelopes) {
        val id = nextId++
        envelopes += Env(id, senderRole, envelope, to)
        id
    }

    private fun participants(): ChatParticipants {
        val b = registered!!
        return ChatParticipants(
            ChatPublicKeys(b.getValue("signPublic").jsonPrimitive.content, b.getValue("boxPublic").jsonPrimitive.content),
            seller.publicKeys,
            mod.publicKeys,
        )
    }

    private fun keys(k: ChatPublicKeys) = JsonObject(mapOf("signPublic" to JsonPrimitive(k.signPublic), "boxPublic" to JsonPrimitive(k.boxPublic)))

    /** What moderation signs once both traders registered: exactly the chat channel, no terms. */
    private fun attestationBody(): JsonObject {
        val p = participants()
        return JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(chat),
                "channels" to JsonObject(mapOf("chat" to JsonPrimitive(channel))),
                "participants" to JsonObject(mapOf("buyer" to keys(p.buyer), "seller" to keys(p.seller), "mod" to keys(p.mod))),
                "issuedAt" to JsonPrimitive(issuedAt),
            ),
        )
    }

    private fun signed(body: JsonObject, secret: ByteArray) =
        JsonObject(mapOf("attestation" to body, "sig" to JsonPrimitive(ChatSodium.ed25519Sign(secret, ModAttestation.attestationBytes(body)).hex())))

    private fun api(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            val body = (req.body as? TextContent)?.text
            requests += Triple(req.method, path + (req.url.parameters["after"]?.let { "?after=$it" } ?: ""), body)
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            fun ok(o: JsonElement, s: HttpStatusCode = HttpStatusCode.OK) = respond(o.toString(), s, json)
            fun err(s: HttpStatusCode, code: String) = respond("""{"error":"$code"}""", s, json)
            val get = req.method == HttpMethod.Get
            when {
                path == "/v1/trades/$TRADE" -> respond(tradeView, HttpStatusCode.OK, json)
                path == "/v1/trades/$TRADE/dispute" && !get -> {
                    // disputes/routes.ts: a keyed chat needs the disputer's grant of its key, checked against the
                    // attested identity and the key record the API holds.
                    val b = Json.parseToJsonElement(body!!).jsonObject
                    val grant = b["grant"]?.takeUnless { it is JsonNull }
                    if (grant == null) {
                        err(HttpStatusCode.BadRequest, "grant-required")
                    } else {
                        val g = runCatching { ChatPrivateLanes.verifyChatGrant(grant, channel, participants()) }.getOrNull()
                        val held = keyRecord?.getValue("tkh")?.jsonPrimitive?.content
                        if (g == null || g.by != ChatRole.BUYER || g.tkh != held) err(HttpStatusCode.BadRequest, "bad-grant") else respond(OPENED_DISPUTE, HttpStatusCode.Created, json)
                    }
                }
                path == "/v1/trades/$TRADE/ruling-statement" -> respond("", HttpStatusCode.NoContent)
                path.startsWith("/v1/chats/$chat") && (
                    purge == "all" ||
                        (purge == "read" && get && path == "/v1/chats/$chat/envelopes") ||
                        (purge == "post" && !get && path == "/v1/chats/$chat/envelopes")
                    ) -> err(HttpStatusCode.Gone, "chat-purged")
                path.startsWith("/v1/chats/$chat") && purge == "404" -> err(HttpStatusCode.NotFound, "not-found")
                path == "/v1/chats/$chat" && get && chatViewDown -> throw java.io.IOException("offline")
                path == "/v1/trades/$TRADE/chat" -> respond("""{"chat":"$chat","role":"buyer"}""", HttpStatusCode.OK, json)
                path == "/v1/chats/$chat" -> {
                    val mine = if (hideMySignPublic) null else mySignPublicOverride ?: registered?.get("signPublic")?.jsonPrimitive?.content
                    ok(
                        JsonObject(
                            mapOf(
                                "chat" to JsonPrimitive(chat), "role" to JsonPrimitive("buyer"), "offerId" to JsonPrimitive("o1"),
                                "disputeOpen" to JsonPrimitive(disputeOpen), "mySignPublic" to (mine?.let { JsonPrimitive(it) } ?: JsonNull),
                                "grants" to JsonArray(viewGrants), "notice" to (viewNotice ?: JsonNull),
                                "createdAt" to JsonPrimitive(issuedAt),
                            ),
                        ),
                    )
                }
                path == "/v1/chats/$chat/identity" -> {
                    val b = Json.parseToJsonElement(body!!).jsonObject
                    // chat/routes.ts: the proof over chatIdentityProofBytes, then one identity per role.
                    val proofOk = ChatSodium.ed25519Verify(
                        b.getValue("proof").jsonPrimitive.content.unhex(),
                        ChatProtocolV2.chatIdentityProofBytes(chat, ChatRole.BUYER, b.getValue("signPublic").jsonPrimitive.content, b.getValue("boxPublic").jsonPrimitive.content),
                        b.getValue("signPublic").jsonPrimitive.content.unhex(),
                    )
                    when {
                        !proofOk -> err(HttpStatusCode.BadRequest, "bad-proof")
                        identityRace != null -> {
                            registered = if (identityRace == "self") b else keys(mod.publicKeys)
                            identityRace = null
                            err(HttpStatusCode.Conflict, "identity-exists")
                        }
                        registered != null -> err(HttpStatusCode.Conflict, "identity-exists")
                        else -> {
                            registered = b
                            respond("""{"ok":true,"role":"buyer"}""", HttpStatusCode.Created, json)
                        }
                    }
                }
                path == "/v1/chats/$chat/attestation" -> when {
                    attestMode == "refused" -> err(HttpStatusCode.Conflict, "attestation-refused")
                    attestMode == "pending" || registered == null -> respond("""{"status":"pending"}""", HttpStatusCode.Accepted, json)
                    attestMode == "wrong-key" -> ok(signed(attestationBody(), otherKeys.second))
                    attestMode == "golden" -> {
                        val c = att.getValue("cases").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "valid-chat-buyer" }
                        ok(JsonObject(mapOf("attestation" to c.getValue("attestation"), "sig" to c.getValue("sig"))))
                    }
                    else -> ok(signed(attestationBody(), modKeys.second))
                }
                path == "/v1/chats/$chat/key" && get -> keyRecord?.let { ok(JsonObject(mapOf("record" to it))) } ?: err(HttpStatusCode.NotFound, "no-key")
                path == "/v1/chats/$chat/key" -> {
                    peerWinsRace?.let {
                        keyRecord = it
                        peerWinsRace = null
                    }
                    if (keyRecord != null) {
                        err(HttpStatusCode.Conflict, "key-exists")
                    } else {
                        val rec = try {
                            ChatProtocolV2.verifyChatKeyRecord(Json.parseToJsonElement(body!!), channel, participants())
                        } catch (_: Exception) {
                            null
                        }
                        if (rec == null || rec.getValue("by").jsonPrimitive.content != "buyer") {
                            err(HttpStatusCode.BadRequest, "bad-key-record")
                        } else {
                            keyRecord = rec
                            respond("""{"ok":true}""", HttpStatusCode.Created, json)
                        }
                    }
                }
                path == "/v1/chats/$chat/lane" && get -> laneRecord?.let { ok(JsonObject(mapOf("record" to it))) } ?: err(HttpStatusCode.NotFound, "no-lane")
                path == "/v1/chats/$chat/grant" -> {
                    // chat/routes.ts: the caller's grant, checked against the attested buyer identity.
                    val g = runCatching { ChatPrivateLanes.verifyChatGrant(Json.parseToJsonElement(body!!), channel, participants()) }.getOrNull()
                    if (g == null || g.by != ChatRole.BUYER) err(HttpStatusCode.BadRequest, "bad-grant") else respond("""{"ok":true}""", HttpStatusCode.Created, json)
                }
                path == "/v1/chats/$chat/envelopes" && get -> {
                    val after = req.url.parameters["after"]?.toLong() ?: 0L
                    // The API serves the shared chat and the caller's own lane only.
                    val rest = synchronized(envelopes) { envelopes.filter { it.id > after && (it.to == null || it.to == "buyer") } }
                    val page = rest.take(pageSize)
                    ok(
                        JsonObject(
                            mapOf(
                                "envelopes" to JsonArray(
                                    page.map {
                                        JsonObject(
                                            mapOf(
                                                "id" to JsonPrimitive(it.id.toString()), "senderRole" to JsonPrimitive(it.senderRole), "to" to (it.to?.let { t -> JsonPrimitive(t) } ?: JsonNull),
                                                "envelope" to it.envelope, "at" to JsonPrimitive(issuedAt),
                                            ),
                                        )
                                    },
                                ),
                                "more" to JsonPrimitive(rest.size > pageSize),
                            ),
                        ),
                    )
                }
                path == "/v1/chats/$chat/envelopes" && ProtocolLiveChatCodec.isV3(Json.parseToJsonElement(body!!)) -> {
                    // chat/routes.ts (private lanes): v3 from = to = the caller's role, the lane exists, a dispute is
                    // open, the moderator wrote in the lane first (D2), seq above the caller's last in the lane.
                    val e = Json.parseToJsonElement(body).jsonObject
                    val laneTop = synchronized(envelopes) { envelopes.filter { it.senderRole == "buyer" && it.to == "buyer" }.maxOfOrNull { it.envelope.jsonObject.getValue("seq").jsonPrimitive.content.toLong() } }
                    val modWrote = synchronized(envelopes) { envelopes.any { it.senderRole == "mod" && it.to == "buyer" } }
                    val seq = e.getValue("seq").jsonPrimitive.content.toLong()
                    when {
                        e["from"]?.jsonPrimitive?.content != "buyer" || e["to"]?.jsonPrimitive?.content != "buyer" -> err(HttpStatusCode.BadRequest, "bad-envelope")
                        laneRecord == null || !disputeOpen || !modWrote -> err(HttpStatusCode.Conflict, "no-lane")
                        laneTop != null && seq <= laneTop -> err(HttpStatusCode.Conflict, "stale-seq")
                        else -> respond("""{"id":"${store("buyer", e, to = "buyer")}"}""", HttpStatusCode.Created, json)
                    }
                }
                path == "/v1/chats/$chat/envelopes" -> {
                    val e = Json.parseToJsonElement(body!!)
                    // chat/routes.ts: a keyed chat takes v2 only, from the session's role, seq above its last.
                    val h = ChatProtocolV2.checkChatEnvelopeV2(e, channel)
                    val top = synchronized(envelopes) {
                        envelopes.filter { it.senderRole == "buyer" && it.to == null }.maxOfOrNull { ChatProtocolV2.checkChatEnvelopeV2(it.envelope, channel).seq }
                    }
                    if (h.from != ChatRole.BUYER) err(HttpStatusCode.BadRequest, "bad-envelope")
                    else if (top != null && h.seq <= top) err(HttpStatusCode.Conflict, "stale-seq")
                    else respond("""{"id":"${store("buyer", e)}"}""", HttpStatusCode.Created, json)
                }
                else -> err(HttpStatusCode.NotFound, "not-found")
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    // ----- device --------------------------------------------------------------------------------

    private class MemVault : LiveChatVault, LocalEscrowVault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()

        /** Entries present but undecryptable (a regenerated Keystore key): read gives null, contains true. */
        val lost: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        override fun read(key: String): String? = if (key in lost) null else map[key]
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun write(key: String, value: String) {
            map[key] = value
        }
        /** Keys whose erase fails (a Keystore / SharedPreferences error mid-purge): the entry stays. */
        val failRemove: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        override fun remove(key: String) {
            if (key in failRemove) throw IllegalStateException("keystore busy")
            map.remove(key)
        }
    }

    private val chatVault = MemVault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val graphs = mutableListOf<LiveTradeGraph>()

    @After
    fun tearDown() {
        graphs.forEach { it.close() }
        scope.cancel()
    }

    private fun graph(modKey: String = modPublic, seed: String? = null): LiveTradeGraph = LiveTradeGraph.create(
        pinVault = PayoutPinStoreTest.FakePinVault(),
        escrowVault = MemVault(),
        api = api(),
        cookies = X2fCookieJar(),
        baseUrlProvider = { "https://x2f.example" },
        scope = scope,
        config = LiveTradeConfig(modKey, FeeWallets("feeWalletPlaceholder", "payrollWalletPlaceholder")),
        connector = { _, _ -> awaitCancellation() },
        chatVault = chatVault,
        chatClock = { clockMs ?: now },
        chatSeed = { seed?.unhex() ?: ChatSodium.randomBytes(32) },
    ).also { graphs += it }

    private fun room(g: LiveTradeGraph = graph()): LiveTradeViewModel = g.roomFor(TRADE)

    private fun await(vm: LiveTradeViewModel, what: String, ok: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok()) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what; state=${vm.state.value}", e)
        }
    }

    /** The room loaded: the trade, the chat id and either the first envelope page or the chat's problem (then nothing is read). */
    private fun loaded(vm: LiveTradeViewModel) = await(vm, "trade and chat") {
        val s = vm.state.value
        !s.loading && s.trade != null && s.chatId != null && (s.chatProblem != null || count(HttpMethod.Get, "/v1/chats/$chat/envelopes") >= 1)
    }

    private fun noEnvelopeRead() = assertEquals(0, count(HttpMethod.Get, "/v1/chats/$chat/envelopes"))

    private fun count(m: HttpMethod, path: String) = synchronized(requests) { requests.count { it.first == m && it.second.substringBefore('?') == path } }

    private fun posted(path: String) = synchronized(requests) { requests.filter { it.first == HttpMethod.Post && it.second == path }.map { it.third!! } }

    private fun ownSeqs() = synchronized(envelopes) { envelopes.filter { it.senderRole == "buyer" && it.to == null }.map { ChatProtocolV2.checkChatEnvelopeV2(it.envelope, channel).seq } }

    /** The peer (the vectors' seller) opens a line with the chat key, as the web would. */
    private fun peerOpens(e: JsonElement, key: ByteArray = tk): String =
        ChatProtocolV2.openChatMessage(e, ChatState.new(channel), participants(), key, modMayPost = false).first.text

    private fun lastOwn(): JsonElement = synchronized(envelopes) { envelopes.last { it.senderRole == "buyer" && it.to == null }.envelope }

    private fun send(vm: LiveTradeViewModel, text: String) = runBlocking { vm.sendChat(text) }

    private fun noChatTraffic() {
        assertEquals(0, count(HttpMethod.Get, "/v1/chats/$chat/key"))
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/key"))
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
    }

    // ----- attestation gate ----------------------------------------------------------------------

    @Test
    fun attestationRefusedByModeration_noChat_nothingKeyedOrSent() {
        attestMode = "refused"
        synchronized(envelopes) { store("seller", sealVector("seller-unicode")) }
        val vm = room()
        loaded(vm)
        await(vm, "problem") { vm.state.value.chatProblem == LiveChatProblem.REFUSED }
        assertEquals(LiveActionResult.Refused(LiveChatProblem.REFUSED), send(vm, "hello"))
        assertTrue(vm.state.value.messages.isEmpty())
        noEnvelopeRead()
        noChatTraffic()
    }

    @Test
    fun attestationSignedByAnotherKey_orNamingOtherIdentities_isRefused_noChat() {
        for (mode in listOf("wrong-key", "golden")) {
            attestMode = mode
            registered = null
            requests.clear()
            chatVault.map.clear()
            // golden: the web's own signed chat attestation (another chat, other identities), with the build
            // pinning the key that really signed it: the signature checks out, the slot does not (not-me).
            val key = if (mode == "golden") att.getValue("modSigningPublic").jsonPrimitive.content else modPublic
            val vm = room(graph(modKey = key))
            loaded(vm)
            await(vm, "problem $mode") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
            assertEquals(mode, LiveActionResult.Refused(LiveChatProblem.SECURITY), send(vm, "hello"))
            noChatTraffic()
            // Nothing unverified was kept: no attestation in the vault.
            assertFalse(mode, chatVault.map.values.any { it.contains("\"attestation\"") })
        }
    }

    @Test
    fun unconfiguredBuild_isTheUnavailableCodec_andMakesNoChatSessionRequest() {
        val g = graph(modKey = "")
        assertEquals(UnavailableLiveChatCodec, g.chatCodec)
        val vm = room(g)
        loaded(vm)
        assertEquals(UnavailableLiveChatCodec.REASON, vm.state.value.chatProblem)
        assertEquals(LiveActionResult.Refused(UnavailableLiveChatCodec.REASON), send(vm, "hello"))
        assertEquals(0, count(HttpMethod.Get, "/v1/chats/$chat"))
        noEnvelopeRead()
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/identity"))
        assertTrue(chatVault.map.isEmpty())
        noChatTraffic()
    }

    @Test
    fun attestationPending_waitsWithoutKeying_thenComesUpOnTheNextRead() {
        attestMode = "pending"
        val vm = room()
        loaded(vm)
        await(vm, "pending") { vm.state.value.chatProblem == LiveChatProblem.PENDING }
        noChatTraffic()
        attestMode = "ok"
        vm.refresh()
        await(vm, "ready") { vm.state.value.chatProblem == null && count(HttpMethod.Post, "/v1/chats/$chat/key") == 1 }
    }

    // ----- identity ------------------------------------------------------------------------------

    @Test
    fun registersTheChatIdentity_withTheWebsExactBody_onceAndKeepsItsSeedInTheVault() {
        val vm = room()
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        val body = Json.parseToJsonElement(posted("/v1/chats/$chat/identity").single()).jsonObject
        assertEquals(setOf("signPublic", "boxPublic", "proof"), body.keys)
        val seedHex = chatVault.map.getValue("x2f.chat.identity.v1.$chat")
        val me = ChatIdentity.fromSeed(seedHex.unhex())
        assertEquals(me.signPublic, body.getValue("signPublic").jsonPrimitive.content)
        assertEquals(me.boxPublic, body.getValue("boxPublic").jsonPrimitive.content)
        assertEquals(ChatProtocolV2.signChatIdentity(me, chat, ChatRole.BUYER), body.getValue("proof").jsonPrimitive.content)
        // Registered once: later reads (and a new room on the same vault) do not post it again.
        vm.refresh()
        await(vm, "second read") { count(HttpMethod.Get, "/v1/chats/$chat") >= 2 }
        loaded(room(graph()))
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        // The vault never holds the chat key, only its fingerprint.
        assertFalse(chatVault.map.values.any { it.contains(chatV.getValue("tk").jsonPrimitive.content) })
    }

    @Test
    fun anotherDeviceHoldsTheRole_noIdentityIsMadeOrPosted() {
        mySignPublicOverride = mod.signPublic
        val vm = room()
        loaded(vm)
        await(vm, "other device") { vm.state.value.chatProblem == LiveChatProblem.OTHER_DEVICE }
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/identity"))
        assertFalse(chatVault.map.containsKey("x2f.chat.identity.v1.$chat"))
        assertEquals(LiveActionResult.Refused(LiveChatProblem.OTHER_DEVICE), send(vm, "hello"))
        noChatTraffic()
    }

    // ----- opening a dispute (web dispute/api.ts openDispute: the grant-required retry) --------------

    @Test
    fun openingADispute_onAKeyedChat_isSentAgainOnceWithThisTradersSignedGrantOfTheChatKey() {
        tradeView = PAID_VIEW
        val vm = room()
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null && keyRecord != null }
        val r = runBlocking { vm.openDispute("paid", "I paid at 10:02") }
        assertEquals(LiveActionResult.Done, r)
        val sent = posted("/v1/trades/$TRADE/dispute").map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(2, sent.size)
        assertNull(sent[0]["grant"]?.takeUnless { it is JsonNull })
        assertEquals("paid", sent[1].getValue("reason").jsonPrimitive.content)
        assertEquals("I paid at 10:02", sent[1].getValue("note").jsonPrimitive.content)
        // The grant: signed by the attested buyer identity, of the key the chat uses, opened only by the moderator.
        val g = ChatPrivateLanes.verifyChatGrant(sent[1].getValue("grant"), channel, participants())
        assertEquals(ChatRole.BUYER, g.by)
        assertEquals(keyRecord!!.getValue("tkh").jsonPrimitive.content, g.tkh)
        // The attested moderator opens the wrap with its own box secret, and finds the very key the chat uses
        // (the one the seller reads from the key record); the seller's box secret does not open it.
        val wrap = sent[1].getValue("grant").jsonObject["wrap"]
        val modTk = ChatProtocolV2.unwrapChatKey(mod, wrap, g.tkh)
        val chatTk = ChatProtocolV2.chatKeyOf(keyRecord!!, channel, ChatRole.SELLER, seller, participants())
        assertTrue(modTk.contentEquals(chatTk))
        assertEquals(g.tkh, ChatProtocolV2.chatKeyHash(modTk))
        assertTrue(runCatching { ChatProtocolV2.unwrapChatKey(seller, wrap, g.tkh) }.isFailure)
        assertEquals("ABCDEFGHJ", vm.state.value.openedDispute?.incidentId)
    }

    @Test
    fun openingADispute_beforeTheChatHasASession_makesNoGrantAndSendsNothingMore() {
        tradeView = PAID_VIEW
        attestMode = "pending"
        val vm = room()
        loaded(vm)
        val r = runBlocking { vm.openDispute("paid", "") }
        // A pending attestation is the chat's own problem, not "open the chat": the neutral refusal.
        assertEquals(LiveActionResult.Failed("grant-unavailable"), r)
        assertEquals(1, posted("/v1/trades/$TRADE/dispute").size)
        assertNull(vm.state.value.openedDispute)
    }

    // ----- key record ----------------------------------------------------------------------------

    @Test
    fun keyRecordCreatedByUs_isPostedSigned_andThePeerReadsOurLineWithIt() {
        val vm = room()
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        val record = Json.parseToJsonElement(posted("/v1/chats/$chat/key").single())
        // The peer checks it against the attested buyer identity and opens its own copy of the key.
        val peerTk = ChatProtocolV2.chatKeyOf(record, channel, ChatRole.SELLER, seller, participants())
        assertEquals(record.jsonObject.getValue("tkh").jsonPrimitive.content, ChatProtocolV2.chatKeyHash(peerTk))
        assertEquals(LiveActionResult.Done, send(vm, "  hi there  "))
        assertEquals("  hi there  ", peerOpens(lastOwn(), peerTk))
        assertEquals(listOf(0L), ownSeqs())
        // Our own line reads back in the room.
        await(vm, "own line") { vm.state.value.messages.any { it.mine && it.text == "  hi there  " } }
    }

    @Test
    fun keyRecordCreatedByThePeer_isVerifiedAndUsed_goldenRecordAndLines() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        synchronized(envelopes) { store("seller", sealVector("seller-unicode")) }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        val expected = v.getValue("seal").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "seller-unicode" }.getValue("text").jsonPrimitive.content
        await(vm, "peer line") { vm.state.value.messages.singleOrNull()?.text == expected }
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/key"))
        assertEquals(LiveActionResult.Done, send(vm, "reply"))
        assertEquals("reply", peerOpens(lastOwn()))
    }

    @Test
    fun keyRecordRace_thePeersWins_andIsTheOneUsed() {
        peerWinsRace = keyRecordVector("fixed-buyer-reads")
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        assertEquals(1, count(HttpMethod.Post, "/v1/chats/$chat/key"))
        assertEquals(LiveActionResult.Done, send(vm, "after the race"))
        assertEquals("after the race", peerOpens(lastOwn()))
    }

    @Test
    fun aSharedLineTheServerFilesInALane_isNotOpened_andTheServersToNeverMarksItPrivate() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        synchronized(envelopes) { store("seller", sealVector("seller-unicode"), to = "buyer") }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "the line") { vm.state.value.messages.size == 1 }
        val m = vm.state.value.messages.single()
        assertNull(m.text)
        assertFalse(m.privateLane)
        assertFalse(tradeRoomUiOf(vm.state.value).messages.single().privateLane)
    }

    @Test
    fun aForgedKeyRecord_isASecurityFailure_andNothingIsRead() {
        keyRecord = keyRecordVector("signed-by-stranger")
        synchronized(envelopes) { store("seller", sealVector("seller-unicode")) }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "security") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(LiveActionResult.Refused(LiveChatProblem.SECURITY), send(vm, "hello"))
        assertTrue(vm.state.value.messages.isEmpty())
        noEnvelopeRead()
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
    }

    // ----- send, cold re-read and resync ---------------------------------------------------------

    @Test
    fun send_afterAColdReRead_goesPastEverySeqThisDeviceSent_andSendsTheTextUntrimmed() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        // This identity's earlier lines (the web vectors' buyer, seqs 0..2) and the peer's, over 3 pages.
        synchronized(envelopes) {
            listOf("buyer-hello", "buyer-allowed-hidden", "buyer-bucket-edge-255").forEach { store("buyer", sealVector(it)) }
            store("seller", sealVector("seller-unicode"))
        }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "four lines") { vm.state.value.messages.count { it.text != null } == 4 }
        val before = synchronized(requests) { requests.size }
        assertEquals(LiveActionResult.Done, send(vm, "  spaced  "))
        // The send re-read the chat from its first envelope (no `after`) before posting.
        val after = synchronized(requests) { requests.drop(before) }
        val coldRead = after.indexOfFirst { it.first == HttpMethod.Get && it.second == "/v1/chats/$chat/envelopes" }
        val post = after.indexOfFirst { it.first == HttpMethod.Post && it.second == "/v1/chats/$chat/envelopes" }
        assertTrue("cold read before the post: $after", coldRead in 0 until post)
        assertEquals(listOf(0L, 1L, 2L, 3L), ownSeqs())
        assertEquals("  spaced  ", peerOpens(lastOwn()))
        // A blank line is not sent.
        assertEquals(LiveActionResult.Refused("empty"), send(vm, " \n "))
    }

    @Test
    fun afterAStateReset_theNextSendColdReadsAgain_andNeverReusesASeq() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        synchronized(envelopes) { listOf("buyer-hello", "buyer-allowed-hidden").forEach { store("buyer", sealVector(it)) } }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        assertEquals(LiveActionResult.Done, send(vm, "one"))
        assertEquals(listOf(0L, 1L, 2L), ownSeqs())
        // The saved chat state is lost (a cleared or corrupt record): the codec must not seal from seq 0.
        assertNotNull(chatVault.map.remove("x2f.chat.state.v2.$channel"))
        assertEquals(LiveActionResult.Done, send(vm, "two"))
        assertEquals(listOf(0L, 1L, 2L, 3L), ownSeqs())
        assertEquals("two", peerOpens(lastOwn()))
        // A corrupt one, the same.
        chatVault.map["x2f.chat.state.v2.$channel"] = "{not json"
        assertEquals(LiveActionResult.Done, send(vm, "three"))
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L), ownSeqs())
    }

    @Test
    fun reload_aNewProcessOnTheSameVault_reVerifiesShowsTheChatAgainAndGoesOn() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        synchronized(envelopes) { store("seller", sealVector("seller-unicode")) }
        val first = room(graph(seed = goldenBuyerSeed))
        loaded(first)
        assertEquals(LiveActionResult.Done, send(first, "before restart"))
        graphs.forEach { it.close() }
        val attestationReads = count(HttpMethod.Get, "/v1/chats/$chat/attestation")
        // A new process: nothing in memory, the same vault (identity, record with the pinned tkh, state).
        val vm = room(graph(seed = null))
        loaded(vm)
        await(vm, "lines again") { vm.state.value.messages.map { it.text } .let { it.size == 2 && it.all { t -> t != null } } }
        assertEquals("before restart", vm.state.value.messages.last { it.mine }.text)
        // The stored attestation is verified again on the device, not fetched again; nothing re-registered.
        assertEquals(attestationReads, count(HttpMethod.Get, "/v1/chats/$chat/attestation"))
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        assertEquals(LiveActionResult.Done, send(vm, "after restart"))
        assertEquals(listOf(0L, 1L), ownSeqs())
        assertEquals("after restart", peerOpens(lastOwn()))
    }

    @Test
    fun reload_whenTheServerSwapsTheKeyRecord_thePinRefusesIt() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        loaded(room(graph(seed = goldenBuyerSeed)))
        graphs.forEach { it.close() }
        // A validly signed record (by the attested seller) of ANOTHER key: the API cannot change the chat key.
        keyRecord = ChatProtocolV2.makeChatKeyRecord(channel, ChatRole.SELLER, chatV.getValue("otherTk").jsonPrimitive.content.unhex(), seller, participants())
        val vm = room(graph())
        loaded(vm)
        await(vm, "security") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(LiveActionResult.Refused(LiveChatProblem.SECURITY), send(vm, "hello"))
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
    }

    // ----- moderator lines -----------------------------------------------------------------------

    @Test
    fun aModeratorLine_isShownOnlyOnceADisputeIsOpen_andStaysAfterItCloses() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        synchronized(envelopes) {
            store("mod", modLine)
            store("seller", sealVector("seller-unicode"))
        }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "peer line") { vm.state.value.messages.any { it.senderRole == "seller" && it.text != null } }
        // No dispute: the moderator's line is not shown at all (not even as unreadable).
        assertTrue(vm.state.value.messages.none { it.senderRole == "mod" })
        disputeOpen = true
        vm.refresh()
        await(vm, "mod line") { vm.state.value.messages.any { it.senderRole == "mod" && it.text == "A moderator has joined." } }
        // In the server's order: the moderator's line first.
        assertEquals("mod", vm.state.value.messages.first().senderRole)
        // The dispute closes: a line the device took during it is still shown, after a restart too.
        disputeOpen = false
        graphs.forEach { it.close() }
        val again = room(graph())
        loaded(again)
        await(again, "mod line after") { again.state.value.messages.any { it.senderRole == "mod" && it.text == "A moderator has joined." } }
    }

    // ----- vault entries that exist but cannot be read (review B1) --------------------------------

    private val seedKey get() = "x2f.chat.identity.v1.$chat"
    private val recordKey get() = "x2f.chat.record.v1.$chat"

    /** A first room registers, keys and pins; then its process ends. */
    private fun firstRun() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        assertTrue(chatVault.map.getValue(recordKey).contains("\"tkh\""))
        graphs.forEach { it.close() }
    }

    private fun assertSecurityAndUntouched(what: String) {
        val record = chatVault.map[recordKey]
        val seed = chatVault.map[seedKey]
        val vm = room(graph())
        loaded(vm)
        await(vm, what) { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(what, LiveActionResult.Refused(LiveChatProblem.SECURITY), send(vm, "hello"))
        assertEquals(what, 1, posted("/v1/chats/$chat/identity").size)
        assertEquals(what, 1, count(HttpMethod.Get, "/v1/chats/$chat/key"))
        assertEquals(what, 0, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
        assertEquals(what, record, chatVault.map[recordKey])
        assertEquals(what, seed, chatVault.map[seedKey])
    }

    @Test
    fun aSeedThatCannotBeDecrypted_withARegisteredRecord_isSecurity_neverANewIdentity() {
        firstRun()
        chatVault.lost += seedKey
        // As the API would answer had it lost the key too: nothing tells the device it is registered.
        hideMySignPublic = true
        assertSecurityAndUntouched("seed lost")
    }

    @Test
    fun seedAndRecordBothUndecryptable_isSecurity_notAnotherDevice() {
        firstRun()
        chatVault.lost += seedKey
        chatVault.lost += recordKey
        assertSecurityAndUntouched("both lost")
    }

    @Test
    fun aSeedWithoutItsRecord_isSecurity() {
        firstRun()
        chatVault.map.remove(recordKey)
        hideMySignPublic = true
        val seed = chatVault.map[seedKey]
        val vm = room(graph())
        loaded(vm)
        await(vm, "security") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        assertEquals(seed, chatVault.map[seedKey])
        assertFalse(chatVault.map.containsKey(recordKey))
    }

    /*
     * Each guard alone (the layers above also cover each other): an entry that exists but cannot be read
     * is never taken for a missing one, whatever the other entry is.
     */

    @Test
    fun aLostSeed_withNoRecord_isSecurity_neverStartedOver() {
        firstRun()
        chatVault.lost += seedKey
        chatVault.map.remove(recordKey)
        hideMySignPublic = true
        val seed = chatVault.map[seedKey]
        val vm = room(graph())
        loaded(vm)
        await(vm, "security") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        assertEquals(seed, chatVault.map[seedKey])
        assertFalse(chatVault.map.containsKey(recordKey))
    }

    @Test
    fun aLostRecord_withNoSeed_isSecurity_neverStartedOver() {
        firstRun()
        chatVault.lost += recordKey
        chatVault.map.remove(seedKey)
        hideMySignPublic = true
        val record = chatVault.map[recordKey]
        val vm = room(graph())
        loaded(vm)
        await(vm, "security") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        assertEquals(record, chatVault.map[recordKey])
        assertFalse(chatVault.map.containsKey(seedKey))
    }

    @Test
    fun aRegisteredRecordWhoseSeedIsGone_isSecurity_neverANewIdentity() {
        firstRun()
        chatVault.map.remove(seedKey)
        hideMySignPublic = true
        val record = chatVault.map[recordKey]
        val vm = room(graph())
        loaded(vm)
        await(vm, "security") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        assertEquals(record, chatVault.map[recordKey])
        assertFalse(chatVault.map.containsKey(seedKey))
    }

    @Test
    fun aMalformedSeed_isSecurity_notANetworkProblem() {
        firstRun()
        chatVault.map[seedKey] = "not hex"
        assertSecurityAndUntouched("malformed seed")
    }

    @Test
    fun anUnregisteredRecordWithoutASeed_startsOver() {
        // A first run that saved its record and died before its seed: nothing was registered anywhere.
        chatVault.map[recordKey] = """{"role":"buyer","identityCreatedAtMs":1}"""
        val vm = room()
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        assertEquals(1, posted("/v1/chats/$chat/identity").size)
        assertTrue(chatVault.map.containsKey(seedKey))
        assertFalse(chatVault.map.getValue(recordKey).contains("\"identityCreatedAtMs\":1,"))
    }

    // ----- no session, no read (review B2) ---------------------------------------------------------

    @Test
    fun linesPostedWhileTheSessionIsPending_areReadOnceItIsUp() {
        attestMode = "pending"
        keyRecord = keyRecordVector("fixed-buyer-reads")
        synchronized(envelopes) { store("seller", sealVector("seller-unicode")) }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "pending") { vm.state.value.chatProblem == LiveChatProblem.PENDING }
        assertTrue(vm.state.value.messages.isEmpty())
        noEnvelopeRead()
        attestMode = "ok"
        vm.refresh()
        await(vm, "readable") { vm.state.value.messages.singleOrNull()?.text?.isNotEmpty() == true && vm.state.value.chatProblem == null }
    }

    // ----- who holds the role --------------------------------------------------------------------

    @Test
    fun anotherDeviceTakesTheRoleLater_theSessionIsDropped_andNothingIsSent() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        mySignPublicOverride = mod.signPublic
        vm.refresh()
        await(vm, "other device") { vm.state.value.chatProblem == LiveChatProblem.OTHER_DEVICE }
        assertEquals(LiveActionResult.Refused(LiveChatProblem.OTHER_DEVICE), send(vm, "hello"))
        assertEquals(0, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
    }

    @Test
    fun identityExists409_ourOwnLanded_goesOn_anotherDevicesLanded_isOtherDevice() {
        identityRace = "self"
        val vm = room()
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        assertEquals(LiveActionResult.Done, send(vm, "mine landed"))
        graphs.forEach { it.close() }

        chatVault.map.clear()
        registered = null
        identityRace = "other"
        val other = room(graph())
        loaded(other)
        await(other, "other device") { other.state.value.chatProblem == LiveChatProblem.OTHER_DEVICE }
        assertEquals(LiveActionResult.Refused(LiveChatProblem.OTHER_DEVICE), send(other, "hello"))
        assertEquals(1, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
    }

    // ----- purge (410 chat-purged) ----------------------------------------------------------------

    /** What the vault holds for this chat: identity seed, record, state and receipts. */
    private fun chatEntries() = chatVault.map.keys.filter {
        it == "x2f.chat.identity.v1.$chat" || it == "x2f.chat.record.v1.$chat" || it == "x2f.chat.state.v2.$channel"
    }.toSet()

    /** A ready chat with a line sent: the vault holds its identity, record and state. */
    private fun readyChatWithALine(): LiveTradeViewModel {
        val vm = room()
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        assertEquals(LiveActionResult.Done, send(vm, "before the purge"))
        assertEquals(setOf("x2f.chat.identity.v1.$chat", "x2f.chat.record.v1.$chat", "x2f.chat.state.v2.$channel"), chatEntries())
        return vm
    }

    private fun assertPurged(vm: LiveTradeViewModel) {
        await(vm, "purged") { vm.state.value.chatProblem == LiveChatProblem.PURGED }
        assertEquals(emptySet<String>(), chatEntries())
        // The lines already shown stay (web ChatPanel); nothing more is sent.
        assertTrue(vm.state.value.messages.any { it.text == "before the purge" })
    }

    @Test
    fun purge_onTheChatView_erasesTheIdentityRecordAndState_andReportsPurged() {
        val vm = readyChatWithALine()
        purge = "all"
        vm.refresh()
        assertPurged(vm)
        val posts = count(HttpMethod.Post, "/v1/chats/$chat/envelopes")
        assertEquals(LiveActionResult.Refused(LiveChatProblem.PURGED), send(vm, "after"))
        assertEquals(posts, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
        assertEquals(emptySet<String>(), chatEntries())
    }

    @Test
    fun purge_onTheEnvelopeRead_erasesTheChat_andReportsPurged() {
        val vm = readyChatWithALine()
        purge = "read"
        vm.refresh()
        assertPurged(vm)
    }

    @Test
    fun purge_onAPost_erasesTheChat_andTheSendIsRefusedAsPurged() {
        val vm = readyChatWithALine()
        purge = "post"
        assertEquals(LiveActionResult.Refused(LiveChatProblem.PURGED), send(vm, "after"))
        assertPurged(vm)
    }

    // ----- transient load failures (web ChatPanel `loadFailed` with a snapshot on screen) ----------

    @Test
    fun aNetworkFailureAfterTheChatLoaded_keepsItsLinesAndComposer_andNoCantOpenLine() {
        val vm = readyChatWithALine()
        val views = count(HttpMethod.Get, "/v1/chats/$chat")
        chatViewDown = true
        runBlocking { vm.reload() }
        assertTrue(count(HttpMethod.Get, "/v1/chats/$chat") > views)
        // As the web: a failed re-sync keeps the last snapshot; "Couldn't open the chat" is only for snap === null.
        assertNull(vm.state.value.chatProblem)
        val ui = tradeRoomUiOf(vm.state.value)
        assertNull(ui.chatNotice)
        assertTrue(ui.canSendChat)
        assertTrue(ui.messages.any { it.body == "before the purge" })
        // The session set up before is still held: a line still goes out.
        val posts = count(HttpMethod.Post, "/v1/chats/$chat/envelopes")
        assertEquals(LiveActionResult.Done, send(vm, "while offline"))
        assertEquals(posts + 1, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
        chatViewDown = false
        runBlocking { vm.reload() }
        assertNull(vm.state.value.chatProblem)
    }

    @Test
    fun aNetworkFailureBeforeTheChatLoaded_isCantOpen_withNoComposer() {
        chatViewDown = true
        val vm = room()
        loaded(vm)
        await(vm, "network") { vm.state.value.chatProblem == LiveChatProblem.NETWORK }
        val ui = tradeRoomUiOf(vm.state.value)
        assertEquals("Couldn't open the chat. Check your connection and try again.", ui.chatNotice!!.text)
        assertFalse(ui.canSendChat)
        noEnvelopeRead()
        chatViewDown = false
        runBlocking { vm.reload() }
        assertNull(vm.state.value.chatProblem)
        assertTrue(tradeRoomUiOf(vm.state.value).canSendChat)
    }

    @Test
    fun aNetworkFailureWhileSecuring_keepsTheSecuringStatus() {
        attestMode = "pending"
        val vm = room()
        loaded(vm)
        await(vm, "pending") { vm.state.value.chatProblem == LiveChatProblem.PENDING }
        chatViewDown = true
        runBlocking { vm.reload() }
        assertEquals(LiveChatProblem.PENDING, vm.state.value.chatProblem)
        val ui = tradeRoomUiOf(vm.state.value)
        assertEquals("Securing this chat…", ui.chatNotice!!.text)
        assertTrue(ui.chatNotice!!.status)
        assertFalse(ui.canSendChat)
    }

    // ----- after a purge --------------------------------------------------------------------------

    /**
     * A purge whose erase fails part way ([failing] stays in the vault), then the API answers 200 again:
     * the next read fails closed as `security` and nothing new is made, registered or sent.
     */
    private fun partialErase(failing: String) {
        val vm = readyChatWithALine()
        chatVault.failRemove += failing
        purge = "all"
        vm.refresh()
        await(vm, "purged") { vm.state.value.chatProblem == LiveChatProblem.PURGED }
        // Only the entry whose erase failed is left.
        assertEquals(failing, setOf(failing), chatEntries())
        val left = chatVault.map.toMap()
        val identities = posted("/v1/chats/$chat/identity").size
        val keys = count(HttpMethod.Post, "/v1/chats/$chat/key")
        val posts = count(HttpMethod.Post, "/v1/chats/$chat/envelopes")
        // The API answers again (the purge lifted, or a 200 from a stale replica).
        purge = null
        runBlocking { vm.reload() }
        assertEquals(failing, LiveChatProblem.SECURITY, vm.state.value.chatProblem)
        assertEquals(failing, LiveActionResult.Refused(LiveChatProblem.SECURITY), send(vm, "after"))
        assertEquals(failing, identities, posted("/v1/chats/$chat/identity").size)
        assertEquals(failing, keys, count(HttpMethod.Post, "/v1/chats/$chat/key"))
        assertEquals(failing, posts, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
        // What the failed erase left is never written over with a fresh identity or record.
        assertEquals(failing, left, chatVault.map.toMap())
    }

    @Test
    fun aPurgeWhoseRecordEraseFails_leavesARegisteredRecordWithoutItsSeed_andTheNextReadFailsClosed() {
        partialErase("x2f.chat.record.v1.$chat")
    }

    @Test
    fun aPurgeWhoseSeedEraseFails_leavesASeedWithoutItsRecord_andTheNextReadFailsClosed() {
        partialErase("x2f.chat.identity.v1.$chat")
    }

    @Test
    fun theApiAnswering200AfterAFullPurge_isAnotherDevicesChat_nothingIsMadeOrSent() {
        val vm = readyChatWithALine()
        purge = "all"
        vm.refresh()
        assertPurged(vm)
        val identities = posted("/v1/chats/$chat/identity").size
        val posts = count(HttpMethod.Post, "/v1/chats/$chat/envelopes")
        // The API answers 200 again and still names the identity this device erased: this device holds
        // nothing for it now, so it never makes, registers or seals under a new one (web engine.ts ensureIdentity).
        purge = null
        runBlocking { vm.reload() }
        assertEquals(LiveChatProblem.OTHER_DEVICE, vm.state.value.chatProblem)
        assertEquals(LiveActionResult.Refused(LiveChatProblem.OTHER_DEVICE), send(vm, "after"))
        assertEquals(identities, posted("/v1/chats/$chat/identity").size)
        assertEquals(posts, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
        assertEquals(emptySet<String>(), chatEntries())
        // The lines shown before the purge stay on screen, the composer does not.
        assertTrue(vm.state.value.messages.any { it.text == "before the purge" })
        assertFalse(tradeRoomUiOf(vm.state.value).canSendChat)
    }

    @Test
    fun aNon410RefusalKeepsTheChat() {
        val vm = readyChatWithALine()
        // A 404 (a block hides a chat the same way, and it may come back) is not a purge: nothing is erased.
        purge = "404"
        vm.refresh()
        await(vm, "not found") { vm.state.value.chatProblem == "not-found" }
        assertEquals(3, chatEntries().size)
    }

    // ----- private moderator lanes (web engine.ts laneOf / readAll v3 / send) ---------------------

    private val lanesV = Json.parseToJsonElement(resource("chat-lanes-vectors.json")).jsonObject
    private val pkBuyer = lanesV.getValue("chat").jsonObject.getValue("pk").jsonObject.getValue("buyer").jsonPrimitive.content.unhex()
    private val pkSeller = lanesV.getValue("chat").jsonObject.getValue("pk").jsonObject.getValue("seller").jsonPrimitive.content.unhex()
    private val goldenBuyer = ChatIdentity.fromSeed(goldenBuyerSeed.unhex())

    /** The attested participants when this device is the vectors' buyer. */
    private val golden get() = ChatParticipants(goldenBuyer.publicKeys, seller.publicKeys, mod.publicKeys)

    private fun laneVector(name: String): JsonObject = Json.parseToJsonElement(
        lanesV.getValue("laneRecord").jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
            .first { it.getValue("name").jsonPrimitive.content == name }.getValue("recordJson").jsonPrimitive.content,
    ).jsonObject

    /** What the moderation process files for the buyer: the web's own lane record (fixed ephemeral key). */
    private fun goldenLane(): JsonObject = laneVector("fixed-buyer")

    private fun modLane(seq: Long, type: String, payload: JsonObject): JsonElement =
        ChatPrivateLanes.sealPrivate(channel, ChatRole.MOD, ChatRole.BUYER, seq, type, payload, pkBuyer, mod)

    private fun modMode(seq: Long, on: Boolean) = modLane(seq, ChatPrivateLanes.CHAT_MODE_TYPE, JsonObject(mapOf("on" to JsonPrimitive(on))))
    private fun modSays(seq: Long, text: String) = modLane(seq, "chat.msg", JsonObject(mapOf("text" to JsonPrimitive(text))))

    private fun sendDraft(vm: LiveTradeViewModel, text: String, private: Boolean) = runBlocking { vm.sendChat(text, expectPrivate = private) }

    private fun lastLaneOwn(): JsonElement? = synchronized(envelopes) { envelopes.lastOrNull { it.senderRole == "buyer" && it.to == "buyer" }?.envelope }

    /** The moderator (staff-web) reads the buyer's lane with the lane key; the seller never holds it. */
    private fun modReadsLane(e: JsonElement): String =
        ChatPrivateLanes.openPrivate(e, pkBuyer, channel, ChatRole.BUYER, golden, com.x2f.demo.core.crypto.ChatReplayGuard(channel)).payload.jsonObject.getValue("text").jsonPrimitive.content

    /** A disputed chat whose moderator turned private mode on and wrote one private line, with a shared line after. */
    private fun privateRoom(): LiveTradeViewModel {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        disputeOpen = true
        laneRecord = goldenLane()
        synchronized(envelopes) {
            store("mod", modMode(0, true), to = "buyer")
            store("mod", modSays(1, "Just you and me."), to = "buyer")
            store("seller", sealVector("seller-unicode"))
        }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "private lines") { vm.state.value.chatPrivateMode && vm.state.value.messages.size == 3 }
        return vm
    }

    @Test
    fun privateLane_theModeratorsLinesShowPrivately_andTheTradersRepliesGoToTheModeratorAlone() {
        val vm = privateRoom()
        val (mode, line, shared) = vm.state.value.messages
        assertEquals(true, mode.mode)
        assertTrue(mode.privateLane)
        assertEquals("Just you and me.", line.text)
        assertTrue(line.privateLane)
        assertFalse(shared.privateLane)
        // The room: the mode switch is a system line, the line carries the private marker, the composer is private.
        val ui = tradeRoomUiOf(vm.state.value)
        assertTrue(ui.messages[0].system)
        assertEquals("The moderator started a private conversation with you. Only you and the moderator see these messages.", ui.messages[0].body)
        assertTrue(ui.messages[1].privateLane && !ui.messages[1].system)
        assertFalse(ui.messages[2].privateLane)
        assertTrue(ui.chatPrivateMode)
        // The lane key's fingerprint is pinned; the key itself is never on disk.
        val pkh = lanesV.getValue("chat").jsonObject.getValue("pkh").jsonObject.getValue("buyer").jsonPrimitive.content
        assertTrue(chatVault.map.getValue("x2f.chat.record.v1.$chat").contains(pkh))
        assertFalse(chatVault.map.values.any { it.contains(pkBuyer.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }) || it.contains("Just you and me.") })
        // A reply written in the private composer: v3 in the buyer's lane, which only the moderator reads.
        assertEquals(LiveActionResult.Done, sendDraft(vm, "Here is the statement.", private = true))
        val sent = lastLaneOwn()!!
        assertEquals("Here is the statement.", modReadsLane(sent))
        assertEquals("buyer", sent.jsonObject.getValue("to").jsonPrimitive.content)
        // The seller's key (TK) never opens it, and nothing went to the shared chat.
        assertTrue(runCatching { peerOpens(sent) }.isFailure)
        assertTrue(ownSeqs().isEmpty())
        await(vm, "own private line") { vm.state.value.messages.any { it.mine && it.privateLane && it.text == "Here is the statement." } }
    }

    @Test
    fun privateLane_aModeChangeWhileTyping_sendsNothing_andHandsTheDraftBack() {
        val vm = privateRoom()
        val posts = count(HttpMethod.Post, "/v1/chats/$chat/envelopes")
        // The moderator ends private mode while the buyer types a private draft (not read yet).
        synchronized(envelopes) { store("mod", modMode(2, false), to = "buyer") }
        assertTrue(vm.state.value.chatPrivateMode)
        assertEquals(LiveActionResult.Refused("mode-changed"), sendDraft(vm, "secret for the moderator", private = true))
        assertEquals(posts, count(HttpMethod.Post, "/v1/chats/$chat/envelopes"))
        val returned = vm.state.value.returnedDraft!!
        assertEquals("secret for the moderator", returned.text)
        assertTrue(returned.private)
        // The composer takes it back once: it is cleared then, and a stale token clears nothing newer.
        vm.onReturnedDraftTaken(returned.token - 1)
        assertEquals(returned, vm.state.value.returnedDraft)
        vm.onReturnedDraftTaken(returned.token)
        assertNull(vm.state.value.returnedDraft)
        assertFalse(vm.state.value.chatPrivateMode)
        assertEquals("Not sent: the moderator's private conversation changed while you were typing. Check who will see it, then send again.", tradeRoomUiOf(vm.state.value).errorText)
        await(vm, "off line") { vm.state.value.messages.any { it.mode == false } }
        // The next send is a fresh choice in the lane now shown: the shared chat.
        assertEquals(LiveActionResult.Done, sendDraft(vm, "to both of you", private = false))
        assertEquals("to both of you", peerOpens(lastOwn()))
        // And a shared draft while the moderator turned private mode back on: not sent to the moderator alone either.
        synchronized(envelopes) { store("mod", modMode(3, true), to = "buyer") }
        val laneBefore = lastLaneOwn()
        assertEquals(LiveActionResult.Refused("mode-changed"), sendDraft(vm, "meant for both", private = false))
        assertEquals(laneBefore, lastLaneOwn())
        assertEquals(1, ownSeqs().size)
        // Handed back again, under a new token (the composer's effect runs again for it).
        val again = vm.state.value.returnedDraft!!
        assertEquals("meant for both", again.text)
        assertFalse(again.private)
        assertTrue(again.token > returned.token)
    }

    @Test
    fun privateLane_aLaneRecordThatDoesNotCheckOut_isASecurityFailure_andNothingIsRead() {
        val forged = listOf("signed-by-seller", "signed-by-stranger", "other-traders-record", "wrap-of-other-key", "other-chat", "wrap-for-other-trader")
        for (name in forged) {
            graphs.forEach { it.close() }
            registered = null
            requests.clear()
            chatVault.map.clear()
            keyRecord = keyRecordVector("fixed-buyer-reads")
            disputeOpen = true
            laneRecord = laneVector(name)
            synchronized(envelopes) { envelopes.clear() }
            synchronized(envelopes) { store("mod", modSays(0, "forged lane"), to = "buyer") }
            val vm = room(graph(seed = goldenBuyerSeed))
            loaded(vm)
            await(vm, "security $name") { vm.state.value.chatProblem == LiveChatProblem.SECURITY }
            assertEquals(name, 0, count(HttpMethod.Get, "/v1/chats/$chat/envelopes"))
            assertFalse(name, chatVault.map.getValue("x2f.chat.record.v1.$chat").contains("\"pkh\""))
            assertEquals(name, LiveActionResult.Refused(LiveChatProblem.SECURITY), sendDraft(vm, "x", private = true))
        }
    }

    @Test
    fun privateLane_thePinnedLaneKey_refusesAnotherOne_orNoneAtAll_afterARestart() {
        privateRoom()
        graphs.forEach { it.close() }
        // A record the moderator really signed, but of another lane key: the pin refuses it.
        laneRecord = ChatPrivateLanes.makePrivateLaneRecordPinned(channel, ChatRole.BUYER, pkSeller, mod, golden, ByteArray(32) { 4 })
        val swapped = room(graph(seed = goldenBuyerSeed))
        loaded(swapped)
        await(swapped, "swapped") { swapped.state.value.chatProblem == LiveChatProblem.SECURITY }
        graphs.forEach { it.close() }
        // Gone once pinned, even with the dispute closed: the same.
        laneRecord = null
        disputeOpen = false
        val gone = room(graph(seed = goldenBuyerSeed))
        loaded(gone)
        await(gone, "gone") { gone.state.value.chatProblem == LiveChatProblem.SECURITY }
        graphs.forEach { it.close() }
        // The real one back: the chat reads again, the lane lines too (pinned, read outside the dispute), private mode off.
        laneRecord = goldenLane()
        val back = room(graph(seed = goldenBuyerSeed))
        loaded(back)
        await(back, "back") { back.state.value.chatProblem == null && back.state.value.messages.any { it.privateLane && it.text == "Just you and me." } }
        assertFalse(back.state.value.chatPrivateMode)
    }

    @Test
    fun privateLane_aLaneLineBeforeTheLaneRecord_holdsTheCursor_andShowsOnceTheRecordIsThere() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        disputeOpen = true
        synchronized(envelopes) {
            store("mod", modSays(0, "early private line"), to = "buyer")
            store("seller", sealVector("seller-unicode"))
        }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "shared line") { vm.state.value.messages.any { it.senderRole == "seller" && it.text != null } }
        assertTrue(vm.state.value.messages.none { it.senderRole == "mod" })
        laneRecord = goldenLane()
        vm.refresh()
        await(vm, "private line") { vm.state.value.messages.any { it.privateLane && it.text == "early private line" } }
        // In the server's order: the private line first.
        assertEquals("mod", vm.state.value.messages.first().senderRole)
    }

    @Test
    fun privateLane_outsideADispute_aLaneLineAsksForTheLaneOnce_andTheModeratorsLinesWait() {
        keyRecord = keyRecordVector("fixed-buyer-reads")
        laneRecord = goldenLane()
        // A line the buyer itself sent in its lane earlier (on another install of the same identity).
        val own = ChatPrivateLanes.sealLaneMessage(ChatRole.BUYER, goldenBuyer, channel, ChatState.new(channel), "my earlier private line", pkBuyer).first
        synchronized(envelopes) {
            store("buyer", own, to = "buyer")
            store("mod", modSays(0, "not while closed"), to = "buyer")
        }
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "own private line") { vm.state.value.messages.any { it.privateLane && it.text == "my earlier private line" } }
        assertEquals(1, count(HttpMethod.Get, "/v1/chats/$chat/lane"))
        assertTrue(vm.state.value.messages.none { it.senderRole == "mod" })
        assertFalse(vm.state.value.chatPrivateMode)
        // A dispute opens: the moderator's line, held so far, shows.
        disputeOpen = true
        vm.refresh()
        await(vm, "mod line") { vm.state.value.messages.any { it.senderRole == "mod" && it.text == "not while closed" } }
        // The resync knows the buyer's own lane seq: its next private line goes past it.
        synchronized(envelopes) { store("mod", modMode(1, true), to = "buyer") }
        assertEquals(LiveActionResult.Done, sendDraft(vm, "next", private = true))
        assertEquals(1L, lastLaneOwn()!!.jsonObject.getValue("seq").jsonPrimitive.content.toLong())
    }

    // ----- fallback grant and dispute notice (web engine.ts fallbackGrant) -------------------------

    private val isoFmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)
    private fun iso(ms: Long) = isoFmt.format(java.time.Instant.ofEpochMilli(ms))

    private fun sellerGrant(disputeAtMs: Long): JsonObject = ChatPrivateLanes.makeChatGrant(channel, ChatRole.SELLER, tk, iso(disputeAtMs), seller, golden)

    private fun notice(openedBy: String, signer: ChatIdentity = mod) =
        ChatPrivateLanes.makeDisputeNotice(channel, 1, iso(now - 30_000), openedBy, signer)

    /**
     * A fresh room over this view, returned once its first read is done. The request log is cleared
     * first: the counts below are this room's alone. A stale envelope GET from an earlier room would
     * satisfy the wait before this room's refresh ran. Within one read, the refresh (view GET, then
     * fallbackGrant and its awaited POST) always comes before the envelope GET. So once that GET is
     * logged, every grant this room will post is logged too.
     */
    private fun grantRoom(grants: List<JsonObject>, notice: JsonElement? = null): LiveTradeViewModel {
        graphs.forEach { it.close() }
        requests.clear()
        keyRecord = keyRecordVector("fixed-buyer-reads")
        disputeOpen = true
        viewGrants = grants
        viewNotice = notice
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null && count(HttpMethod.Get, "/v1/chats/$chat/envelopes") >= 1 }
        return vm
    }

    private fun postedGrants() = posted("/v1/chats/$chat/grant").map { Json.parseToJsonElement(it) }

    @Test
    fun fallbackGrant_theCounterpartysGrantUnacceptedFor2Minutes_grantsTheChatKeyToTheAttestedModerator() {
        grantRoom(listOf(JsonObject(mapOf("grant" to sellerGrant(now - 3 * 60_000), "accepted" to JsonNull))))
        val g = postedGrants().single()
        val v = ChatPrivateLanes.verifyChatGrant(g, channel, golden)
        assertEquals(ChatRole.BUYER, v.by)
        assertEquals(iso(now), v.disputeAt)
        // Only the attested moderator opens it, to this chat's key.
        assertArrayEquals(tk, ChatProtocolV2.unwrapChatKey(mod, g.jsonObject["wrap"], ChatProtocolV2.chatKeyHash(tk)))
    }

    @Test
    fun fallbackGrant_notWhileTheGrantIsYoung_acceptedByTheModerator_alreadyFiled_orOutsideADispute() {
        // Young (and first seen now): no grant yet.
        grantRoom(listOf(JsonObject(mapOf("grant" to sellerGrant(now - 10_000), "accepted" to JsonNull))))
        assertTrue(postedGrants().isEmpty())
        graphs.forEach { it.close() }
        // Accepted by the attested moderator, for this very grant and key.
        val old = sellerGrant(now - 3 * 60_000)
        grantRoom(listOf(JsonObject(mapOf("grant" to old, "accepted" to ChatPrivateLanes.makeGrantAccepted(old, mod)))))
        assertTrue(postedGrants().isEmpty())
        graphs.forEach { it.close() }
        // An "acceptance" signed by anyone else does not count: the device grants.
        grantRoom(listOf(JsonObject(mapOf("grant" to old, "accepted" to ChatPrivateLanes.makeGrantAccepted(old, seller)))))
        assertEquals(1, postedGrants().size)
        graphs.forEach { it.close() }
        requests.clear()
        // The moderator's acceptance of ANOTHER grant (another signature) does not cover this one: the device grants.
        grantRoom(listOf(JsonObject(mapOf("grant" to old, "accepted" to ChatPrivateLanes.makeGrantAccepted(sellerGrant(now - 4 * 60_000), mod)))))
        assertEquals(1, postedGrants().size)
        graphs.forEach { it.close() }
        requests.clear()
        // An accepted grant of ANOTHER chat key (not this chat's TK): not an acceptance of this key, so the device grants.
        val otherKey = ChatPrivateLanes.makeChatGrant(channel, ChatRole.SELLER, ByteArray(32) { 7 }, iso(now - 3 * 60_000), seller, golden)
        grantRoom(listOf(JsonObject(mapOf("grant" to otherKey, "accepted" to ChatPrivateLanes.makeGrantAccepted(otherKey, mod)))))
        assertEquals(1, postedGrants().size)
        graphs.forEach { it.close() }
        requests.clear()
        // This side's own grant already on file: nothing more.
        val mine = ChatPrivateLanes.makeChatGrant(channel, ChatRole.BUYER, tk, iso(now - 5 * 60_000), goldenBuyer, golden)
        grantRoom(listOf(JsonObject(mapOf("grant" to old, "accepted" to JsonNull)), JsonObject(mapOf("grant" to mine, "accepted" to JsonNull))))
        assertTrue(postedGrants().isEmpty())
        graphs.forEach { it.close() }
        // A grant the counterparty did not sign (here: the buyer's key claiming seller): ignored.
        val forged = JsonObject(old + ("sig" to JsonPrimitive(ChatSodium.ed25519Sign(goldenBuyer.signSecret, ByteArray(1)).hex())))
        grantRoom(listOf(JsonObject(mapOf("grant" to forged, "accepted" to JsonNull))))
        assertTrue(postedGrants().isEmpty())
        graphs.forEach { it.close() }
        // No dispute open (the API's own view): nothing, even with an old grant and a notice.
        requests.clear()
        keyRecord = keyRecordVector("fixed-buyer-reads")
        disputeOpen = false
        viewGrants = listOf(JsonObject(mapOf("grant" to old, "accepted" to JsonNull)))
        viewNotice = notice("system")
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        assertTrue(postedGrants().isEmpty())
        assertFalse(vm.state.value.chatSystemCalled)
    }

    @Test
    fun fallbackGrant_aGrantThisDeviceCannotMake_isLeftForTheNextRead_notASecurityFailure() {
        // The session is set up (its attestation checked) on today's clock, outside a dispute.
        keyRecord = keyRecordVector("fixed-buyer-reads")
        disputeOpen = false
        val vm = room(graph(seed = goldenBuyerSeed))
        loaded(vm)
        await(vm, "ready") { vm.state.value.chatProblem == null }
        // The dispute opens with the moderator's notice, on a clock no grant can carry (year 10000: not an ISO time).
        clockMs = 253_402_300_800_000L
        disputeOpen = true
        viewNotice = notice("seller")
        requests.clear()
        vm.refresh()
        await(vm, "re-read") { count(HttpMethod.Get, "/v1/chats/$chat/envelopes") >= 1 }
        assertTrue(postedGrants().isEmpty())
        assertNull(vm.state.value.chatProblem)
        // Back on today's clock: the next read grants.
        clockMs = null
        requests.clear()
        vm.refresh()
        await(vm, "granted") { postedGrants().size == 1 }
        assertNull(vm.state.value.chatProblem)
    }

    @Test
    fun disputeNotice_signedByTheAttestedModerator_grantsAtOnce_andASystemOneSaysSo() {
        val vm = grantRoom(emptyList(), notice("system"))
        assertEquals(1, postedGrants().size)
        await(vm, "system called") { vm.state.value.chatSystemCalled }
        assertEquals("A moderator has been called by the system.", tradeRoomUiOf(vm.state.value).chatSystemLine)
        graphs.forEach { it.close() }
        requests.clear()
        // A trader's notice: the grant, without the system line.
        val byBuyer = grantRoom(emptyList(), notice("seller"))
        assertEquals(1, postedGrants().size)
        assertFalse(byBuyer.state.value.chatSystemCalled)
        graphs.forEach { it.close() }
        requests.clear()
        // A notice the moderator did not sign: nothing at all.
        val forged = grantRoom(emptyList(), notice("system", signer = seller))
        assertTrue(postedGrants().isEmpty())
        assertFalse(forged.state.value.chatSystemCalled)
        assertNull(tradeRoomUiOf(forged.state.value).chatSystemLine)
    }

    private companion object {
        const val TRADE = "WXYZ-2345-6789-ABCD"
        /** The buyer's paid trade, the seller's confirm window over by the server's time: a dispute may be opened. */
        val PAID_VIEW = """{"code":"$TRADE","role":"buyer","poster":"seller","state":"paid",
            "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"interac","amountAtomic":"1000",
            "fiatCents":"12345","lockedRate":{"currency":"CAD","centsPerXmr":"20000"},"maxFiatCents":"12345",
            "receivedAtomic":"1000","takenAt":"2026-11-30T20:00:00.000Z","paidAt":"2026-11-30T22:00:00.000Z",
            "confirmBy":"2026-11-30T23:30:00.000Z","confirmWindowMin":90,"serverNow":"2026-12-01T00:00:00.000Z"}"""

        val OPENED_DISPUTE = """{"incidentId":"ABCDEFGHJ","openedBy":"buyer","reason":"paid","openedAt":"2026-12-01T00:00:01.000Z",
            "goalAt":"2026-12-02T00:00:01.000Z","replyDueAt":"2026-12-01T12:00:01.000Z","round":1,"status":"open",
            "serverNow":"2026-12-01T00:00:01.000Z"}"""

        val TRADE_VIEW = """{"code":"$TRADE","role":"buyer","poster":"seller","state":"secured",
            "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"interac","amountAtomic":"1000",
            "fiatCents":"12345","lockedRate":{"currency":"CAD","centsPerXmr":"20000"},"maxFiatCents":"12345",
            "receivedAtomic":"1000","takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:00.000Z"}"""
    }
}
