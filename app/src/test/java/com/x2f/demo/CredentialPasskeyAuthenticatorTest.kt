package com.x2f.demo

import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialInterruptedException
import androidx.credentials.exceptions.CreateCredentialNoCreateOptionException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.domerrors.NotAllowedError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import com.x2f.demo.core.auth.AndroidCredentialPasskeyAuthenticator
import com.x2f.demo.core.auth.ConfirmToken
import com.x2f.demo.core.auth.CredentialManagerSeam
import com.x2f.demo.core.auth.NoActivityForCredentialsException
import com.x2f.demo.core.auth.OfflineDemoPasskeyAuthenticator
import com.x2f.demo.core.auth.PasskeyCeremonyException
import com.x2f.demo.core.auth.PasskeyChallengeRequest
import com.x2f.demo.core.auth.PasskeyErrorMapper
import com.x2f.demo.core.auth.PasskeyFlowResult
import com.x2f.demo.core.auth.PasskeyJson
import com.x2f.demo.core.auth.PasskeyOutcome
import com.x2f.demo.core.auth.PasskeyServerFlow
import com.x2f.demo.core.auth.UnexpectedCredentialTypeException
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fSite
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class CredentialPasskeyAuthenticatorTest {

    private val origin = "android:apk-key-hash:" + "A".repeat(42) + "E"
    private val challenge = "Y2hhbGxlbmdlLWJ5dGVzLTEyMzQ1Njc4OTA"
    private val credId = "Y3JlZC1pZC0wMDAwMDAwMQ"

    private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    /** @simplewebauthn/server `generateAuthenticationOptions` shape. */
    private fun requestOptions(allow: List<String> = listOf(credId), ch: String = challenge) = buildJsonObject {
        put("rpId", "x2f.example")
        put("challenge", ch)
        put("allowCredentials", Json.parseToJsonElement(allow.joinToString(",", "[", "]") { """{"id":"$it","type":"public-key"}""" }))
        put("timeout", 300000)
        put("userVerification", "required")
    }.toString()

    /** @simplewebauthn/server `generateRegistrationOptions` shape. */
    private fun creationOptions(ch: String = challenge) = """
        {"challenge":"$ch","rp":{"name":"X2F","id":"x2f.example"},
         "user":{"id":"dXNlci1oYW5kbGU","name":"tag","displayName":""},
         "pubKeyCredParams":[{"alg":-7,"type":"public-key"},{"alg":-8,"type":"public-key"},{"alg":-257,"type":"public-key"}],
         "timeout":300000,"attestation":"none","excludeCredentials":[],
         "authenticatorSelection":{"residentKey":"required","userVerification":"required","requireResidentKey":true},
         "extensions":{"credProps":true},"hints":[]}
    """.trimIndent()

    private fun clientData(type: String, ch: String = challenge, o: String = origin) =
        b64("""{"type":"$type","challenge":"$ch","origin":"$o","androidPackageName":"com.x2f.demo"}""")

    private fun assertionResponse(ch: String = challenge, type: String = "webauthn.get", id: String = credId, o: String = origin, ext: Boolean = true) = """
        {"id":"$id","rawId":"$id","type":"public-key","authenticatorAttachment":"platform",
         "response":{"clientDataJSON":"${clientData(type, ch, o)}","authenticatorData":"YXV0aA","signature":"c2ln","userHandle":"dXNlci1oYW5kbGU"}
         ${if (ext) ""","clientExtensionResults":{}""" else ""}}
    """.trimIndent()

    private fun registrationResponse(ch: String = challenge, type: String = "webauthn.create") = """
        {"id":"$credId","rawId":"$credId","type":"public-key","authenticatorAttachment":"platform",
         "response":{"clientDataJSON":"${clientData(type, ch)}","attestationObject":"YXR0","transports":["internal","hybrid"]},
         "clientExtensionResults":{"credProps":{"rk":true}}}
    """.trimIndent()

    private class FakeSeam(
        var create: suspend (String) -> String = { error("unused") },
        var get: suspend (String) -> String = { error("unused") },
    ) : CredentialManagerSeam {
        val createdWith = mutableListOf<String>()
        val gotWith = mutableListOf<String>()
        override suspend fun createPasskey(requestJson: String): String { createdWith += requestJson; return create(requestJson) }
        override suspend fun getPasskey(requestJson: String): String { gotWith += requestJson; return get(requestJson) }
    }

    // ----- PasskeyJson: options -----------------------------------------------------------------

    @Test
    fun readsServerRequestAndCreationOptions() {
        val r = PasskeyJson.requestOptions(requestOptions())!!
        assertEquals(challenge, r.challenge)
        assertEquals("x2f.example", r.rpId)
        assertEquals(listOf(credId), r.allowCredentialIds)
        assertEquals(emptyList<String>(), PasskeyJson.requestOptions(requestOptions(allow = emptyList()))!!.allowCredentialIds)

        val c = PasskeyJson.creationOptions(creationOptions())!!
        assertEquals(challenge, c.challenge)
        assertEquals("x2f.example", c.rpId)
    }

    @Test
    fun rejectsMalformedOptions() {
        assertNull(PasskeyJson.requestOptions("not json"))
        assertNull(PasskeyJson.requestOptions("[]"))
        assertNull(PasskeyJson.requestOptions("""{"rpId":"x2f.example"}"""))
        assertNull(PasskeyJson.requestOptions("""{"challenge":""}"""))
        assertNull(PasskeyJson.creationOptions("""{"challenge":"abc","rp":{"id":"x"}}"""))
        assertNull(PasskeyJson.creationOptions("""{"challenge":"abc","rp":{"id":"x"},"user":{"name":"n"}}"""))
    }

    @Test
    fun legacyRequestBuildsWebAuthnOptionsJson() {
        val json = PasskeyJson.requestOptionsJson(PasskeyChallengeRequest(challenge = challenge, rpId = "x2f.example", allowCredentialIds = listOf(credId, "")))
        val o = Json.parseToJsonElement(json).jsonObject
        assertEquals(challenge, o["challenge"]!!.jsonPrimitive.content)
        assertEquals("x2f.example", o["rpId"]!!.jsonPrimitive.content)
        assertEquals(1, o["allowCredentials"]!!.jsonArray.size)
        assertEquals("public-key", o["allowCredentials"]!!.jsonArray[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(listOf(credId), PasskeyJson.requestOptions(json)!!.allowCredentialIds)
    }

    @Test
    fun legacyCreationNeedsServerUserHandle() {
        val req = PasskeyChallengeRequest(challenge = challenge, rpId = "x2f.example", userId = "dXNlci1oYW5kbGU", userName = "tag")
        val o = Json.parseToJsonElement(PasskeyJson.creationOptionsJson(req, "Trader")).jsonObject
        assertEquals("dXNlci1oYW5kbGU", o["user"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("tag", o["user"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(listOf(-7, -8, -257), o["pubKeyCredParams"]!!.jsonArray.map { it.jsonObject["alg"]!!.jsonPrimitive.content.toInt() })
        assertEquals("required", o["authenticatorSelection"]!!.jsonObject["residentKey"]!!.jsonPrimitive.content)
        try {
            PasskeyJson.creationOptionsJson(req.copy(userId = null), "Trader")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ----- PasskeyJson: responses ---------------------------------------------------------------

    @Test
    fun acceptsMatchingAssertionAndAddsMissingExtensionResults() {
        val ok = PasskeyJson.checkAssertion(requestOptions(), assertionResponse(ext = false), origin)
        assertTrue(ok is PasskeyJson.Checked.Ok)
        val response = (ok as PasskeyJson.Checked.Ok).response
        assertEquals(JsonObject(emptyMap()), response["clientExtensionResults"])
        assertFalse(ok.toString().contains(credId))
        // Discoverable login: any credential.
        assertTrue(PasskeyJson.checkAssertion(requestOptions(allow = emptyList()), assertionResponse(id = "b3RoZXItY3JlZGVudGlhbA")) is PasskeyJson.Checked.Ok)
    }

    @Test
    fun refusesAssertionForAnotherChallengeCeremonyOriginOrCredential() {
        fun problem(c: PasskeyJson.Checked) = (c as PasskeyJson.Checked.Refused).problem
        assertEquals(PasskeyJson.ResponseProblem.CHALLENGE, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse(ch = b64("other")))))
        assertEquals(PasskeyJson.ResponseProblem.CEREMONY, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse(type = "webauthn.create"))))
        assertEquals(PasskeyJson.ResponseProblem.ORIGIN, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse(o = "https://evil.example"), origin)))
        assertEquals(PasskeyJson.ResponseProblem.NOT_ALLOWED, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse(id = "b3RoZXItY3JlZGVudGlhbA"))))
        assertEquals(PasskeyJson.ResponseProblem.MALFORMED, problem(PasskeyJson.checkAssertion(requestOptions(), "nope")))
        assertEquals(PasskeyJson.ResponseProblem.WRONG_TYPE, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse().replace("\"public-key\"", "\"password\""))))
        assertEquals(PasskeyJson.ResponseProblem.MISSING_FIELD, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse().replace("\"signature\":\"c2ln\",", ""))))
        assertEquals(PasskeyJson.ResponseProblem.CLIENT_DATA, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse().replace(clientData("webauthn.get"), "!!!"))))
        assertEquals(PasskeyJson.ResponseProblem.ID_MISMATCH, problem(PasskeyJson.checkAssertion(requestOptions(), assertionResponse().replace("\"rawId\":\"$credId\"", "\"rawId\":\"eHg\""))))
    }

    @Test
    fun checksRegistrationAndMapsPayloads() {
        val ok = PasskeyJson.checkRegistration(creationOptions(), registrationResponse(), origin) as PasskeyJson.Checked.Ok
        val reg = PasskeyJson.registrationPayload(ok.response)!!
        assertEquals(credId, reg.credentialId)
        assertEquals("YXR0", reg.attestationObject)
        assertEquals(listOf("internal", "hybrid"), reg.transports)
        assertEquals("platform", reg.authenticatorAttachment)
        assertEquals(
            PasskeyJson.ResponseProblem.CEREMONY,
            (PasskeyJson.checkRegistration(creationOptions(), registrationResponse(type = "webauthn.get")) as PasskeyJson.Checked.Refused).problem,
        )

        val a = PasskeyJson.assertionPayload(Json.parseToJsonElement(assertionResponse()).jsonObject)!!
        assertEquals("c2ln", a.signature)
        assertEquals("dXNlci1oYW5kbGU", a.userHandle)
        // Round trip through the legacy payload keeps the response the server verifies.
        val back = PasskeyJson.assertionResponseJson(a)
        assertTrue(PasskeyJson.checkAssertion(requestOptions(), back, origin) is PasskeyJson.Checked.Ok)
    }

    @Test
    fun base64UrlComparisonIgnoresPadding() {
        assertTrue(PasskeyJson.sameBase64Url("YWI", "YWI="))
        assertFalse(PasskeyJson.sameBase64Url("YWI", "YWM"))
        assertFalse(PasskeyJson.sameBase64Url("***", "YWI"))
    }

    // ----- Error mapping ------------------------------------------------------------------------

    @Test
    fun mapsCreateExceptions() {
        assertEquals(PasskeyOutcome.Cancelled, PasskeyErrorMapper.fromCreate(CreateCredentialCancellationException("x")))
        assertEquals(PasskeyOutcome.Interrupted, PasskeyErrorMapper.fromCreate(CreateCredentialInterruptedException("x")))
        assertEquals(PasskeyOutcome.Unavailable("no-create-option"), PasskeyErrorMapper.fromCreate(CreateCredentialNoCreateOptionException("x")))
        assertEquals(PasskeyOutcome.Unavailable("provider-configuration"), PasskeyErrorMapper.fromCreate(CreateCredentialProviderConfigurationException("x")))
        assertEquals(PasskeyOutcome.Unavailable("unsupported"), PasskeyErrorMapper.fromCreate(CreateCredentialUnsupportedException("x")))
        val dom = PasskeyErrorMapper.fromCreate(CreatePublicKeyCredentialDomException(InvalidStateError(), "already registered"))
        assertEquals(PasskeyOutcome.DomError("InvalidStateError"), dom)
        assertTrue((dom as PasskeyOutcome.DomError).alreadyRegistered)
        val unknown = PasskeyErrorMapper.fromCreate(CreateCredentialUnknownException("secret detail"))
        assertTrue(unknown is PasskeyOutcome.Failed)
        assertFalse(unknown.toString().contains("secret detail"))
    }

    @Test
    fun mapsGetExceptions() {
        assertEquals(PasskeyOutcome.Cancelled, PasskeyErrorMapper.fromGet(GetCredentialCancellationException("x")))
        assertEquals(PasskeyOutcome.NoCredential, PasskeyErrorMapper.fromGet(NoCredentialException("x")))
        assertEquals(PasskeyOutcome.Interrupted, PasskeyErrorMapper.fromGet(GetCredentialInterruptedException("x")))
        assertEquals(PasskeyOutcome.Unavailable("provider-configuration"), PasskeyErrorMapper.fromGet(GetCredentialProviderConfigurationException("x")))
        assertEquals(PasskeyOutcome.Unavailable("unsupported"), PasskeyErrorMapper.fromGet(GetCredentialUnsupportedException("x")))
        assertEquals(PasskeyOutcome.DomError("NotAllowedError"), PasskeyErrorMapper.fromGet(GetPublicKeyCredentialDomException(NotAllowedError(), "x")))
        assertTrue(PasskeyErrorMapper.fromGet(GetCredentialUnknownException("x")) is PasskeyOutcome.Failed)
        assertEquals(PasskeyOutcome.Unavailable("no-activity"), PasskeyErrorMapper.fromOther(NoActivityForCredentialsException()))
        assertEquals(PasskeyOutcome.Failed("unexpected-credential-type"), PasskeyErrorMapper.fromOther(UnexpectedCredentialTypeException("password")))
        assertEquals(PasskeyOutcome.Failed("IllegalStateException"), PasskeyErrorMapper.fromOther(IllegalStateException("x")))
    }

    @Test
    fun domErrorNamesFollowWebAuthn() {
        assertEquals("InvalidStateError", PasskeyErrorMapper.domErrorName("androidx.credentials.TYPE_INVALID_STATE_ERROR"))
        assertEquals("NotAllowedError", PasskeyErrorMapper.domErrorName("androidx.credentials.TYPE_NOT_ALLOWED_ERROR"))
        assertEquals("weird", PasskeyErrorMapper.domErrorName("weird"))
        assertEquals("InvalidStateError", PasskeyErrorMapper.domErrorName(InvalidStateError().type))
    }

    // ----- Authenticator over a fake seam ----------------------------------------------------

    @Test
    fun passesServerOptionsThroughUnchangedAndReturnsResponse() = runBlocking {
        val seam = FakeSeam(get = { assertionResponse() }, create = { registrationResponse() })
        val auth = AndroidCredentialPasskeyAuthenticator(seam, expectedOrigin = origin)
        val options = requestOptions()
        val got = auth.getAssertion(options)
        assertEquals(listOf(options), seam.gotWith)
        assertTrue(got is PasskeyOutcome.Success)
        assertEquals(challenge, PasskeyJson.clientData(Json.parseToJsonElement((got as PasskeyOutcome.Success).responseJson).jsonObject["response"]!!.jsonObject["clientDataJSON"]!!.jsonPrimitive.content)!!.challenge)
        assertFalse(got.toString().contains("c2ln"))

        val created = auth.createCredential(creationOptions())
        assertEquals(listOf(creationOptions()), seam.createdWith)
        assertTrue(created is PasskeyOutcome.Success)
    }

    @Test
    fun typedOutcomesForFailures() = runBlocking {
        val seam = FakeSeam()
        val auth = AndroidCredentialPasskeyAuthenticator(seam)
        seam.get = { throw GetCredentialCancellationException("dismissed") }
        assertEquals(PasskeyOutcome.Cancelled, auth.getAssertion(requestOptions()))
        seam.get = { throw NoCredentialException("none") }
        assertEquals(PasskeyOutcome.NoCredential, auth.getAssertion(requestOptions()))
        seam.get = { throw NoActivityForCredentialsException() }
        assertEquals(PasskeyOutcome.Unavailable("no-activity"), auth.getAssertion(requestOptions()))
        seam.get = { assertionResponse(ch = b64("stale")) }
        assertEquals(PasskeyOutcome.InvalidResponse("challenge-mismatch"), auth.getAssertion(requestOptions()))
        seam.create = { throw CreatePublicKeyCredentialDomException(InvalidStateError(), "dup") }
        assertEquals(PasskeyOutcome.DomError("InvalidStateError"), auth.createCredential(creationOptions()))
        seam.create = { throw CreateCredentialCancellationException("dismissed") }
        assertEquals(PasskeyOutcome.Cancelled, auth.createCredential(creationOptions()))

        // Malformed options never reach Credential Manager.
        val before = seam.gotWith.size + seam.createdWith.size
        assertEquals(PasskeyOutcome.InvalidOptions, auth.getAssertion("{}"))
        assertEquals(PasskeyOutcome.InvalidOptions, auth.createCredential("""{"challenge":"abc"}"""))
        assertEquals(before, seam.gotWith.size + seam.createdWith.size)
    }

    @Test
    fun coroutineCancellationIsNotSwallowed() = runBlocking {
        val auth = AndroidCredentialPasskeyAuthenticator(FakeSeam(get = { throw CancellationException("scope gone") }))
        try {
            auth.getAssertion(requestOptions())
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun legacyMethodsMapPayloadsOrThrowTypedOutcome() = runBlocking {
        val seam = FakeSeam(get = { assertionResponse() }, create = { registrationResponse() })
        val auth = AndroidCredentialPasskeyAuthenticator(seam)
        val payload = auth.authenticate(PasskeyChallengeRequest(challenge = challenge, rpId = "x2f.example", allowCredentialIds = listOf(credId)), origin)
        assertEquals(credId, payload.credentialId)

        try {
            auth.register(PasskeyChallengeRequest(challenge = challenge, rpId = "x2f.example"), "Trader", origin)
            fail("expected PasskeyCeremonyException")
        } catch (e: PasskeyCeremonyException) {
            assertEquals(PasskeyOutcome.InvalidOptions, e.outcome)
        }
        val reg = auth.register(PasskeyChallengeRequest(challenge = challenge, rpId = "x2f.example", userId = "dXNlci1oYW5kbGU"), "Trader", origin)
        assertEquals("YXR0", reg.attestationObject)

        seam.get = { throw NoCredentialException("none") }
        try {
            auth.authenticate(PasskeyChallengeRequest(challenge = challenge, rpId = "x2f.example"), origin)
            fail("expected PasskeyCeremonyException")
        } catch (e: PasskeyCeremonyException) {
            assertEquals(PasskeyOutcome.NoCredential, e.outcome)
        }
    }

    @Test
    fun demoAuthenticatorJsonCeremoniesAnswerTheirOptions() = runBlocking {
        val demo = OfflineDemoPasskeyAuthenticator()
        val got = demo.getAssertion(requestOptions()) as PasskeyOutcome.Success
        assertTrue(PasskeyJson.checkAssertion(requestOptions(), got.responseJson) is PasskeyJson.Checked.Ok)
        val created = demo.createCredential(creationOptions()) as PasskeyOutcome.Success
        assertTrue(PasskeyJson.checkRegistration(creationOptions(), created.responseJson) is PasskeyJson.Checked.Ok)
        assertEquals(PasskeyOutcome.InvalidOptions, demo.getAssertion("nope"))
    }

    // ----- Server round trip (MockEngine) ------------------------------------------------------

    private val requests = mutableListOf<HttpRequestData>()

    private fun endpoints(vararg answers: Pair<HttpStatusCode, String>): X2fApiEndpoints {
        var i = 0
        val engine = MockEngine { request ->
            requests += request
            val (status, body) = answers[minOf(i++, answers.size - 1)]
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private fun bodyOf(r: HttpRequestData): JsonObject = Json.parseToJsonElement((r.body as TextContent).text).jsonObject

    @Test
    fun discoverableLoginRoundTrip() = runBlocking {
        val api = endpoints(
            HttpStatusCode.OK to """{"challengeId":"ch-1","options":${requestOptions(allow = emptyList())}}""",
            HttpStatusCode.OK to """{"status":"ok"}""",
        )
        val flow = PasskeyServerFlow(api.webauthn, AndroidCredentialPasskeyAuthenticator(FakeSeam(get = { assertionResponse() })))
        val result = flow.login(loginName = null, deviceLabel = "Pixel 9")
        assertEquals("ok", (result as PasskeyFlowResult.Done).value.status)

        assertEquals("/v1/login/webauthn/start", requests[0].url.encodedPath)
        assertEquals(JsonObject(emptyMap()), bodyOf(requests[0]))
        assertEquals("https://x2f.example", requests[0].headers[HttpHeaders.Origin])
        assertEquals("/v1/login/webauthn/finish", requests[1].url.encodedPath)
        val finish = bodyOf(requests[1])
        assertEquals("ch-1", finish["challengeId"]!!.jsonPrimitive.content)
        assertEquals("Pixel 9", finish["deviceLabel"]!!.jsonPrimitive.content)
        assertEquals(credId, finish["response"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertNotNull(finish["response"]!!.jsonObject["clientExtensionResults"])
    }

    @Test
    fun cancelledCeremonyNeverCallsFinishAndServerErrorsAreTyped() = runBlocking {
        val api = endpoints(HttpStatusCode.OK to """{"challengeId":"ch-1","options":${requestOptions()}}""")
        val flow = PasskeyServerFlow(api.webauthn, AndroidCredentialPasskeyAuthenticator(FakeSeam(get = { throw GetCredentialCancellationException("x") })))
        assertEquals(PasskeyFlowResult.Ceremony(PasskeyOutcome.Cancelled), flow.login("alice", "Pixel"))
        assertEquals(1, requests.size)
        assertEquals("alice", bodyOf(requests[0])["loginName"]!!.jsonPrimitive.content)

        requests.clear()
        val api2 = endpoints(
            HttpStatusCode.OK to """{"challengeId":"ch-2","options":${requestOptions()}}""",
            HttpStatusCode.Unauthorized to """{"error":"webauthn-failed"}""",
        )
        val flow2 = PasskeyServerFlow(api2.webauthn, AndroidCredentialPasskeyAuthenticator(FakeSeam(get = { assertionResponse() })))
        val failed = flow2.login("alice", "Pixel") as PasskeyFlowResult.Api
        assertEquals(401, failed.status)
        assertEquals(X2fApiError.Other("webauthn-failed"), failed.error)
    }

    @Test
    fun registerSendsNamesKindAndTermsAndConfirmTokenIsRedacted() = runBlocking {
        val api = endpoints(
            HttpStatusCode.OK to """{"challengeId":"reg-1","options":${creationOptions()}}""",
            HttpStatusCode.Created to """{"tradeTag":"tag"}""",
            HttpStatusCode.OK to """{"challengeId":"cf-1","options":${requestOptions()}}""",
            HttpStatusCode.OK to """{"confirmToken":"tok-secret"}""",
        )
        val flow = PasskeyServerFlow(
            api.webauthn,
            AndroidCredentialPasskeyAuthenticator(FakeSeam(create = { registrationResponse() }, get = { assertionResponse() })),
        )
        val reg = flow.register(tradeTag = "tag", loginName = "secret-login", acceptedTerms = "2026-11-08", deviceLabel = "Pixel")
        assertEquals("tag", (reg as PasskeyFlowResult.Done).value.tradeTag)
        val start = bodyOf(requests[0])
        assertEquals("passkey", start["kind"]!!.jsonPrimitive.content)
        assertEquals("secret-login", start["loginName"]!!.jsonPrimitive.content)
        val finish = bodyOf(requests[1])
        assertEquals("2026-11-08", finish["acceptedTerms"]!!.jsonPrimitive.content)
        assertNull(finish["label"])
        assertEquals("/v1/register/webauthn/finish", requests[1].url.encodedPath)

        val confirmed = flow.confirm(buildJsonObject { put("kind", "extend-session") }) as PasskeyFlowResult.Done
        assertEquals(ConfirmToken("tok-secret"), confirmed.value)
        assertFalse(confirmed.toString().contains("tok-secret"))
        assertEquals("extend-session", (bodyOf(requests[2])["action"] as JsonObject)["kind"]!!.jsonPrimitive.content)
        assertTrue(bodyOf(requests[3])["response"] is JsonObject)
        assertTrue((bodyOf(requests[3])["challengeId"] as JsonPrimitive).content == "cf-1")
    }
}
