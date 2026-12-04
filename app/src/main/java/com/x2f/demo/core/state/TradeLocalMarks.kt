package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/*
 * The trade marks this device keeps outside the escrow and chat stores, and their local purge: a port of
 * web apps/web/src/chat/localPurge.ts and apps/web/src/screens/trade/{warned,confirmSkip}.ts.
 *
 * The web keeps these in localStorage under `x2f.*` keys; here they live in their own namespace of the
 * KeystoreVault ([TradeLocalMarks.PREFIX], values sealed with AES-256-GCM, written with commit()), so the
 * purge can list "every key of ours that names the trade" without ever touching the chat (`x2f.chat.*`) or
 * escrow (`escrow_run_v1_*`, party, signals, confirmed trade) entries, which the web's purge does not touch
 * either: the chat engine erases a chat on its own 410, and the escrow store follows the runtime's keep rule.
 *
 *  - `deleteAt`: one entry, trade code → ISO self-destruct date (web `x2f.deleteAt`), so a trade the server has
 *    already deleted (404) is still cleaned up at the next start.
 *  - `warned.<kind>.<code>`: the release warning was gone past once for this trade (web warned.ts).
 *  - `noconfirm.<kind>.<user>`: "Do not show me this warning again" for the signed-in account (web confirmSkip.ts).
 *  - A store owned elsewhere can add its own deleter ([TradeLocalMarks.registerLocalPurge]).
 *
 * Fail closed (unlike the web, whose purge swallows a failed delete): [TradeLocalMarks.purgeTradeLocally] reports
 * done only when every deleter ran and every key went; otherwise it keeps the date entry, so the next start or the
 * trade room tries again, and the room never shows "self-destructed" over copies still on this device.
 */

/** The narrow vault seam of the marks (a fake in unit tests); values are sealed at rest by [KeystoreVault]. */
interface LocalMarksVault {
    /** Every key stored in the vault (names only). */
    fun keys(): Set<String>

    /** The value under [key], or null (missing or never decryptable); throws on a transient failure. */
    fun read(key: String): String?

    /** Stores [value]; throws when the write did not land. */
    fun write(key: String, value: String)

    /** Removes [key]; throws when the removal did not land. */
    fun remove(key: String)
}

fun KeystoreVault.asLocalMarksVault(): LocalMarksVault {
    val vault = this
    return object : LocalMarksVault {
        override fun keys(): Set<String> = vault.keys()
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun remove(key: String) = vault.remove(key, sync = true)
        override fun toString(): String = "KeystoreLocalMarksVault"
    }
}

/** Web warned.ts `WarnKind`: the "once per trade" warnings. */
enum class WarnKind(val wire: String) { RELEASE("release") }

/** Web confirmSkip.ts `ConfirmKind`: the two taps whose warning a user may turn off on this device. */
enum class ConfirmKind(val wire: String) { PAID("paid"), RELEASE("release") }

/** Web localPurge.ts `EndedFacts`: the view fields the device checks before it deletes anything. */
data class EndedFacts(val state: String, val closedAt: String?, val deleteAt: String?, val appealUntil: String?) {
    companion object {
        fun of(v: TradeViewDto) = EndedFacts(v.state, v.closedAt, v.deleteAt, v.appealUntil)
    }
}

/** Web localPurge.ts `ServerTradeAnswer`: what the server says about a trade at start-up. */
sealed interface ServerTradeAnswer {
    data object Gone : ServerTradeAnswer

    data class View(val deleteAt: String?, val serverNow: String, val facts: EndedFacts) : ServerTradeAnswer

    data object Unknown : ServerTradeAnswer
}

/** Web localPurge.ts `ConfirmDeps`. */
interface LocalPurgeConfirm {
    /** The server's current time in ms, or null when it cannot be read. */
    suspend fun serverNow(): Long?

    /** The trade as the server answers this session now. */
    suspend fun trade(code: String): ServerTradeAnswer
}

class TradeLocalMarks(private val vault: LocalMarksVault) {
    /** Web warned.ts / confirmSkip.ts `memory`: a mark whose write failed still holds for this process. */
    private val memory = ConcurrentHashMap.newKeySet<String>()
    private val deleters = ConcurrentHashMap<String, suspend (String) -> Unit>()
    private val mapLock = Any()

    @Volatile private var user: String? = null

    private fun codeOf(code: String): String = normalizeTradeCode(code) ?: code.trim()

    // ── warned.ts ────────────────────────────────────────────────────

    private fun warnKey(kind: WarnKind, code: String) = "${PREFIX}warned.${kind.wire}.${codeOf(code)}"

    /** The user went past this warning for this trade on this device (memory when the vault failed). */
    fun warned(kind: WarnKind, code: String): Boolean {
        val k = warnKey(kind, code)
        if (k in memory) return true
        return try {
            vault.read(k) == "1"
        } catch (_: Exception) {
            false
        }
    }

    fun setWarned(kind: WarnKind, code: String) {
        val k = warnKey(kind, code)
        memory += k
        try {
            vault.write(k, "1")
        } catch (_: Exception) {
            // Memory above still remembers it for this process.
        }
    }

    // ── confirmSkip.ts ───────────────────────────────────────────────

    /** The signed-in account the ticks belong to (its public name), or null while unknown. */
    fun setConfirmUser(name: String?) {
        user = name?.takeIf { it.isNotEmpty() }
    }

    private fun skipKey(kind: ConfirmKind, who: String) = "${PREFIX}noconfirm.${kind.wire}.$who"

    /** The user ticked "Do not show me this warning again" for this tap on this device; false while the user is unknown. */
    fun confirmSkipped(kind: ConfirmKind): Boolean {
        val who = user ?: return false
        val k = skipKey(kind, who)
        if (k in memory) return true
        return try {
            vault.read(k) == "1"
        } catch (_: Exception) {
            false
        }
    }

    /** Remembers the tick for the current user; does nothing while the user is unknown. */
    fun skipConfirm(kind: ConfirmKind) {
        val who = user ?: return
        val k = skipKey(kind, who)
        memory += k
        try {
            vault.write(k, "1")
        } catch (_: Exception) {
            // Memory above still remembers it for this process.
        }
    }

    // ── localPurge.ts: the date map ──────────────────────────────────

    /** Trade code → ISO self-destruct date. Anything else stored there is dropped. Throws on a transient vault failure. */
    private fun readMap(): MutableMap<String, String> {
        val raw = vault.read(DELETE_AT_KEY) ?: return mutableMapOf()
        val obj = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return mutableMapOf()
        val out = linkedMapOf<String, String>()
        for ((k, v) in obj) {
            val d = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (d != null && isoMs(d) != null) out[k] = d
        }
        return out
    }

    private fun writeMap(m: Map<String, String>) {
        if (m.isEmpty()) vault.remove(DELETE_AT_KEY)
        else vault.write(DELETE_AT_KEY, JsonObject(m.mapValues { JsonPrimitive(it.value) }).toString())
    }

    /** Web `rememberDeleteAt`: remembers (or, with null, forgets) when [code] self-destructs. A date that does not parse is ignored. */
    fun rememberDeleteAt(code: String, deleteAt: String?) {
        val c = codeOf(code)
        try {
            synchronized(mapLock) {
                val m = readMap()
                if (deleteAt == null) {
                    if (m.remove(c) == null) return
                } else {
                    if (isoMs(deleteAt) == null || m[c] == deleteAt) return
                    m[c] = deleteAt
                }
                writeMap(m)
            }
        } catch (_: Exception) {
            // Nothing kept then: the next view remembers it again.
        }
    }

    /** The stored date of [code], or null. */
    fun deleteAtOf(code: String): String? = try {
        synchronized(mapLock) { readMap()[codeOf(code)] }
    } catch (_: Exception) {
        null
    }

    /** Web `localPurgeDue`: the trades whose self-destruct time has come at [nowMs] (server time). */
    fun localPurgeDue(nowMs: Long): List<String> = try {
        synchronized(mapLock) { readMap() }.filter { (_, at) -> isoMs(at)!! <= nowMs }.keys.toList()
    } catch (_: Exception) {
        emptyList()
    }

    private fun hasDates(): Boolean = try {
        synchronized(mapLock) { readMap() }.isNotEmpty()
    } catch (_: Exception) {
        false
    }

    // ── localPurge.ts: the purge ─────────────────────────────────────

    /** Web `registerLocalPurge`: adds a store's deleter (a second one by the same name replaces the first). Returns an unregister function. */
    fun registerLocalPurge(name: String, deleter: suspend (String) -> Unit): () -> Unit {
        deleters[name] = deleter
        return { deleters.remove(name, deleter) }
    }

    /**
     * Web `purgeTradeLocally`: deletes everything this device keeps about [code] here: each registered store, then
     * every key of this namespace naming the code, then its date. Returns true only when all of it went; on any
     * failure the date is kept (the purge is tried again) and false is returned. Never touches the chat or escrow
     * entries.
     */
    suspend fun purgeTradeLocally(code: String): Boolean {
        val c = codeOf(code)
        if (c.isEmpty()) return false
        var ok = true
        for (del in deleters.values.toList()) {
            try {
                del(c)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ok = false // one store failing never keeps the others
            }
        }
        try {
            val doomed = vault.keys().filter { it != DELETE_AT_KEY && it.startsWith(PREFIX) && it.contains(c) }
            for (k in doomed) {
                try {
                    vault.remove(k)
                } catch (_: Exception) {
                    ok = false
                }
            }
        } catch (_: Exception) {
            ok = false
        }
        if (!ok) return false
        return try {
            synchronized(mapLock) {
                val m = readMap()
                if (m.remove(c) != null) writeMap(m)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Web `runConfirmedLocalPurge`: the trades whose stored date has passed by the SERVER's clock, each deleted from
     * this device only once the server confirms it (gone: 404; or a view whose own date has passed and which itself
     * shows the trade ended). A view with no date (or a later one) is remembered as the server says now. Returns the
     * codes whose purge was done in full.
     */
    suspend fun runConfirmedLocalPurge(deps: LocalPurgeConfirm): List<String> {
        if (!hasDates()) return emptyList() // nothing stored: no request at all
        val now = deps.serverNow() ?: return emptyList()
        val done = mutableListOf<String>()
        for (code in localPurgeDue(now)) {
            when (val a = deps.trade(code)) {
                ServerTradeAnswer.Gone -> if (purgeTradeLocally(code)) done += code
                is ServerTradeAnswer.View -> {
                    val srv = isoMs(a.serverNow) ?: continue
                    val at = a.deleteAt?.let(::isoMs)
                    if (at != null && at <= srv && endedForLocalPurge(a.facts, srv)) {
                        if (purgeTradeLocally(code)) done += code
                    } else if (a.deleteAt == null || (at != null && at > srv)) {
                        // No date any more (late coins escalated it) or a later one: keep, and remember what the server says.
                        rememberDeleteAt(code, a.deleteAt)
                    }
                    // A past date on a view that does not show the trade ended: nothing is done.
                }
                ServerTradeAnswer.Unknown -> Unit
            }
        }
        return done
    }

    override fun toString(): String = "TradeLocalMarks"

    companion object {
        /** This store's namespace in the vault (the web's `x2f.*` localStorage keys). */
        const val PREFIX = "x2f.local."

        /** Web `x2f.deleteAt`. */
        const val DELETE_AT_KEY = "${PREFIX}deleteAt"

        /** @x2f/trade retention.ts TRADE_KEEP_DAYS (= CHAT_AFTER_CLOSE_DAYS). */
        const val TRADE_KEEP_DAYS = 30L

        private const val DAY_MS = 86_400_000L
        private val ENDED_STATES = setOf("released", "refunded", "cancelled", "lapsed")

        /** An ISO-8601 instant in ms, or null when it does not parse. */
        fun isoMs(s: String?): Long? {
            if (s == null) return null
            return try {
                Instant.parse(s).toEpochMilli()
            } catch (_: Exception) {
                try {
                    java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
                } catch (_: Exception) {
                    null
                }
            }
        }

        /**
         * Web `endedForLocalPurge` (review round 1, I2): the view itself shows the trade ended: a closed state with a
         * close time, no ruling still open to appeal at [nowMs], and a date no sooner than TRADE_KEEP_DAYS after the
         * close. The API's date alone is never enough.
         */
        fun endedForLocalPurge(v: EndedFacts, nowMs: Long): Boolean {
            if (v.state !in ENDED_STATES) return false
            val closed = isoMs(v.closedAt) ?: return false
            val at = isoMs(v.deleteAt) ?: return false
            val appeal = isoMs(v.appealUntil)
            if (appeal != null && appeal > nowMs) return false
            return at >= closed + TRADE_KEEP_DAYS * DAY_MS
        }
    }
}

/**
 * Web localPurge.ts drops `x2f.fund.<mark>.<code>` (fund.ts) with its other per-trade keys; here the funding marks live in
 * the party vault ([FundMarkStore]), so this deleter erases exactly those two keys of [code] (a normalised trade code),
 * and throws when one of them is kept (the purge is then not done).
 */
fun fundMarksDeleter(vault: SignalsVault): suspend (String) -> Unit = { code ->
    for (m in FundMark.entries) {
        val k = "${FundMarkStore.KEY_PREFIX}${m.key}.$code"
        if (vault.contains(k) && (!vault.erase(k) || vault.contains(k))) throw IllegalStateException("a funding mark was kept")
    }
}

/**
 * Web localPurge.ts `serverConfirm` over the app's API: `GET /v1/news` `serverNow`, and `GET /v1/trades/:code` where
 * only a 404 counts as gone and anything unreadable is unknown.
 */
fun X2fApiEndpoints.asLocalPurgeConfirm(): LocalPurgeConfirm {
    val api = this
    return object : LocalPurgeConfirm {
        override suspend fun serverNow(): Long? = try {
            TradeLocalMarks.isoMs(api.news.serverNow())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        override suspend fun trade(code: String): ServerTradeAnswer = try {
            val v = api.trades.get(code)
            if (TradeLocalMarks.isoMs(v.serverNow) == null || (v.deleteAt != null && TradeLocalMarks.isoMs(v.deleteAt) == null)) {
                ServerTradeAnswer.Unknown
            } else {
                ServerTradeAnswer.View(
                    v.deleteAt, v.serverNow,
                    EndedFacts(
                        v.state,
                        v.closedAt?.takeIf { TradeLocalMarks.isoMs(it) != null },
                        v.deleteAt,
                        v.appealUntil?.takeIf { TradeLocalMarks.isoMs(it) != null },
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            if (e.status == 404) ServerTradeAnswer.Gone else ServerTradeAnswer.Unknown
        } catch (_: Exception) {
            ServerTradeAnswer.Unknown
        }

        override fun toString(): String = "ApiLocalPurgeConfirm"
    }
}
