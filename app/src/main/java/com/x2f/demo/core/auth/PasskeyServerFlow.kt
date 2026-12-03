package com.x2f.demo.core.auth

import com.x2f.demo.core.network.WebAuthnAddKeyStartRequest
import com.x2f.demo.core.network.WebAuthnApi
import com.x2f.demo.core.network.WebAuthnKind
import com.x2f.demo.core.network.WebAuthnLoginResultDto
import com.x2f.demo.core.network.WebAuthnRegisterFinishRequest
import com.x2f.demo.core.network.WebAuthnRegisterStartRequest
import com.x2f.demo.core.network.WebAuthnRegisteredDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import kotlinx.serialization.json.JsonObject

/** A single-use confirm token; redacted in `toString()` so it never reaches a log. */
class ConfirmToken(val value: String) {
    override fun toString(): String = "ConfirmToken(<redacted>)"
    override fun equals(other: Any?): Boolean = other is ConfirmToken && other.value == value
    override fun hashCode(): Int = value.hashCode()
}

/** The end of one server WebAuthn round trip (`start` → ceremony → `finish`). */
sealed interface PasskeyFlowResult<out T> {
    data class Done<T>(val value: T) : PasskeyFlowResult<T>

    /** The ceremony on the device did not succeed; nothing was sent to `finish`. */
    data class Ceremony(val outcome: PasskeyOutcome) : PasskeyFlowResult<Nothing>

    /** The server refused `start` or `finish` (e.g. 401 `webauthn-failed`, 400 `challenge-expired`). */
    data class Api(val status: Int, val error: X2fApiError) : PasskeyFlowResult<Nothing>
}

/**
 * Drives the trader WebAuthn routes with a [PasskeyAuthenticator]: the server's `options` go to the
 * authenticator unchanged and its response JSON goes back unchanged. The confirm token stays in
 * memory with the caller (it is single-use and lives 5 minutes); nothing is written to disk here.
 */
class PasskeyServerFlow(
    private val api: WebAuthnApi,
    private val authenticator: PasskeyAuthenticator,
) {
    /**
     * Log in with a passkey: discoverable when [loginName] is null (`start {}`). [sessionKey] is the
     * `X2F-Session-Key` value sent with `finish` (device-bound sessions), or null.
     */
    suspend fun login(loginName: String?, deviceLabel: String, sessionKey: String? = null): PasskeyFlowResult<WebAuthnLoginResultDto> = guarded {
        val start = api.loginStart(loginName)
        ceremony(authenticator.getAssertion(start.options.toString())) { response ->
            api.loginFinish(start.challengeId, response, deviceLabel, sessionKey)
        }
    }

    /** Sign up with a passkey: names and Terms acceptance, then the first method. */
    suspend fun register(
        tradeTag: String,
        loginName: String,
        acceptedTerms: String,
        deviceLabel: String,
        label: String? = null,
        sessionKey: String? = null,
    ): PasskeyFlowResult<WebAuthnRegisteredDto> = guarded {
        val start = api.registerStart(WebAuthnRegisterStartRequest(tradeTag, loginName, WebAuthnKind.PASSKEY))
        ceremony(authenticator.createCredential(start.options.toString())) { response ->
            api.registerFinish(WebAuthnRegisterFinishRequest(start.challengeId, response, deviceLabel, acceptedTerms, label), sessionKey)
        }
    }

    /** Re-prove it is you for [action] (a ConfirmAction object) → the confirm token (null for `key-test`). */
    suspend fun confirm(action: JsonObject): PasskeyFlowResult<ConfirmToken?> = guarded {
        val start = api.confirmStart(action)
        ceremony(authenticator.getAssertion(start.options.toString())) { response ->
            api.confirmFinish(start.challengeId, response).confirmToken?.let(::ConfirmToken)
        }
    }

    /** Add a passkey to the signed-in account (`confirmToken` from [confirm], none inside the sign-up window). */
    suspend fun addPasskey(confirmToken: ConfirmToken?, label: String? = null): PasskeyFlowResult<Unit> = guarded {
        val start = api.addKeyStart(WebAuthnAddKeyStartRequest(WebAuthnKind.PASSKEY, confirmToken?.value))
        ceremony(authenticator.createCredential(start.options.toString())) { response ->
            api.addKeyFinish(start.challengeId, response, label)
        }
    }

    private inline fun <T> ceremony(outcome: PasskeyOutcome, finish: (JsonObject) -> T): PasskeyFlowResult<T> {
        if (outcome !is PasskeyOutcome.Success) return PasskeyFlowResult.Ceremony(outcome)
        val response = PasskeyJson.parseObject(outcome.responseJson)
            ?: return PasskeyFlowResult.Ceremony(PasskeyOutcome.InvalidResponse(PasskeyJson.ResponseProblem.MALFORMED.code))
        return PasskeyFlowResult.Done(finish(response))
    }

    private inline fun <T> guarded(block: () -> PasskeyFlowResult<T>): PasskeyFlowResult<T> = try {
        block()
    } catch (e: X2fApiException) {
        PasskeyFlowResult.Api(e.status, e.error)
    }
}
