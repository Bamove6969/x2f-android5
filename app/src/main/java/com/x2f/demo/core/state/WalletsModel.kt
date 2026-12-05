package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.RecordCheck
import com.x2f.demo.core.security.WalletRecords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.text.Normalizer

/*
 * Settings, Your wallets (web apps/web/src/screens/Wallets.tsx, WalletRename.tsx, walletsCopy.ts,
 * wallets-model.ts): the payout wallets as GET /v1/wallets lists them (name, the end of the address and
 * status, never a balance), each with Make default, Rename and Remove. A row whose address is a swap of
 * one typed on this device (walletRecord.ts `matchesRecord`, WalletRecordStore) is marked and never
 * offered as the default. A team member gets the owner-only refusal (settings/OwnerOnly.tsx).
 */

/** walletsCopy.ts and Wallets.tsx, the list's words. COPY-UNSIGNED there. */
object WalletsCopy {
    const val TITLE = "Your wallets"
    const val INTRO = "X2F never takes custody of your coins. Link the Monero wallets you already use: you get paid to them and fund trades from them."
    const val SECTION = "Linked wallets"
    const val ONE_TIME_TAG = "One trade only"
    const val DEFAULT_TAG = "Default"
    const val MAKE_DEFAULT = "Make default"
    const val MAKE_DEFAULT_FAILED = "That wallet could not be made the default. Try again."
    const val MAKE_DEFAULT_WAITING = "That wallet is still waiting. You can make it the default once it is ready."
    const val NOT_MATCHING = "This address does not match the one you typed on this device."
    const val IN_USE_WORD = "In use"
    fun inUseNote(code: String) = "By trade $code. It comes back if that trade is cancelled before it is funded, unless you remove it."
    fun until(iso: String) = "Until ${formatDateTimeUtc(iso)}"
    const val REMOVE_FAILED = "That wallet could not be removed. Try again."
    fun removeLabel(name: String) = "Remove $name"

    /** This app's own words: the list could not be read (the web shows an empty list). */
    const val LOAD_FAILED = "Your wallets could not be loaded. Try again."

    /** This app's own words: signed out, nothing to list (the web's shell sends a signed-out visitor to log in). */
    const val SIGNED_OUT = "Log in to see your wallets."

    /** This app's own words: the add form is not in the app yet; a wallet can be added from a quote. */
    const val ADD_HERE_LATER = "To add a wallet, start a trade and pick Add a new address. Adding several at once is in X2F on the web."
}

/** walletsCopy.ts `RENAME`. COPY-UNSIGNED there. */
object RenameCopy {
    const val ACTION = "Rename"
    fun actionLabel(name: String) = "Rename $name"
    const val TITLE = "Rename wallet"
    const val FIELD = "Wallet name"
    const val HELP = "Only the name changes. The address, the default and any wait stay as they are."
    const val CAPPED = "You have renamed wallets 20 times today. Try again tomorrow."
    const val SAVE = "Save name"
    const val CANCEL = "Cancel"
    const val FAILED = "That wallet could not be renamed. Try again."
    const val GONE = "That wallet was removed from your list meanwhile."
}

/** settings/OwnerOnly.tsx: `teamCantDoTitle('owner-only')` and `teamCantDoText('owner-only')`. COPY-UNSIGNED there. */
object OwnerOnlyCopy {
    const val TITLE = "Only the owner can do this"
    const val TEXT = "Only the account owner can do this. Team members work on offers or trades, as their roles allow."
    const val CODE = "owner-only"
}

/** wallets-model.ts `walletStatus` and Wallets.tsx WalletRow: the status word, its tone, and the note under it. */
data class WalletRowStatus(val label: String, val waiting: Boolean, val note: String?)

/** A row of the list, as WalletRow draws it. */
data class WalletRow(
    val wallet: WalletDto,
    /** walletRecord.ts `matchesRecord`: false for a swap of an address typed on this device (or records unreadable). */
    val matches: Boolean,
) {
    private val inUse: String? get() = wallet.inUseByTrade

    /** Review 17 Nov (b) M1: In use (by a trade in setup), else Ready / Waiting with "Until …". */
    val status: WalletRowStatus get() = when {
        inUse != null -> WalletRowStatus(WalletsCopy.IN_USE_WORD, waiting = true, note = WalletsCopy.inUseNote(inUse!!))
        wallet.usable -> WalletRowStatus("Ready", waiting = false, note = null)
        else -> WalletRowStatus("Waiting", waiting = true, note = WalletsCopy.until(wallet.usableFrom))
    }

    /** Owner, 17 Nov 2026: a saved wallet that works and matches may be made the default (not one already, not one-time). */
    val canMakeDefault: Boolean get() = !wallet.isDefault && !wallet.oneTime && wallet.usable && matches

    /** Owner demo note #226: any open wallet can be renamed (not one a trade is using). */
    val canRename: Boolean get() = inUse == null

    /** "…a1b2c3 · One trade only · Default". */
    val addressLine: String get() = buildString {
        append("…").append(wallet.addressEnd)
        if (wallet.oneTime) append(" · ").append(WalletsCopy.ONE_TIME_TAG)
        if (wallet.isDefault) append(" · ").append(WalletsCopy.DEFAULT_TAG)
    }
}

/** walletLabel.ts `cleanWalletLabel`: the name as stored (NFC, trimmed), or null when the rule refuses it. */
fun cleanWalletLabel(raw: String, addresses: List<String> = emptyList()): String? =
    if (walletLabelProblem(raw, addresses) != null) null else Normalizer.normalize(raw, Normalizer.Form.NFC).trim()

/** WalletRename.tsx `renameReady`: allowed by the rule, and a change from [current]. */
fun renameReady(raw: String, current: String, addresses: List<String> = emptyList()): Boolean {
    val clean = cleanWalletLabel(raw, addresses)
    return clean != null && clean != current
}

/** WalletRename.tsx `save`'s error line. */
fun renameError(e: Throwable, typed: String, addresses: List<String>): String = when ((e as? X2fApiException)?.error?.code) {
    "not-found" -> RenameCopy.GONE
    "bad-request" -> walletNameHelp(typed, addresses) ?: RenameCopy.FAILED
    "slow-down" -> RenameCopy.CAPPED
    else -> refusalText(e, RenameCopy.FAILED)
}

/** Wallets.tsx `makeDefault`'s error line. */
fun makeDefaultError(e: Throwable): String =
    if ((e as? X2fApiException)?.error?.code == "wallet-not-ready") WalletsCopy.MAKE_DEFAULT_WAITING else WalletsCopy.MAKE_DEFAULT_FAILED

/** The rows for [list] under one read of this device's records; null records (unreadable) fail closed: no row matches. */
fun walletRowsOf(list: List<WalletDto>, check: RecordCheck?): List<WalletRow> =
    list.map { w -> WalletRow(w, matches = check != null && w.address != null && check.matchesRecord(w.id, w.address)) }

/** What the screen calls (a fake in tests; [asWalletsScreenApi] in the app). */
interface WalletsScreenApi {
    suspend fun list(): List<WalletDto>
    suspend fun remove(id: String)
    suspend fun setDefault(id: String)
    suspend fun rename(id: String, label: String)
}

fun X2fApiEndpoints.asWalletsScreenApi(): WalletsScreenApi {
    val w = wallets
    return object : WalletsScreenApi {
        override suspend fun list() = w.list()

        // Wallets.tsx `remove`: the row leaves on any success (a 202 staged removal included).
        override suspend fun remove(id: String) {
            w.remove(id)
        }

        override suspend fun setDefault(id: String) = w.setDefault(id)
        override suspend fun rename(id: String, label: String) = w.rename(id, label)
    }
}

/** The open Rename sheet (WalletRename.tsx). */
data class RenameUi(val wallet: WalletDto, val name: String, val saving: Boolean = false, val error: String? = null) {
    override fun toString(): String = "RenameUi(id=${wallet.id}, saving=$saving, error=${error != null})"
}

data class WalletsState(
    /** null while the first read runs; the list as read. */
    val rows: List<WalletRow>? = null,
    val loadFailed: Boolean = false,
    val error: String? = null,
    val rename: RenameUi? = null,
) {
    /** The addresses this screen has (the rename's name may not spell their ends). */
    val addresses: List<String> get() = rows.orEmpty().mapNotNull { it.wallet.address }

    /** The Rename sheet's sentence for the typed name, or null. */
    val renameHelp: String? get() = rename?.let { walletNameHelp(it.name, addresses) }

    /** The Rename sheet's Save is enabled. */
    val canSaveRename: Boolean get() = rename?.let { !it.saving && renameReady(it.name, it.wallet.label, addresses) } == true

    override fun toString(): String = "WalletsState(rows=${rows?.size}, loadFailed=$loadFailed, error=${error != null}, rename=$rename)"
}

/**
 * Your wallets ([WalletsState]). One write at a time (the web's buttons wait on one promise each); a row's
 * Make default reads the list again (the API marks the default), Remove drops the row, Rename sets its name.
 */
class WalletsViewModel(
    private val api: WalletsScreenApi,
    private val records: WalletRecords,
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(WalletsState())
    val state: StateFlow<WalletsState> = _state.asStateFlow()
    private val writes = Mutex()

    init {
        load()
    }

    /** Wallets.tsx `load`: the list (the rule it also reads is the add form's, not in the app yet). */
    fun load() {
        scope.launch {
            _state.update { it.copy(loadFailed = false) }
            readList(failed = { _state.update { it.copy(loadFailed = true) } })
        }
    }

    private suspend fun readList(failed: () -> Unit) {
        val list = try {
            api.list()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed()
            return
        }
        // One read of this device's records for the whole list, off Main; unreadable: no row matches.
        val check = try {
            records.check()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        _state.update { it.copy(rows = walletRowsOf(list, check), loadFailed = false) }
    }

    private fun write(block: suspend () -> Unit) {
        if (!writes.tryLock()) return
        scope.launch {
            try {
                block()
            } finally {
                writes.unlock()
            }
        }
    }

    /** Wallets.tsx `remove`: no confirm (removal cannot redirect money); the row leaves on success. */
    fun remove(id: String) = write {
        _state.update { it.copy(error = null) }
        try {
            api.remove(id)
            _state.update { s -> s.copy(rows = s.rows?.filterNot { it.wallet.id == id }) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(error = WalletsCopy.REMOVE_FAILED) }
        }
    }

    /** Wallets.tsx `makeDefault`: only a row that may be the default; then the list is read again. */
    fun makeDefault(id: String) {
        val row = _state.value.rows?.firstOrNull { it.wallet.id == id } ?: return
        if (!row.canMakeDefault) return
        write {
            _state.update { it.copy(error = null) }
            try {
                api.setDefault(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = makeDefaultError(e)) }
                return@write
            }
            readList(failed = {})
        }
    }

    /** A row's Rename: opens the sheet with its current name. */
    fun openRename(id: String) {
        val row = _state.value.rows?.firstOrNull { it.wallet.id == id } ?: return
        if (!row.canRename) return
        _state.update { it.copy(error = null, rename = RenameUi(row.wallet, row.wallet.label)) }
    }

    fun typeRename(name: String) = _state.update { s -> s.copy(rename = s.rename?.copy(name = name, error = null)) }

    fun closeRename() = _state.update { s -> if (s.rename?.saving == true) s else s.copy(rename = null) }

    /** WalletRename.tsx `save`: `PUT /v1/wallets/:id/label { label }` with the cleaned name; the row takes it. */
    fun saveRename() {
        val s = _state.value
        val r = s.rename ?: return
        if (!s.canSaveRename) return
        val addresses = s.addresses
        val clean = cleanWalletLabel(r.name, addresses) ?: return
        write {
            _state.update { st -> st.copy(rename = st.rename?.copy(saving = true, error = null)) }
            try {
                api.rename(r.wallet.id, clean)
                _state.update { st ->
                    st.copy(
                        rows = st.rows?.map { if (it.wallet.id == r.wallet.id) it.copy(wallet = it.wallet.copy(label = clean)) else it },
                        rename = null,
                    )
                }
            } catch (e: CancellationException) {
                _state.update { st -> st.copy(rename = st.rename?.copy(saving = false)) }
                throw e
            } catch (e: Exception) {
                _state.update { st -> st.copy(rename = st.rename?.copy(saving = false, error = renameError(e, r.name, addresses))) }
            }
        }
    }
}
