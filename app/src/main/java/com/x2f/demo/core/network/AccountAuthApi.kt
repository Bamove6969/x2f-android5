package com.x2f.demo.core.network

import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/*
 * The trader account routes a native sign-up and sign-in need besides WebAuthn ([WebAuthnApi]).
 * Server truth (Bamove6969/X2F origin/main):
 * - `GET /v1/terms`, `GET /v1/account/me`, `POST /v1/account/terms`: apps/api/src/routes/account.ts
 *   (`accountRoutes`, `overview`).
 * - `POST /v1/account/onboarding/end`: apps/api/src/auth/confirm.ts `endOnboarding` (409
 *   `second-method-required` while the account holds fewer than two kinds of login method).
 * - `POST /v1/account/totp/start|finish`: apps/api/src/auth/totp.ts `enrolStart` / `enrolFinish`.
 * - `POST /v1/account/recovery-codes`, `POST /v1/account/recovery-code/reveal`, `POST /v1/login/backup`:
 *   apps/api/src/auth/recovery.ts.
 * - `POST /v1/login/approval/:id/poll|cancel`: apps/api/src/auth/approval.ts.
 * - `POST /v1/logout`: apps/api/src/auth/sessions.ts `logoutRoute`.
 *
 * Secrets in answers (the TOTP secret, a recovery code) live only in the returned objects, whose
 * `toString()` redacts them; nothing here stores them.
 */

/** `GET /v1/terms` → `{ version }`: the Terms version a sign-up's `acceptedTerms` must equal. */
@Serializable
data class TermsVersionDto(val version: String)

/** `POST /v1/account/terms { version }` (a trader sends no signature since owner demo note #187). */
@Serializable
data class AcceptTermsRequest(val version: String)

/**
 * `GET /v1/account/me` (`AccountOverview`, packages/auth-client/src/api.ts). Only the fields the app
 * reads are typed; the optional ones are optional on the server too ("older API builds do not send it").
 */
@Serializable
data class AccountMeDto(
    val tradeTag: String,
    val kind: String = "trader",
    /** `pgp`, `passkey`, `security-key`, `totp`, `recovery-codes` (routes/account.ts `methodTypes`). */
    val methods: List<String> = emptyList(),
    val termsCurrent: Boolean = true,
    /** The account holds fewer than two kinds of login method and its sign-up window is over. */
    val setupOnly: Boolean = false,
    /** A replaced recovery code waits to be shown once (`POST /v1/account/recovery-code/reveal`). */
    val recoveryCodeToShow: Boolean = false,
    val needsLoginName: Boolean = false,
    val hasBackup: Boolean = false,
    val recoveryUntil: String? = null,
    val accountType: String? = null,
    /** A team member's membership; null (or absent) for the account's own owner (Quote.tsx `me.member == null`). */
    val member: JsonElement? = null,
) {
    /** The account's own owner (not a team member): the one who may add payout wallets (web `canAddAddress`). */
    val isOwner: Boolean get() = member == null || member is JsonNull
}

/** `POST /v1/confirm/pgp/start { action }` (auth/pgp.ts). */
@Serializable
data class PgpConfirmStartRequest(val action: JsonObject)

/** A PGP challenge (`IssuedChallenge`): the message encrypted to the account's key, to decrypt and answer. */
@Serializable
data class PgpChallengeDto(val challengeId: String, val encryptedMessage: String)

/** `POST /v1/confirm/pgp/finish { challengeId, code }`. */
@Serializable
data class PgpConfirmFinishRequest(val challengeId: String, val code: String) {
    override fun toString(): String = "PgpConfirmFinishRequest(challengeId=$challengeId, code=<redacted>)"
}

/** `{ confirmToken }` from a confirm route; redacted in `toString()`. */
@Serializable
data class ConfirmTokenDto(val confirmToken: String) {
    override fun toString(): String = "ConfirmTokenDto(<redacted>)"
}

/** `confirmToken` is omitted inside the creating session's sign-up window (confirm.ts `onlyIfNew`). */
@Serializable
data class ConfirmTokenRequest(val confirmToken: String? = null) {
    override fun toString(): String = "ConfirmTokenRequest(confirmToken=${if (confirmToken == null) "null" else "<redacted>"})"
}

/** `POST /v1/account/totp/start` → `{ challengeId, otpauthUri, secret }` (base32 secret, for the authenticator app only). */
@Serializable
data class TotpEnrolDto(val challengeId: String, val otpauthUri: String, val secret: String) {
    override fun toString(): String = "TotpEnrolDto(challengeId=$challengeId, otpauthUri=<redacted>, secret=<redacted>)"
}

@Serializable
data class TotpFinishRequest(val challengeId: String, val code: String) {
    override fun toString(): String = "TotpFinishRequest(challengeId=$challengeId, code=<redacted>)"
}

/** `POST /v1/account/recovery-codes` → `{ codes }` (one 16-word phrase, `RECOVERY_CODE_COUNT`). */
@Serializable
data class RecoveryCodesDto(val codes: List<String>) {
    override fun toString(): String = "RecoveryCodesDto(<${codes.size} redacted>)"
}

/** `POST /v1/account/recovery-code/reveal` → `{ code }`, once. */
@Serializable
data class RecoveryCodeRevealDto(val code: String) {
    override fun toString(): String = "RecoveryCodeRevealDto(<redacted>)"
}

/** `POST /v1/login/backup { loginName, kind: 'recovery-code', code, deviceLabel }`. */
@Serializable
data class BackupLoginRequest(
    val loginName: String,
    // No default: X2fJson leaves defaults out, and the server needs `kind` on the wire.
    val kind: String,
    val code: String,
    val deviceLabel: String,
) {
    override fun toString(): String = "BackupLoginRequest(loginName=<redacted>, kind=$kind, code=<redacted>, deviceLabel=$deviceLabel)"
}

/** `{ status: 'ok' }` from the backup login. */
@Serializable
data class StatusDto(val status: String)

/**
 * `POST /v1/login/approval/:id/poll` (approval.ts `PollResult`): `waiting` (`expiresAt`), `ok`
 * (session cookie set; `loggedOut` labels), `blocked` or `expired`.
 */
@Serializable
data class ApprovalPollDto(
    val status: String,
    val expiresAt: String? = null,
    val loggedOut: List<String> = emptyList(),
)

/** The trader account and login routes listed at the top of this file. */
class AccountAuthApi internal constructor(private val t: X2fTransport) {

    suspend fun terms(): TermsVersionDto = t.get(listOf("v1", "terms"), TermsVersionDto.serializer())

    /** 401 `not-authenticated` without a session; 401 `session-proof-required` for a bound session without a fresh proof. */
    suspend fun me(): AccountMeDto = t.get(listOf("v1", "account", "me"), AccountMeDto.serializer())

    /**
     * `GET /v1/team/me` (web authApi `myTeamAccess`): a team member's own access, `{ name, chatLabel, lead, preset,
     * groups: [{ id, label, boxes: [{ id, label, does, always, ready }] }], serverNow }`. Kept raw: read it with
     * [com.x2f.demo.core.state.boxesOf], which fails closed on anything unexpected.
     */
    suspend fun teamMe(): JsonElement = t.get(listOf("v1", "team", "me"), JsonElement.serializer())

    /** `POST /v1/confirm/pgp/start { action }` → the challenge to decrypt (confirm-it's-you with the account's PGP key). */
    suspend fun confirmPgpStart(action: JsonObject): PgpChallengeDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "confirm", "pgp", "start"),
            t.encode(PgpConfirmStartRequest.serializer(), PgpConfirmStartRequest(action)),
            PgpChallengeDto.serializer(),
        )

    /** `POST /v1/confirm/pgp/finish { challengeId, code }` → `{ confirmToken }` (401 `code-invalid`, 400 `challenge-expired`). */
    suspend fun confirmPgpFinish(challengeId: String, code: String): ConfirmTokenDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "confirm", "pgp", "finish"),
            t.encode(PgpConfirmFinishRequest.serializer(), PgpConfirmFinishRequest(challengeId, code)),
            ConfirmTokenDto.serializer(),
        )

    /** 204; 400 `terms-not-accepted { version }` unless [version] is the current one. */
    suspend fun acceptTerms(version: String) =
        t.sendUnit(HttpMethod.Post, listOf("v1", "account", "terms"), t.encode(AcceptTermsRequest.serializer(), AcceptTermsRequest(version)))

    /** Never 401: revokes the cookie's session and clears it (and the bound cookie). */
    suspend fun logout() = t.sendUnit(HttpMethod.Post, listOf("v1", "logout"))

    /** 409 `second-method-required` while fewer than two kinds of login method are held. */
    suspend fun endOnboarding() = t.sendUnit(HttpMethod.Post, listOf("v1", "account", "onboarding", "end"))

    suspend fun totpStart(confirmToken: String? = null): TotpEnrolDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "account", "totp", "start"),
            t.encode(ConfirmTokenRequest.serializer(), ConfirmTokenRequest(confirmToken)),
            TotpEnrolDto.serializer(),
        )

    /** `{ ok: true }`; 401 `code-invalid` (retry on the same challenge), 400 `challenge-expired`. */
    suspend fun totpFinish(challengeId: String, code: String) =
        t.sendUnit(HttpMethod.Post, listOf("v1", "account", "totp", "finish"), t.encode(TotpFinishRequest.serializer(), TotpFinishRequest(challengeId, code)))

    suspend fun newRecoveryCodes(confirmToken: String? = null): RecoveryCodesDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "account", "recovery-codes"),
            t.encode(ConfirmTokenRequest.serializer(), ConfirmTokenRequest(confirmToken)),
            RecoveryCodesDto.serializer(),
        )

    /** 404 `not-found` when no replaced code waits for this session. */
    suspend fun revealRecoveryCode(): RecoveryCodeRevealDto =
        t.send(HttpMethod.Post, listOf("v1", "account", "recovery-code", "reveal"), null, RecoveryCodeRevealDto.serializer())

    /** Opens a full session (and may bind it to [sessionKey]); 401 `credentials-invalid` for any miss. */
    suspend fun backupLogin(loginName: String, code: String, deviceLabel: String, sessionKey: String? = null): StatusDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "login", "backup"),
            t.encode(BackupLoginRequest.serializer(), BackupLoginRequest(loginName, RECOVERY_CODE_KIND, code, deviceLabel)),
            StatusDto.serializer(),
            sessionKeyHeaders(sessionKey),
        )

    /** Needs the device and approval cookies of the login that waits; the `ok` answer opens the session. */
    suspend fun pollApproval(approvalId: String, sessionKey: String? = null): ApprovalPollDto =
        t.send(HttpMethod.Post, listOf("v1", "login", "approval", approvalId, "poll"), null, ApprovalPollDto.serializer(), sessionKeyHeaders(sessionKey))

    suspend fun cancelApproval(approvalId: String) =
        t.sendUnit(HttpMethod.Post, listOf("v1", "login", "approval", approvalId, "cancel"))

    /**
     * `GET /v1/account/approvals` (approval.ts `views`): the open approvals this logged-in device may answer, newest
     * first. Kept raw: read with [com.x2f.demo.core.state.parseApprovals], which drops anything malformed.
     */
    suspend fun approvals(): JsonElement = t.get(listOf("v1", "account", "approvals"), JsonElement.serializer())

    /**
     * `POST /v1/account/approvals/:id` with exactly `{ choice }`, `{ choice, logOut }` or `{ block: true }`
     * ([com.x2f.demo.core.state.decisionBody]) → `{ outcome }`. 409 `approval-ended`, 409 `too-many-devices`
     * `{ sessions }`, 429 `slow-down`.
     */
    suspend fun decideApproval(id: String, body: JsonObject): JsonElement =
        t.send(HttpMethod.Post, listOf("v1", "account", "approvals", id), body, JsonElement.serializer())

    /** `GET /v1/account/security/devices` → `{ oneDevice, maxDevices }` (raw). */
    suspend fun deviceSettings(): JsonElement = t.get(listOf("v1", "account", "security", "devices"), JsonElement.serializer())

    companion object {
        const val RECOVERY_CODE_KIND = "recovery-code"
    }
}
