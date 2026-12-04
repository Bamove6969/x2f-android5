package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.LienPreviewDto
import com.x2f.demo.core.network.MethodListsDto
import com.x2f.demo.core.network.OfferCardDto
import com.x2f.demo.core.network.PriceDto
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.security.WalletRecords
import com.x2f.demo.core.security.WalletRecordsUnreadable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.math.BigInteger

/*
 * The live quote (apps/web/src/screens/quote/Quote.tsx `QuoteScreen`): the offer from its own list, the
 * method, the market price (asked again every [PRICE_REFRESH_MS] and after a moved-price refusal), the
 * site's emergency stop and minimum trade size, the wallets, and the lien / owed-fee preview for the amount
 * and wallet shown. The take itself is LiveTradeStartViewModel's: this hands it a [TakeQuote].
 */

/** What the quote reads (a fake in tests; [asLiveQuoteApi] in production). */
interface LiveQuoteApi {
    suspend fun offers(adSide: String, methodId: String, currency: String): List<OfferCardDto>
    suspend fun methods(adSide: String, currency: String): MethodListsDto
    suspend fun price(currency: String): PriceDto
    suspend fun site(): JsonElement
    suspend fun wallets(): List<WalletDto>
    suspend fun preview(offerId: String, amountAtomic: String, walletId: String): LienPreviewDto

    /** `POST /v1/account/blocks` (blockApi.ts `blockTrader`). */
    suspend fun block(tradeTag: String)

    /** `PUT /v1/account/blocks/:tradeTag/note` (blockApi.ts `setBlockNote`). */
    suspend fun blockNote(tradeTag: String, text: String)
}

fun X2fApiEndpoints.asLiveQuoteApi(): LiveQuoteApi {
    val api = this
    return object : LiveQuoteApi {
        override suspend fun offers(adSide: String, methodId: String, currency: String) = api.offers.list(adSide, methodId, currency, sort = "best")
        override suspend fun methods(adSide: String, currency: String) = api.market.methods(adSide, currency, "az")
        override suspend fun price(currency: String) = api.market.price(currency)
        override suspend fun site() = api.market.site()
        override suspend fun wallets() = api.wallets.list()
        override suspend fun preview(offerId: String, amountAtomic: String, walletId: String) = api.liens.preview(offerId, amountAtomic, walletId)
        override suspend fun block(tradeTag: String) = api.blocks.block(tradeTag)
        override suspend fun blockNote(tradeTag: String, text: String) {
            api.blocks.setNote(tradeTag, text)
        }
    }
}

/** How often the market price is asked again (Quote.tsx PRICE_REFRESH_MS). */
const val PRICE_REFRESH_MS = 60_000L

/** How often the site state is read again (web api/site.ts SITE_POLL_MS: the shell's re-read). */
const val SITE_REFRESH_MS = 60_000L

/**
 * What the person had typed and picked on a quote, kept across an Activity recreation and process death
 * (rememberSaveable): the web's quote URL (`amount`, `unit`, `wallet`, `resume`). [resume] is the pending
 * take's nonce (PendingTake.kt), kept until the quote has read it once; [blockedPoster] is quoteKept.ts's.
 * No address is ever in it.
 */
data class QuoteDraft(
    val offerId: String,
    val text: String,
    val unit: String,
    val picked: String?,
    val resume: String? = null,
    val blockedPoster: Boolean = false,
    /** quoteKept.ts `back`: "You're back" stays across a recreation. */
    val back: Boolean = false,
)

/** [QuoteDraft] as the Bundle keeps it (MainActivity's saver): strings only, no address. */
fun quoteDraftFields(d: QuoteDraft): List<String> =
    listOf(d.offerId, d.text, d.unit, d.picked.orEmpty(), d.resume.orEmpty(), if (d.blockedPoster) "1" else "", if (d.back) "1" else "")

/** The draft back from [quoteDraftFields] (an older, shorter list reads its missing fields as unset). */
fun quoteDraftOf(f: List<String>): QuoteDraft =
    QuoteDraft(f[0], f[1], f[2], f[3].ifEmpty { null }, f.getOrNull(4)?.ifEmpty { null }, f.getOrNull(5) == "1", f.getOrNull(6) == "1")

/** Quote.tsx `tapped`: the rate and the fiat total the Trade tap was at. */
data class Tapped(val centsPerXmr: BigInteger, val fiatCents: BigInteger)

/** One read (Quote.tsx `Load`). */
sealed interface QuoteLoad<out T> {
    data object Loading : QuoteLoad<Nothing>
    data class Ready<T>(val value: T) : QuoteLoad<T>
    data object Failed : QuoteLoad<Nothing>
}

/** The preview read for [key] (Quote.tsx `lienRead`): null figures when it could not be read (Trade waits). */
data class PreviewRead(val key: String, val preview: TakePreview?)

data class LiveQuoteState(
    /** Ready(null): the offer is no longer listed. */
    val offer: QuoteLoad<QuoteOffer?> = QuoteLoad.Loading,
    val method: QuoteLoad<QuoteMethod> = QuoteLoad.Loading,
    /** Ready(null): no price now (the feed is down, or the read failed: the last answer is kept while the next is on its way). */
    val market: QuoteLoad<MarketNow?> = QuoteLoad.Loading,
    val site: QuoteSite = QuoteSite(tradingPaused = false, minTradeAtomic = null),
    /** The wallets the quote may offer: the API's list without any that is a swap of an address typed here. */
    val wallets: QuoteLoad<List<PickWallet>> = QuoteLoad.Loading,
    /** A listed wallet was dropped as a swap (Quote.tsx `addressSwapped`: [ADDRESS_SWAPPED] is shown). */
    val addressSwapped: Boolean = false,
    /**
     * The wallets failed because this device's records can never be read again (WalletRecordsUnreadable):
     * [WALLET_RECORDS_UNREADABLE] and the reset are shown instead of "Try again in a moment".
     */
    val walletRecordsUnreadable: Boolean = false,
    /** A confirmed reset could not be done ([WALLET_RECORDS_RESET_FAILED]). */
    val walletRecordsResetFailed: Boolean = false,
    val text: String = "",
    val unit: String,
    val picked: String? = null,
    val giftTicked: Set<String> = emptySet(),
    val preview: PreviewRead? = null,
    val previewNonce: Int = 0,
    /** The last take's error (useTake.tsx `state.error`), shown on the quote when it comes back, or null. */
    val error: TakeError? = null,
    /** The [TakeError.n] whose popup was closed (quoteKept.ts `closedError`). */
    val closedError: Int? = null,
    /** The rate and total the person last tapped Trade at (quoteKept.ts `tapped`). */
    val tapped: Tapped? = null,
    /** The rate-first sheet's content while it is open (RateFirstSheet's RateFirst), else null. */
    val rateFirst: RateFirstFlow? = null,
    /** The rate-first sheet emptied after a rating at the quote tapped: the screen takes again ([consumeRetake]). */
    val retake: Boolean = false,
    /** Back from log in or Add a wallet with a matching pending take (quoteKept.ts `back`): "You're back". */
    val back: Boolean = false,
    /** The pending take's nonce while it is unread, or the one just recorded when sending the person away. */
    val resume: String? = null,
    /** The person blocked the poster here (quoteKept.ts `blockedPoster`): Trade stays off. */
    val blockedPoster: Boolean = false,
    val block: BlockUi = BlockUi.Idle,
)

/** Everything the screen shows, worked out from [LiveQuoteState] (pure: Quote.tsx's render). */
data class LiveQuoteView(
    val copy: QuoteCopy,
    val offer: QuoteOffer?,
    val methodName: String,
    val giftCard: Boolean,
    val giftRole: String,
    val exponent: Int,
    val quote: Quote?,
    val ok: Quote.Ok?,
    val usable: List<PickWallet>,
    val waiting: Int,
    val pickedWallet: PickWallet?,
    val noWallet: Boolean,
    val addressSwapped: Boolean,
    val previewKey: String?,
    /** The read preview for the key shown, or null (not read yet, or failed: [previewFailed]). */
    val preview: TakePreview?,
    val previewFailed: Boolean,
    val gate: TradeGate,
    val canTrade: Boolean,
    val takeQuote: TakeQuote?,
    /** Quote.tsx: "You're back. Check the total, then tap Trade." while back and no refusal is shown. */
    val backLine: Boolean,
    /** The last take's refusal as words (takeErrors.ts `takeRefusal`), or null. */
    val refusal: String?,
    /** The refusal code when a rule refused the take (takeErrors.ts `takeCantDo`), or null. */
    val cantDo: String?,
    /** Its popup (or the rate-first sheet) is open: not closed since that error came. */
    val cantDoOpen: Boolean,
    /** The refusal shown inline in the footer (Quote.tsx: while its popup is not open). */
    val inlineRefusal: String?,
    /** The rate-first sheet is open (a `review-pending` refusal). */
    val rateFirstOpen: Boolean,
    /** The CantDoThat popup for any other rule refusal, while open. */
    val cantDoSheet: CantDoSheet?,
)

fun liveQuoteViewOf(s: LiveQuoteState, adSide: String, methodId: String, signedIn: Boolean): LiveQuoteView {
    val copy = quoteCopyOf(adSide)
    val offer = (s.offer as? QuoteLoad.Ready)?.value
    val method = (s.method as? QuoteLoad.Ready)?.value
    val market = (s.market as? QuoteLoad.Ready)?.value
    val giftCard = method?.giftCard == true
    val giftRole = GiftCardTerms.roleOf(if (adSide == "sell") "buyer" else "seller")
    val exponent = if (offer != null) quoteExponent(offer, market) else 2
    val q = if (offer != null && s.market is QuoteLoad.Ready) quote(offer, market, s.text, s.unit, s.site.minTradeAtomic) else null
    val ok = q as? Quote.Ok
    val listed = (s.wallets as? QuoteLoad.Ready)?.value.orEmpty()
    val usable = listed.filter { it.usable }
    val picked = pickedWalletOf(usable, s.picked)
    val key = if (signedIn && ok != null && picked != null && offer != null) "$adSide|${offer.id}|${ok.amountAtomic}|${picked.id}|${s.previewNonce}" else null
    val read = s.preview?.takeIf { key != null && it.key == key }
    val lienAccepted: BigInteger? = if (key == null) BigInteger.ZERO else read?.preview?.lien
    val feeAccepted: BigInteger? = if (key == null) BigInteger.ZERO else read?.preview?.feeOwed
    val refusal = s.error?.let { takeRefusalOf(it, offer) }
    val cantDo = takeCantDo(s.error)
    val cantDoOpen = cantDo != null && s.closedError != s.error?.n
    val gate = TradeGate(
        tradingPaused = s.site.tradingPaused,
        ok = ok,
        giftCard = giftCard,
        giftTermsOk = GiftCardTerms.complete(giftRole, s.giftTicked),
        signedIn = signedIn,
        pickedWallet = picked,
        lienAccepted = lienAccepted,
        feeOwedAccepted = feeAccepted,
        blockedPoster = s.blockedPoster,
    )
    return LiveQuoteView(
        copy = copy,
        offer = offer,
        methodName = method?.name ?: methodId,
        giftCard = giftCard,
        giftRole = giftRole,
        exponent = exponent,
        quote = q,
        ok = ok,
        usable = usable,
        waiting = listed.size - usable.size,
        pickedWallet = picked,
        noWallet = signedIn && s.wallets is QuoteLoad.Ready && usable.isEmpty(),
        addressSwapped = s.addressSwapped,
        previewKey = key,
        preview = read?.preview,
        previewFailed = read != null && read.preview == null,
        gate = gate,
        canTrade = canTrade(gate),
        takeQuote = offer?.let { takeQuoteOf(it, gate) },
        backLine = s.back && s.error == null,
        refusal = refusal,
        cantDo = cantDo,
        cantDoOpen = cantDoOpen,
        inlineRefusal = refusal?.takeIf { !cantDoOpen },
        rateFirstOpen = cantDoOpen && cantDo == REVIEW_PENDING_CODE,
        cantDoSheet = if (cantDoOpen && cantDo != REVIEW_PENDING_CODE && cantDo != null && refusal != null) {
            CantDoSheet(TAKE_CANT_TITLE, refusal, cantDo, banNotice = true)
        } else {
            null
        },
    )
}

/** YOU'RE BACK (Quote.tsx). */
const val QUOTE_BACK_LINE = "You're back. Check the total, then tap Trade."

/**
 * Quote.tsx's resume effect: a pending nonce is read only once the person is signed in, the wallets are
 * read (and checked against this device's records: a swapped or look-alike one is already dropped) and the
 * quote stands (the offer and the price are read).
 */
fun resumeReady(hasNonce: Boolean, signedIn: Boolean, s: LiveQuoteState, v: LiveQuoteView): Boolean =
    hasNonce && signedIn && s.wallets is QuoteLoad.Ready && v.quote != null

/** The wallet a matched resume picks: the one usable (listed, checked) wallet when there is exactly one. */
fun resumePick(v: LiveQuoteView): String? = v.usable.singleOrNull()?.id

/**
 * The quote for one offer ([offerId] on [adSide] ads, taken with [methodId] in [currency]). [signedIn] is
 * the trader session as the app knows it; signed out, nothing session-only is read (wallets, preview).
 * [records] are the addresses typed on this device (WalletRecordStore): a listed wallet that is a swap of
 * one is never offered. [draft] is what was typed and picked before an Activity recreation (this offer's only).
 * The VM owns [scope]: [close] cancels it, and with it every read and loop.
 */
class LiveQuoteViewModel(
    private val api: LiveQuoteApi,
    val adSide: String,
    val methodId: String,
    val currency: String,
    val offerId: String,
    private val signedIn: Boolean,
    private val records: WalletRecords,
    scope: CoroutineScope? = null,
    private val refreshMs: Long = PRICE_REFRESH_MS,
    private val siteRefreshMs: Long = SITE_REFRESH_MS,
    draft: QuoteDraft? = null,
    private val pendingTakes: PendingTakes = NoPendingTakes,
    private val now: () -> Long = System::currentTimeMillis,
    private val reviews: ReviewApi = NoReviews,
) : ViewModel() {

    private val scope: CoroutineScope = scope ?: viewModelScope

    private val _state = MutableStateFlow(
        LiveQuoteState(unit = quoteCopyOf(adSide).defaultUnit).let { s ->
            val d = draft?.takeIf { it.offerId == offerId } ?: return@let s
            s.copy(
                text = d.text,
                unit = d.unit.takeIf { it == UNIT_FIAT || it == UNIT_XMR } ?: s.unit,
                picked = d.picked,
                resume = d.resume,
                blockedPoster = d.blockedPoster,
                back = d.back,
            )
        },
    )
    val state: StateFlow<LiveQuoteState> = _state.asStateFlow()

    /** What to keep across a recreation now. */
    fun draft(s: LiveQuoteState = _state.value): QuoteDraft = QuoteDraft(offerId, s.text, s.unit, s.picked, s.resume, s.blockedPoster, s.back)

    private var previewJob: Job? = null

    /** The nonce this quote was opened with (its draft's), read at most once ([tryResume]). */
    private val resumeNonce: String? = _state.value.resume

    /** The resume was read (or this quote sent the person away): never read again. */
    private var resumed = false

    init {
        this.scope.launch {
            _state.update { it.copy(offer = read { findOffer() }) }
            tryResume()
        }
        this.scope.launch { _state.update { it.copy(method = read { quoteMethodOf(api.methods(adSide, currency), methodId) }) } }
        this.scope.launch {
            // Read at start and every SITE_REFRESH_MS (the web shell's re-read). Until an answer: nothing is
            // paused and no minimum is known (web SITE_OFF; the take checks both). A failed read keeps the last.
            while (true) {
                try {
                    val site = quoteSiteOf(api.site())
                    _state.update { it.copy(site = site) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                delay(siteRefreshMs)
            }
        }
        if (signedIn) this.scope.launch { loadWallets() }
        this.scope.launch {
            while (true) {
                refreshMarketOnce()
                delay(refreshMs)
            }
        }
    }

    /** The view for the state now. */
    fun view(s: LiveQuoteState = _state.value): LiveQuoteView = liveQuoteViewOf(s, adSide, methodId, signedIn)

    private suspend fun findOffer(): QuoteOffer? =
        api.offers(adSide, methodId, currency).firstOrNull { it.id == offerId }?.let { quoteOfferOf(it, adSide, currency, methodId) }

    private suspend fun <T> read(block: suspend () -> T): QuoteLoad<T> = try {
        QuoteLoad.Ready(block())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        QuoteLoad.Failed
    }

    private suspend fun loadWallets() {
        var unreadable = false
        val checked = read {
            val listed = pickWalletsOf(api.wallets())
            // One read of the device's records for the whole list, off Main (WalletRecordStore).
            val check = try {
                records.check()
            } catch (e: WalletRecordsUnreadable) {
                unreadable = true
                throw e
            }
            checkedWalletsOf(listed, check)
        }
        _state.update {
            when (checked) {
                is QuoteLoad.Ready -> it.copy(
                    wallets = QuoteLoad.Ready(checked.value.listed),
                    addressSwapped = checked.value.addressSwapped,
                    walletRecordsUnreadable = false,
                    walletRecordsResetFailed = false,
                )
                else -> it.copy(wallets = QuoteLoad.Failed, addressSwapped = false, walletRecordsUnreadable = unreadable)
            }
        }
        previewIfNeeded()
        tryResume()
    }

    /**
     * The person confirmed "Reset this device's wallet records" ([WALLET_RECORDS_RESET_CONFIRM]): only while
     * the records are unreadable. The store resets only an unreadable entry; the wallets are read again.
     */
    fun resetWalletRecords() {
        if (!signedIn || !_state.value.walletRecordsUnreadable) return
        scope.launch {
            val done = try {
                records.resetUnreadable()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            _state.update { it.copy(walletRecordsResetFailed = !done, wallets = if (done) QuoteLoad.Loading else it.wallets) }
            if (done) loadWallets()
        }
    }

    private suspend fun refreshMarketOnce() {
        val m: MarketNow? = try {
            marketOf(api.price(currency), currency)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 503 price-unavailable, or any failure: no price (the quote reads "Price unavailable right now").
            null
        }
        _state.update { it.copy(market = QuoteLoad.Ready(m)) }
        previewIfNeeded()
        tryResume()
    }

    /**
     * Back from log in or Add a wallet with this quote's nonce (Quote.tsx's resume effect): read once, when
     * [resumeReady]; the nonce leaves the draft at once, and the marker is cleared whether or not it matches
     * (PendingTakes.claim). A match only re-shows the quote ("You're back") and picks the one usable wallet:
     * nothing is ever taken without a fresh tap.
     */
    private fun tryResume() {
        if (resumed) return
        val nonce = resumeNonce ?: return
        val s = _state.value
        if (!resumeReady(true, signedIn, s, view(s))) return
        resumed = true
        val pending = PendingTake(offerId, s.unit, s.text)
        _state.update { it.copy(resume = null) }
        scope.launch {
            val matched = try {
                pendingTakes.claim(pending, nonce, now())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!matched) return@launch
            _state.update { st -> st.copy(back = true, picked = resumePick(view(st)) ?: st.picked) }
            previewIfNeeded()
        }
    }

    /**
     * Trade signed out, a 401 from the take, or Add a wallet with no usable wallet (Quote.tsx `resumeHref`):
     * records the pending take for this offer and amount, and hands [onSent] the draft carrying its nonce
     * (null nonce when it could not be stored: the quote then comes back filled in, waiting for a tap). This
     * quote never reads the nonce it recorded itself. [writer]: where the write and [onSent] run (default: this quote's scope).
     */
    fun sendAway(writer: CoroutineScope? = null, onSent: (QuoteDraft) -> Unit) {
        resumed = true
        val s = _state.value
        val pending = PendingTake(offerId, s.unit, s.text)
        // Review of #45 (L): the write and the hand-off run in [writer] (the app's scope) when given, so the tap
        // still sends the person on if this quote is closed or made again meanwhile.
        (writer ?: scope).launch {
            val n = try {
                pendingTakes.remember(pending, now())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            _state.update { it.copy(resume = n) }
            onSent(draft())
        }
    }

    /** "Block <name>": asks first (BlockAction.tsx). */
    fun askBlock() {
        _state.update { if (it.block is BlockUi.Busy || it.block is BlockUi.Done) it else it.copy(block = BlockUi.Asking) }
    }

    /** Cancel on the question; never while the block is in flight (review I1). */
    fun cancelBlock() {
        _state.update { if (it.block is BlockUi.Busy) it else it.copy(block = BlockUi.Idle) }
    }

    /**
     * Blocks the poster, then saves [note] when it is not blank. Once the block lands Trade stays off for
     * this offer (blockedPoster), even if only the note failed.
     */
    fun block(note: String) {
        val tag = view().offer?.posterTag ?: return
        val s = _state.value
        if (!signedIn || s.block !is BlockUi.Asking) return
        _state.update { it.copy(block = BlockUi.Busy) }
        scope.launch {
            val next = try {
                api.block(tag)
                var noteFailed = false
                if (note.isNotBlank()) {
                    noteFailed = try {
                        api.blockNote(tag, note.take(BLOCK_NOTE_MAX))
                        false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        true
                    }
                }
                BlockUi.Done(noteFailed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (blockRefused(e)) BlockUi.Refused else BlockUi.Failed
            }
            _state.update { it.copy(block = next, blockedPoster = it.blockedPoster || next is BlockUi.Done) }
        }
    }

    /** Asks the price again now (Quote.tsx `refreshMarket`). */
    fun refreshMarket() {
        scope.launch { refreshMarketOnce() }
    }

    /** What was typed. */
    fun setText(text: String) {
        // Quote.tsx `setText`: the last refusal stays shown until the next take, and a rate-first sheet still
        // open stays open (its rating re-checks the quote against the tap, [rateFirstCleared]).
        _state.update { it.copy(text = text) }
        previewIfNeeded()
    }

    /** Enter XMR / Enter <currency>: the exact amount travels across the switch (Quote.tsx `switchUnit`). */
    fun switchUnit() {
        val v = view()
        val ok = v.ok
        val to = if (_state.value.unit == UNIT_FIAT) UNIT_XMR else UNIT_FIAT
        val next = if (ok == null) "" else if (to == UNIT_XMR) xmrText(ok.amountAtomic) else amountText(ok.fiatCents, UNIT_FIAT, ok.rate, v.exponent)
        _state.update { it.copy(text = next, unit = to) }
        previewIfNeeded()
    }

    /** Max: the offer's largest trade in the unit shown. */
    fun max() {
        val v = view()
        val offer = v.offer ?: return
        val rate = v.quote?.let(::rateOf) ?: return
        setText(maxText(offer, _state.value.unit, rate, v.exponent))
    }

    fun pickWallet(id: String) {
        _state.update { it.copy(picked = id) }
        previewIfNeeded()
    }

    fun setGiftTicked(key: String, ticked: Boolean) {
        _state.update { it.copy(giftTicked = if (ticked) it.giftTicked + key else it.giftTicked - key) }
    }

    /**
     * Trade (Quote.tsx `startTake`): records the rate and total tapped at, and hands back the take for the
     * quote shown now (null signed out: log in first).
     */
    fun tapTrade(): TakeQuote? {
        val v = view()
        v.ok?.let { ok -> _state.update { it.copy(tapped = Tapped(ok.rate, ok.fiatCents)) } }
        // useTake.tsx `take`: a take that goes clears the last refusal (its own answer may bring a new one).
        if (v.takeQuote != null && _state.value.error != null) setError(null)
        return v.takeQuote
    }

    /** The quote shows exactly the rate and total the Trade tap was at (Quote.tsx onRateFirstCleared `same`). */
    private fun atTapped(v: LiveQuoteView): Boolean {
        val ok = v.ok ?: return false
        val tapped = _state.value.tapped ?: return false
        return ok.rate == tapped.centsPerXmr && ok.fiatCents == tapped.fiatCents
    }

    private var errorSerial = 0

    /**
     * The take came back refused (LiveTradeStartViewModel, useTake.tsx's error branch): [errorCode] and the
     * fields its words read ([extra], cut to [TAKE_REFUSAL_FIELDS]). A rule refusal opens CantDoThat (or, for
     * `review-pending`, the rate-first sheet); a moved price, lien or owed fee reads them again before a fresh
     * tap (Quote.tsx `onTakeRefused`).
     */
    fun takeRefused(errorCode: String, extra: JsonObject = JsonObject(emptyMap())) {
        val e = TakeError(++errorSerial, errorCode, takeRefusalExtra(extra))
        setError(e)
        if (errorCode in REQUOTE_CODES) requote()
    }

    /** A new error on the quote: the rate-first sheet opens for `review-pending` (a fresh one each time). */
    private fun setError(e: TakeError?) {
        _state.value.rateFirst?.close()
        val sheet = if (takeCantDo(e) == REVIEW_PENDING_CODE) RateFirstFlow(reviews, scope, ::rateFirstCleared) else null
        _state.update { it.copy(error = e, rateFirst = sheet, retake = false) }
        sheet?.start()
    }

    /** OK on CantDoThat, or the rate-first sheet closed: the refusal stays as the inline line. */
    fun closeCantDo() {
        val s = _state.value
        s.rateFirst?.close()
        _state.update { it.copy(closedError = it.error?.n, rateFirst = null) }
    }

    /**
     * The rate-first sheet emptied (Quote.tsx `onRateFirstCleared`). The take goes again by itself only after a
     * rating, only while the quote shows exactly the rate and total the Trade tap was at (lead, 18 Nov, M1), and
     * only when Trade itself would be on; a moved quote shows the moved-price line and takes nothing. A gate
     * cleared by Skip review alone takes nothing either; its stale rate-first line goes.
     */
    fun rateFirstCleared(how: RateFirstCleared) {
        closeCantDo()
        when (how) {
            RateFirstCleared.Empty -> return
            RateFirstCleared.Skipped -> {
                setError(null)
                return
            }
            RateFirstCleared.Rated -> Unit
        }
        val v = view()
        if (!atTapped(v)) {
            setError(TakeError(++errorSerial, null, moved = true))
            return
        }
        if (!v.canTrade) {
            setError(null)
            return
        }
        setError(null)
        _state.update { it.copy(retake = true) }
    }

    /**
     * The screen takes the retake once: the take at the quote now, or null. The web takes in the same call as
     * the check ([rateFirstCleared]); here the screen takes a frame later, and [tapTrade] would record the tap at
     * whatever the quote shows then. So the quote is checked against the tap again (post-merge review of #50): a
     * quote moved in between shows the moved-price line and takes nothing.
     */
    fun consumeRetake(): TakeQuote? {
        if (!_state.value.retake) return null
        _state.update { it.copy(retake = false) }
        if (!atTapped(view())) {
            setError(TakeError(++errorSerial, null, moved = true))
            return null
        }
        return tapTrade()
    }

    /** OK on the block's CantDoThat: back to "Block <name>". */
    fun closeBlockRefused() {
        _state.update { if (it.block == BlockUi.Refused) it.copy(block = BlockUi.Idle) else it }
    }

    /** Reads the price and the preview again (Quote.tsx `onTakeRefused`: refreshMarket + lienNonce). */
    fun requote() {
        _state.update { it.copy(previewNonce = it.previewNonce + 1) }
        refreshMarket()
        previewIfNeeded()
    }

    private fun previewIfNeeded() {
        val v = view()
        val key = v.previewKey ?: return
        val s = _state.value
        if (s.preview?.key == key) return
        val ok = v.ok ?: return
        val wallet = v.pickedWallet ?: return
        val offer = v.offer ?: return
        previewJob?.cancel()
        previewJob = scope.launch {
            val p = try {
                takePreviewOf(adSide, api.preview(offer.id, ok.amountAtomic.toString(), wallet.id))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            _state.update { if (view(it).previewKey == key) it.copy(preview = PreviewRead(key, p)) else it }
        }
    }

    /** Stops everything this quote runs (the price and site loops, every read): its scope is cancelled. */
    fun close() {
        scope.cancel()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    companion object {
        /** Refusals after which the quote reads the price and the preview again (useTake.tsx). */
        val REQUOTE_CODES = setOf("price-changed", "lien-recovery-changed", "fee-owed-changed")
    }
}
