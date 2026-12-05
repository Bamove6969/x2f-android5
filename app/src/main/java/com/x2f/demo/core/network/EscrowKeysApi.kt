package com.x2f.demo.core.network

import com.x2f.demo.core.crypto.KeySyncException
import com.x2f.demo.core.crypto.SyncReader
import com.x2f.demo.core.crypto.TradeCopy
import com.x2f.demo.core.crypto.UnlockEnvelope
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/*
 * Escrow-key sync routes (contract §/v1/escrow-keys; web keySync.ts `httpKeySyncApi`, tradeKeys.ts `httpReaderState`
 * and `httpUnlockMethods`). The API stores ciphertext and public keys only.
 *
 * Every answer is parsed strictly: a field missing or of the wrong type is `api` ([KeySyncException]), as a non-2xx
 * answer is, except where the web reads a status on purpose: 404 on a trade copy or the reader (none), 403 on the
 * reader (a member without "Hold trade keys": the section is hidden), 409 on a trade PUT (a later copy is stored).
 * The [X2fApiException] stays the cause, so a caller can still tell a session problem apart.
 */

/** The caller's own reader as the API stores it (`GET /v1/escrow-keys/reader`); each unlock also has its row id. */
data class StoredReader(val id: String, val publicKey: String, val unlocks: List<StoredUnlock>)

data class StoredUnlock(val id: String?, val unlock: UnlockEnvelope)

/** `GET /v1/escrow-keys/reader`, read the way TradeKeys.tsx reads it. */
sealed interface ReaderState {
    data class Ready(val reader: StoredReader) : ReaderState

    /** 404: no reader key registered yet. */
    data object None : ReaderState

    /** 403: a member without "Hold trade keys" (taken away, or never given). [code] is the API's error code. */
    data class Hidden(val code: String) : ReaderState
}

/** `GET /v1/escrow-keys/unlock-methods`: the caller's own passkeys / security keys and PGP keys. Never TOTP. */
data class UnlockOptions(val keys: List<Key>, val pgp: List<Pgp>) {
    data class Key(
        /** `passkey` | `security-key`. */
        val kind: String,
        val label: String,
        /** base64url. */
        val credentialId: String,
    )

    data class Pgp(val fingerprint: String, val label: String, val publicKey: String)
}

/** One trade copy sealed to the caller (`GET /v1/escrow-keys/trades/:code`): the caller's own wrap only. */
class SealedCopy(val version: Long, val ciphertext: String, val wrapped: String) {
    override fun toString(): String = "SealedCopy(v$version)"
}

/** A `PUT /v1/escrow-keys/trades/:code` answer. */
sealed interface PutTradeResult {
    data object Ok : PutTradeResult

    /** 409 `stale-version`: the stored copy is at [version] (0 when the answer did not say). */
    data class Stale(val version: Long) : PutTradeResult
}

/** Web `KeySyncApi` (plus tradeKeys.ts's reader state and unlock methods); [EscrowKeysApi] is the HTTP one. */
interface KeySyncApi {
    suspend fun readers(): List<SyncReader>
    suspend fun putTrade(code: String, version: Long, copy: TradeCopy): PutTradeResult
    suspend fun deleteTrade(code: String)
    suspend fun listTrades(): List<Pair<String, Long>>
    suspend fun getTrade(code: String): SealedCopy?
    suspend fun readerState(): ReaderState
    suspend fun putReader(publicKey: String, unlocks: List<UnlockEnvelope>): String
    suspend fun unlockMethods(): UnlockOptions

    /** The holder only: the trades whose copy a revoked member's old key still opens. */
    suspend fun resealCodes(): List<String>
}

class EscrowKeysApi(private val t: X2fTransport) : KeySyncApi {

    private fun path(vararg p: String) = listOf("v1", "escrow-keys", *p)

    private fun api(cause: Throwable? = null) = KeySyncException(KeySyncException.API, cause)

    /** Runs [block]; any API refusal or malformed answer is `api` (the cause kept). */
    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: KeySyncException) {
        throw e
    } catch (e: X2fApiException) {
        throw api(e)
    } catch (e: SerializationException) {
        throw api(e)
    } catch (e: IllegalArgumentException) {
        throw api(e)
    }

    private suspend fun obj(method: HttpMethod, segments: List<String>, body: JsonElement? = null): JsonObject {
        val answer = t.exchange(method, segments, body = body)
        return t.decode(JsonElement.serializer(), answer) as? JsonObject ?: throw api()
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw api()

    private fun JsonObject.strOrNull(key: String): String? = when (val v = this[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (v.isString) v.content else throw api()
        else -> throw api()
    }

    private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw api()

    private fun JsonObject.arr(key: String): JsonArray = this[key] as? JsonArray ?: throw api()

    private fun JsonElement.o(): JsonObject = this as? JsonObject ?: throw api()

    override suspend fun readers(): List<SyncReader> = call {
        obj(HttpMethod.Get, path("readers")).arr("readers").map { r -> r.o().let { SyncReader(it.str("id"), it.str("publicKey")) } }
    }

    override suspend fun putTrade(code: String, version: Long, copy: TradeCopy): PutTradeResult = call {
        val body = buildJsonObject {
            put("version", version)
            put("ciphertext", copy.ciphertext)
            putJsonArray("wraps") {
                for (w in copy.wraps) addJsonObject {
                    put("readerId", w.readerId)
                    put("wrapped", w.wrapped)
                }
            }
        }
        try {
            t.exchange(HttpMethod.Put, path("trades", code), body = body)
            PutTradeResult.Ok
        } catch (e: X2fApiException) {
            if (e.status != 409) throw e
            // Web: `Number(body.version) || 0`.
            val v = (e.body?.raw?.get("version") as? JsonPrimitive)?.let { if (it.isString) it.content.trim().toLongOrNull() else it.longOrNull }
            PutTradeResult.Stale(v ?: 0L)
        }
    }

    override suspend fun deleteTrade(code: String) = call {
        t.exchange(HttpMethod.Delete, path("trades", code))
        Unit
    }

    override suspend fun listTrades(): List<Pair<String, Long>> = call {
        obj(HttpMethod.Get, path("trades")).arr("trades").map { x -> x.o().let { it.str("code") to it.long("version") } }
    }

    override suspend fun getTrade(code: String): SealedCopy? = call {
        try {
            val o = obj(HttpMethod.Get, path("trades", code))
            SealedCopy(o.long("version"), o.str("ciphertext"), o.str("wrapped"))
        } catch (e: X2fApiException) {
            if (e.status == 404) null else throw e
        }
    }

    override suspend fun readerState(): ReaderState = call {
        try {
            val o = obj(HttpMethod.Get, path("reader"))
            val unlocks = o.arr("unlocks").map { x ->
                val u = x.o()
                StoredUnlock(u.strOrNull("id"), UnlockEnvelope(u.str("method"), u.str("ref"), u.strOrNull("salt"), u.str("envelope")))
            }
            ReaderState.Ready(StoredReader(o.str("id"), o.str("publicKey"), unlocks))
        } catch (e: X2fApiException) {
            when (e.status) {
                404 -> ReaderState.None
                403 -> ReaderState.Hidden(e.error.code)
                else -> throw e
            }
        }
    }

    override suspend fun putReader(publicKey: String, unlocks: List<UnlockEnvelope>): String = call {
        val body = buildJsonObject {
            put("publicKey", publicKey)
            putJsonArray("unlocks") {
                for (u in unlocks) addJsonObject {
                    put("method", u.method)
                    put("ref", u.ref)
                    // tradeKeys.ts `putShape`: `salt` (null when absent) for `prf` only.
                    if (u.method == UnlockEnvelope.PRF) put("salt", u.salt)
                    put("envelope", u.envelope)
                }
            }
        }
        obj(HttpMethod.Put, path("reader"), body).str("id")
    }

    override suspend fun unlockMethods(): UnlockOptions = call {
        val o = obj(HttpMethod.Get, path("unlock-methods"))
        UnlockOptions(
            keys = o.arr("keys").map { x ->
                val k = x.o()
                val kind = k.str("kind")
                if (kind != WebAuthnKind.PASSKEY && kind != WebAuthnKind.SECURITY_KEY) throw api()
                UnlockOptions.Key(kind, k.str("label"), k.str("credentialId"))
            },
            pgp = o.arr("pgp").map { x -> x.o().let { UnlockOptions.Pgp(it.str("fingerprint"), it.str("label"), it.str("publicKey")) } },
        )
    }

    override suspend fun resealCodes(): List<String> = call {
        obj(HttpMethod.Get, path("reseal")).arr("codes").map { c -> (c as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw api() }
    }
}
