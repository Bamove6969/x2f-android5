package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.AddWalletsRequest
import com.x2f.demo.core.network.WalletAddResult
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.WalletItemRequest
import com.x2f.demo.core.network.WalletRuleDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.RecordCheck
import com.x2f.demo.core.security.TypedAddressRecords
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
 *
 * Add a wallet (Wallets.tsx `RulePopup`, the add form, `save`): up to [MAX_WALLET_BATCH] wallets under one
 * confirm-it's-you ([withConfirm], [WalletConfirmFlow]); each saved address is recorded on this device
 * (TypedAddressRecords, KeystoreVault) and never written anywhere else. `?add=1` (a take refused 409
 * `no-wallet`) opens the popup on arrival and goes back to the quote once every new wallet works.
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
}

/** Wallets.tsx and walletsCopy.ts: the add form's words. COPY-UNSIGNED there. */
object WalletsAddCopy {
    const val ADD = "Add a wallet"
    const val POPUP_TITLE = "Before you add a wallet"
    const val CONTINUE = "Continue"
    const val FORM_TITLE = "Add a wallet"
    const val APP_HINT = "Which app is it in?"
    const val NAME = "Name"
    const val NAME_NOTE = "X2F stores this name. Keep it neutral, and never write where the money came from."
    fun addressField(app: String) = "Receive address from ${appPromptName(app)}"
    const val ADDRESS_PLACEHOLDER = "4… or 8…"
    const val ADDRESS_NOTE = "For extra privacy, paste a fresh address from your wallet for each trade."
    const val ADD_ANOTHER = "Add another"
    fun save(count: Int) = if (count > 1) "Save $count wallets" else "Save wallet"
    fun takeOut(label: String) = "Take $label out of this batch"

    /** walletsCopy.ts `KEEP_FOR`. */
    const val KEEP_LEGEND = "Use it for"
    const val KEEP_SAVED = "Future trades"
    const val KEEP_SAVED_NOTE = "It stays here until you remove it."
    const val KEEP_ONE_TIME = "One trade only"
    const val KEEP_ONE_TIME_NOTE =
        "Pick it when you start a trade. Once that trade uses it, it leaves this list. It comes back only if that trade is cancelled while it is still being set up."

    /** Wallets.tsx `ADDRESS_REPEATED`. */
    const val ADDRESS_REPEATED = "That address is already in your list."

    /** walletsCopy.ts `ADD_SWAPPED`. */
    const val ADD_SWAPPED = "X2F answered with a different address from the one you typed, so it is not shown as saved. Check Your wallets before you trade."

    /** Wallets.tsx `WALLETS_CANT_TITLE` (cantDoCodes.ts `CANT_DO_TITLE.wallets`). */
    const val CANT_TITLE = CantDoTitle.WALLETS

    /** Wallets.tsx `save`: the batch shares one clock, so one line covers it. */
    fun waits(count: Int, whenIso: String): String =
        if (count == 1) "Your new wallet can be paid from ${formatDateTimeUtc(whenIso)}."
        else "Your $count new wallets can be paid from ${formatDateTimeUtc(whenIso)}: one wait for all of them."

    /** Wallets.tsx's `?add=1` arrival when every open wallet is still waiting. */
    fun arrivedWaiting(count: Int, whenIso: String): String =
        "Your ${if (count == 1) "wallet" else "wallets"} can be paid from ${formatDateTimeUtc(whenIso)}."

    /**
     * This app's own words: the API held the add for review (202, a staged change). The web takes any answer
     * as the wallets; this says what happened, and nothing is shown as saved.
     */
    const val STAGED = "X2F is holding these wallets for review, so they are not in your list yet."

    /**
     * This app's own words: X2F saved the wallets, but this device could not keep its own record of them
     * (WalletRecordStore threw), so a later swap of them could not be caught. Fails closed and says so.
     */
    const val NOT_RECORDED =
        "X2F saved these wallets, but this phone could not keep its own record of them. Check the address endings before you trade."
}

/** wallets-model.ts `WALLET_APPS`: the apps a person can pick, in the API's order. */
val WALLET_APPS: List<String> = listOf("cake", "edge", "feather", "monerujo", "stack", "monero-gui-cli", "ledger-trezor", "other")

/** wallets-model.ts `APP_LABELS`. */
val APP_LABELS: Map<String, String> = mapOf(
    "cake" to "Cake Wallet",
    "edge" to "Edge",
    "feather" to "Feather",
    "monerujo" to "Monerujo",
    "stack" to "Stack",
    "monero-gui-cli" to "Monero GUI",
    "ledger-trezor" to "Ledger or Trezor",
    "other" to "Other",
)

/** wallets-model.ts `EDGE_TIP`. COPY-UNSIGNED there. */
const val EDGE_TIP =
    "For best privacy, open your Monero wallet's menu in Edge, choose Wallet Settings and pick Full Node. With LWS, Edge's servers can see payments coming in."

/** wallets-model.ts `appPromptName`: "Other" reads as "your wallet". */
fun appPromptName(app: String): String = if (app == "other") "your wallet" else APP_LABELS[app] ?: app

/** wallets-model.ts `ruleLines`: what the Add a wallet popup says for this account. */
fun ruleLines(rule: WalletRuleDto): List<String> {
    if (rule.firstWallet) {
        return listOf(
            "This is your first wallet, so it works at once, however you confirm.",
            "You can add several at once, and they all work at once.",
        )
    }
    val strong = rule.strongMethods
    val first = if (strong.isNotEmpty()) {
        "You use ${methodList(strong)}: confirm with ${if (strong.size == 1) "it" else "one of them"} and your new wallets work at once."
    } else {
        "Saving asks you to confirm it's you."
    }
    return listOf(first, "One confirm covers several wallets.")
}

/** The popup's lines: [ruleLines], or [ruleNote] (null) when the rule could not be read (Wallets.tsx RulePopup). */
fun popupLines(rule: WalletRuleDto?): List<String> = rule?.let(::ruleLines) ?: listOf(ruleNote(null))

/** wallets-model.ts `nextWalletName`. */
fun nextWalletName(count: Int): String = "Wallet ${count + 1}"

/** wallets-model.ts `nameSuggestions`. */
fun nameSuggestions(count: Int): List<String> = listOf(nextWalletName(count), "Savings", "Spending").distinct()

/** confirmAction.ts `MAX_WALLET_BATCH`: the most wallets one add may carry. */
const val MAX_WALLET_BATCH = 10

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

    /** `GET /v1/wallets/rule`. */
    suspend fun rule(): WalletRuleDto

    /** `POST /v1/wallets { wallets, confirmToken? }`. */
    suspend fun addBatch(body: AddWalletsRequest): WalletAddResult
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
        override suspend fun rule() = w.rule()
        override suspend fun addBatch(body: AddWalletsRequest) = w.addBatch(body)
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
    /** `GET /v1/wallets/rule`, or null when it could not be read. */
    val rule: WalletRuleDto? = null,
    /** The "Before you add a wallet" popup is open. */
    val popup: Boolean = false,
    /** The add form is open. */
    val adding: Boolean = false,
    val app: String = "cake",
    val label: String = "",
    val address: String = "",
    /** Owner demo note #6: Future trades (false, the default) or One trade only. */
    val oneTime: Boolean = false,
    /** The wallets added with Add another, waiting for one Save. */
    val batch: List<WalletItemRequest> = emptyList(),
    val saving: Boolean = false,
    val notice: String? = null,
    val cantDo: CantDoSheet? = null,
    val confirm: ConfirmUi? = null,
    /** Sent here by a 409 no-wallet and every new wallet works now: back to the quote. */
    val done: Boolean = false,
) {
    /** The addresses this screen has (the rename's name may not spell their ends). */
    val addresses: List<String> get() = rows.orEmpty().mapNotNull { it.wallet.address }

    /** The Rename sheet's sentence for the typed name, or null. */
    val renameHelp: String? get() = rename?.let { walletNameHelp(it.name, addresses) }

    /** The Rename sheet's Save is enabled. */
    val canSaveRename: Boolean get() = rename?.let { !it.saving && renameReady(it.name, it.wallet.label, addresses) } == true

    val trimmed: String get() = address.trim()

    /** The wallets listed and those in this batch (the next neutral name counts both). */
    val known: Int get() = rows.orEmpty().size + batch.size

    /** How many wallets Save sends. */
    val count: Int get() = batch.size + if (trimmed.isEmpty()) 0 else 1

    /** Owner demo note #219: the typed address is already in the batch or the list. */
    val repeated: Boolean get() = trimmed.isNotEmpty() && (batch.any { it.address == trimmed } || addresses.any { it == trimmed })

    /** Owner demo note #226: the name's sentence, checked against every address listed, in the batch or typed. */
    val nameHelp: String? get() = walletNameHelp(label, addresses + batch.map { it.address } + listOf(trimmed).filter { it.isNotEmpty() })

    /** Save and Add another are off, and the field says why. */
    val blocked: Boolean get() = repeated || nameHelp != null

    val canAddAnother: Boolean get() = trimmed.isNotEmpty() && !blocked && batch.size + 1 < MAX_WALLET_BATCH

    val canSave: Boolean get() = adding && count > 0 && !saving && !blocked

    /** The name field's placeholder and the first suggestion. */
    val nextName: String get() = nextWalletName(known)

    /** Wallets.tsx `current`: the wallet in the form, with the next neutral name when the name is left empty. */
    fun current(): WalletItemRequest = WalletItemRequest(app, label.trim().ifEmpty { nextName }, trimmed, oneTime = if (oneTime) true else null)

    /** Never prints an address, a name or the confirm. */
    override fun toString(): String =
        "WalletsState(rows=${rows?.size}, loadFailed=$loadFailed, error=${error != null}, rename=$rename, popup=$popup, adding=$adding, " +
            "batch=${batch.size}, saving=$saving, notice=${notice != null}, cantDo=${cantDo != null}, confirm=$confirm, done=$done)"
}

/**
 * Your wallets ([WalletsState]). One write at a time (the web's buttons wait on one promise each); a row's
 * Make default reads the list again (the API marks the default), Remove drops the row, Rename sets its name.
 */
class WalletsViewModel(
    private val api: WalletsScreenApi,
    private val records: WalletRecords,
    /** This device's records of the addresses typed here (KeystoreVault, which also pins the payout). */
    private val typed: TypedAddressRecords,
    /** The confirm-it's-you's calls (me, the key and PGP routes, the session proof). */
    private val confirmApi: AddWalletApi,
    scope: CoroutineScope? = null,
    /** Wallets.tsx `?add=1`: sent here by a take refused 409 `no-wallet`. */
    private val addMode: Boolean = false,
) : ViewModel(), WalletConfirmControls {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(WalletsState())
    val state: StateFlow<WalletsState> = _state.asStateFlow()
    private val writes = Mutex()
    private var arrived = !addMode

    /** ConfirmSheet.tsx `useConfirm` ([WalletConfirmFlow]), kept in this screen's state. */
    private val confirmFlow = WalletConfirmFlow(confirmApi, this.scope, { _state.value.confirm }, { f -> _state.update { it.copy(confirm = f(it.confirm)) } })

    init {
        load()
    }

    /** Wallets.tsx `load`: the list and the rule. */
    fun load() {
        scope.launch {
            _state.update { it.copy(loadFailed = false) }
            readList(failed = { _state.update { it.copy(loadFailed = true) } })
            arrive()
        }
        readRule()
    }

    private fun readRule() {
        scope.launch {
            val rule = try {
                api.rule()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            _state.update { it.copy(rule = rule) }
        }
    }

    /**
     * Wallets.tsx's `?add=1` arrival, once, when the list is first read (a list that could not be read counts
     * as empty, as the web's): the rule popup, unless every open wallet is linked but still waiting; then the
     * person only has to wait, so it says until when.
     */
    private fun arrive() {
        if (arrived) return
        arrived = true
        val open = _state.value.rows.orEmpty().map { it.wallet }.filter { it.inUseByTrade == null }
        if (open.isNotEmpty() && open.all { !it.usable }) {
            _state.update { it.copy(notice = WalletsAddCopy.arrivedWaiting(open.size, open.minOf { w -> w.usableFrom })) }
        } else {
            _state.update { it.copy(popup = true) }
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

    // ------------------------------------------------------------------------------ the add form

    /** The footer's Add a wallet: the rule popup first. */
    fun openAdd() = _state.update { it.copy(popup = true) }

    fun closePopup() = _state.update { it.copy(popup = false) }

    /** The popup's Continue: the form. */
    fun continueAdd() = _state.update { it.copy(popup = false, adding = true) }

    fun setApp(app: String) {
        if (app in WALLET_APPS) _state.update { it.copy(app = app) }
    }

    /** The web's field has `maxLength` 40. */
    fun setLabel(v: String) = _state.update { it.copy(label = v.take(WALLET_LABEL_MAX)) }

    fun setAddress(v: String) = _state.update { it.copy(address = v) }

    fun setOneTime(v: Boolean) = _state.update { it.copy(oneTime = v) }

    /** Wallets.tsx `addAnother`: the wallet in the form joins the batch, and the form is cleared. */
    fun addAnother() = _state.update { s ->
        if (!s.canAddAnother) s else s.copy(error = null, batch = s.batch + s.current(), label = "", address = "")
    }

    /** A batch item's close button. */
    fun removeFromBatch(address: String) = _state.update { s -> s.copy(batch = s.batch.filterNot { it.address == address }) }

    /**
     * Wallets.tsx `save`: the batch and the wallet in the form in one `POST /v1/wallets`, under one
     * confirm-it's-you bound to the exact list in order ([withConfirm], [walletsAction]).
     */
    fun save() {
        val s = _state.value
        if (!s.canSave) return
        val drafts = if (s.trimmed.isEmpty()) s.batch else s.batch + s.current()
        write {
            _state.update { it.copy(saving = true, error = null, notice = null) }
            try {
                val action = walletsAction(drafts.map { it.address })
                val result = withConfirm(action, { token -> withSessionProof(confirmApi) { api.addBatch(AddWalletsRequest(drafts, token)) } }, confirmFlow::prove)
                answered(result, drafts)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ConfirmAbort) {
                // Closed or already open: nothing to report.
            } catch (e: Exception) {
                val code = (e as? X2fApiException)?.error?.code
                if (code != null && isCantDoCode(code)) {
                    _state.update { it.copy(cantDo = CantDoSheet(WalletsAddCopy.CANT_TITLE, refusalText(e, ADD_FAILED), code)) }
                } else {
                    _state.update { it.copy(error = addError(e)) }
                }
            } finally {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    private suspend fun answered(result: WalletAddResult, drafts: List<WalletItemRequest>) {
        when (result) {
            is WalletAddResult.Staged -> {
                for (d in drafts) keep { typed.recordStagedAddress(d.address) }
                _state.update { it.cleared().copy(notice = WalletsAddCopy.STAGED) }
            }
            is WalletAddResult.Added -> {
                val saved = result.wallets
                // Review 17 Nov M4: each id the API gave is recorded with the address typed for it, before the
                // answer is checked (web order); KeystoreVault only, which also pins it as the payout.
                var recorded = true
                saved.forEachIndexed { i, w ->
                    val d = drafts.getOrNull(i) ?: return@forEachIndexed
                    if (!keep { typed.recordTypedAddress(w.id, d.address) }) recorded = false
                }
                if (saved.size != drafts.size || saved.withIndex().any { (i, w) -> w.address != drafts[i].address }) {
                    _state.update { it.copy(error = WalletsAddCopy.ADD_SWAPPED) }
                    return
                }
                if (!recorded) {
                    // Fails closed: never a clean add, never back to the quote; the list is read again under the records.
                    _state.update { it.cleared().copy(error = WalletsAddCopy.NOT_RECORDED) }
                    readList(failed = {})
                    readRule()
                    return
                }
                if (addMode && saved.all { it.usable }) {
                    _state.update { it.copy(done = true) }
                    return
                }
                val check = try {
                    records.check()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val waiting = saved.firstOrNull { !it.usable }
                _state.update { st ->
                    st.cleared().copy(
                        rows = st.rows.orEmpty() + walletRowsOf(saved, check),
                        notice = waiting?.let { WalletsAddCopy.waits(saved.size, it.usableFrom) },
                    )
                }
                readRule()
            }
        }
    }

    /** The form after a save: emptied and closed. */
    private fun WalletsState.cleared() = copy(batch = emptyList(), label = "", address = "", adding = false)

    /** Runs a record; false when it threw (never retried silently, and the person is told). */
    private suspend fun keep(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** CantDoThat's close: the reason stays on the screen as a plain line. */
    fun closeCantDo() = _state.update { s -> s.cantDo?.let { s.copy(error = it.body, cantDo = null) } ?: s }

    // ------------------------------------------------------------------------ confirm-it's-you

    override fun cancelConfirm() = confirmFlow.cancel()
    override fun confirmWithKey(method: String) = confirmFlow.confirmWithKey(method)
    override fun startPgp() = confirmFlow.startPgp()
    override fun setPgpCode(v: String) = confirmFlow.setPgpCode(v)
    override fun finishPgp() = confirmFlow.finishPgp()

    override fun onCleared() {
        confirmFlow.close()
        super.onCleared()
    }
}
