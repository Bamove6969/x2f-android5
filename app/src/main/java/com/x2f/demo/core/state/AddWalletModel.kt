package com.x2f.demo.core.state

import com.x2f.demo.core.network.WalletRuleDto
import com.x2f.demo.core.network.X2fApiException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import java.text.Normalizer
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * The live Add a new address (web apps/web/src/screens/quote/NewAddressSheet.tsx, owner demo note #6),
 * its confirm-it's-you (screens/auth/ConfirmSheet.tsx, packages/auth-client/src/confirm.ts `withConfirm`,
 * packages/accounts/src/confirmAction.ts) and the wallet-name rule (packages/accounts/src/walletLabel.ts,
 * screens/walletsCopy.ts). Pure: the view model ([AddWalletViewModel]) and the screen use these.
 *
 * The address itself is checked as the web checks it: the sheet sends any non-empty trimmed text, and
 * the API's validator (apps/api/src/wallets/address.ts) decides the network, the keys, the checksum and
 * whether it is an integrated address; its refusals have their own sentences ([addError]). [isAddressShape]
 * is the setup step's shape test (setup/Wallet.tsx `ADDRESS_RE`), kept for parity.
 */

// ------------------------------------------------------------------------------------------------ copy

/** addressCopy.ts `NEW_ADDRESS` (COPY-UNSIGNED there too). */
object NewAddressCopy {
    const val OPEN = "Add a new address"
    const val TITLE = "Add a new address"
    const val NAME = "Name"
    const val NAME_HINT = "A name you will remember it by, like Savings. X2F stores this name, so keep it neutral."
    const val ADDRESS = "Monero address"
    const val KEEP_LEGEND = "Use it for"
    const val ONE_TIME = "This trade only"
    const val ONE_TIME_NOTE =
        "It is not listed again once this trade uses it. It comes back only if the trade is cancelled while it is still being set up."
    const val SAVED = "Future trades too"
    const val SAVED_NOTE = "It stays in Your wallets."
    const val SAVE = "Save address"
    fun waits(whenText: String) = "Saved. This address starts working from $whenText, so pick a saved address for this trade."
    const val MISMATCH =
        "X2F answered with a different address from the one you typed, so it was not picked for this trade. Check Your wallets in Settings before you trade."
}

/** addressCopy.ts `DEFAULT_NEW_NAME`: the name a new address gets when the person leaves it empty. */
const val DEFAULT_NEW_NAME = "Trade address"

/** addressCopy.ts `addressRuleText`: the line under the picker's question. */
fun addressRuleText(canAddHere: Boolean): String =
    if (canAddHere) {
        "Pick a saved address, or add a new one right here for the trade you are starting. A new address can be for this trade only or saved for future trades."
    } else {
        "Pick a saved address. New addresses are added in Settings, under Your wallets."
    }

/**
 * This app's own words (the web has no such state): the API saved the address, but this device could
 * not keep its own record of it (WalletRecordStore threw), so it is not picked: the quote could not
 * catch a later swap of it. Fails closed, and says so.
 */
const val ADD_NOT_RECORDED =
    "X2F saved this address, but this phone could not keep its own record of it, so it was not picked for this trade. Check the address ending before you pick it."

/**
 * This app's own words: the API held the add for review (202, a staged change) instead of saving it.
 * The web takes any answer as a wallet and shows its mismatch line here; this says what happened.
 */
const val ADD_STAGED = "X2F is holding this address for review, so it was not picked for this trade. Pick a saved address for now."

/** ui/dates.ts `formatDateTime`: "6 Nov 2026, 15:00 UTC" (always UTC); the text as sent when it is not a date. */
fun formatDateTimeUtc(iso: String): String = runCatching {
    OffsetDateTime.parse(iso).withOffsetSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'", Locale.ENGLISH))
}.getOrDefault(iso)

// -------------------------------------------------------------------------------- address and action

/** setup/Wallet.tsx `ADDRESS_RE`: 95 base58 characters (standard or subaddress) or 106 (integrated). */
private val ADDRESS_RE = Regex("^(?:[1-9A-HJ-NP-Za-km-z]{95}|[1-9A-HJ-NP-Za-km-z]{106})$")

/** Whether [address] (trimmed) has a Monero address's shape; the network and checksum are the API's to check. */
fun isAddressShape(address: String): Boolean = ADDRESS_RE.matches(address.trim())

/** setup/Wallet.tsx `ADDRESS_SHAPE`. */
const val ADDRESS_SHAPE = "That doesn't look like a Monero address. Copy the whole receive address from your wallet."

/** confirmAction.ts `addressEnd`: the last 6 characters of the trimmed address. */
fun confirmAddressEnd(address: String): String = address.trim().takeLast(6)

private fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** A confirm-it's-you action (confirmAction.ts `ConfirmAction`): what the confirm routes take and [withConfirm] checks. */
interface ConfirmAction {
    val kind: String

    /** The action as the confirm routes take it (`{ kind, ... }`). */
    fun json(): JsonObject
}

/** A confirm-it's-you action for a new payout wallet (confirmAction.ts `ConfirmAction`, the wallet kinds). */
sealed interface WalletConfirmAction : ConfirmAction {

    /** `add-wallet`: the hash and the last 6 characters of the trimmed address (`walletAction`). */
    data class AddWallet(val addressHash: String, val addressEnd: String) : WalletConfirmAction {
        override val kind = "add-wallet"
        override fun json() = JsonObject(mapOf("kind" to JsonPrimitive(kind), "addressHash" to JsonPrimitive(addressHash), "addressEnd" to JsonPrimitive(addressEnd)))
    }

    /** `add-wallets`: the exact list in order and their ends (`walletsAction`). */
    data class AddWallets(val addressesHash: String, val addressEnds: String) : WalletConfirmAction {
        override val kind = "add-wallets"
        override fun json() = JsonObject(mapOf("kind" to JsonPrimitive(kind), "addressesHash" to JsonPrimitive(addressesHash), "addressEnds" to JsonPrimitive(addressEnds)))
    }
}

/** confirm.ts `walletAction`. */
fun walletAction(address: String): WalletConfirmAction.AddWallet =
    WalletConfirmAction.AddWallet(sha256Hex(address.trim()), confirmAddressEnd(address))

/** confirm.ts `walletsAction`. */
fun walletsAction(addresses: List<String>): WalletConfirmAction.AddWallets =
    WalletConfirmAction.AddWallets(sha256Hex(addresses.joinToString("\n") { it.trim() }), addresses.joinToString(",") { confirmAddressEnd(it) })

/** confirmAction.ts `describeAction`, the wallet kinds. */
fun describeAction(a: WalletConfirmAction): String = when (a) {
    is WalletConfirmAction.AddWallet -> "add payout wallet ending …${a.addressEnd}"
    is WalletConfirmAction.AddWallets -> {
        val ends = a.addressEnds.split(",")
        "add ${ends.size} payout wallets ending ${ends.joinToString(", ") { "…$it" }}"
    }
}

// ------------------------------------------------------------------------------------- the wallet rule

private val STRONG_WORDS = mapOf("pgp" to "PGP key", "passkey" to "passkey", "security-key" to "security key")
private val METHOD_NAMES = mapOf("pgp" to "a PGP key", "passkey" to "a passkey", "security-key" to "a security key")

private fun orList(xs: List<String>): String = if (xs.size <= 1) xs.firstOrNull().orEmpty() else "${xs.dropLast(1).joinToString(", ")} or ${xs.last()}"

/** wallets-model.ts `methodList`. */
private fun methodList(methods: List<String>): String {
    val names = methods.map { METHOD_NAMES[it] ?: it }
    return if (names.size <= 1) names.joinToString("") else "${names.dropLast(1).joinToString(", ")} and ${names.last()}"
}

/** ConfirmSheet.tsx `walletWaitNote`: what adding wallet(s) will do for this account. */
fun walletWaitNote(rule: WalletRuleDto, batch: Boolean): String {
    val it = if (batch) "these wallets" else "this wallet"
    if (rule.firstWallet) return "This is your first payout wallet, so it works at once however you confirm."
    val works = "$it ${if (batch) "work" else "works"} at once"
    if (rule.strongMethods.isNotEmpty()) return "Confirm with your ${orList(rule.strongMethods.map { m -> STRONG_WORDS[m] ?: m })} and $works."
    return "Confirm it's you and $works."
}

/** wallets-model.ts `ruleNote`: the short reminder under the form. */
fun ruleNote(rule: WalletRuleDto?): String = when {
    rule == null -> "Saving asks you to confirm it's you. New wallets work at once."
    rule.firstWallet -> "Your first wallet works at once."
    rule.strongMethods.isNotEmpty() -> "Confirm with ${methodList(rule.strongMethods)} and they work at once."
    else -> "Saving asks you to confirm it's you."
}

// ---------------------------------------------------------------------------------- the wallet name

/** walletLabel.ts `WALLET_LABEL_MAX`. */
const val WALLET_LABEL_MAX = 40

/** walletLabel.ts `WalletLabelProblem`. */
enum class WalletLabelProblem { LENGTH, CHARACTERS, SEPARATOR, STATUS, ADDRESS }

/** walletsCopy.ts `WALLET_NAME_HELP`. */
val WALLET_NAME_HELP: Map<WalletLabelProblem, String> = mapOf(
    WalletLabelProblem.LENGTH to "Use 1 to 40 characters.",
    WalletLabelProblem.CHARACTERS to "Use letters from one alphabet, digits and spaces, with no hidden characters.",
    WalletLabelProblem.SEPARATOR to "Leave out dots, bullets and bars. X2F puts those between a name and its details.",
    WalletLabelProblem.STATUS to "Pick another name. Default, Ready, Usable, Waiting, Verified and In use are words X2F shows for a wallet.",
    WalletLabelProblem.ADDRESS to
        "Leave out anything that reads like an address ending, such as the end of one of your addresses, or letters with digits or capitals mixed in.",
)

/** walletLabel.ts `addressFold`. */
fun addressFold(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
        .replace('0', 'o')
        .replace(Regex("[1i]"), "l")
        .replace(Regex("[^\\p{L}\\p{N}]+"), "")

private fun endWindows(address: String): Set<String> {
    val end = addressFold(address.trim().takeLast(6))
    return (0..end.length - 5).filter { it >= 0 }.map { end.substring(it, it + 5) }.toSet()
}

/** walletLabel.ts `labelSpoofsAddress`. */
fun labelSpoofsAddress(name: String, addresses: List<String>): Boolean {
    val folded = addressFold(name)
    if (folded.length < 5) return false
    return addresses.any { a -> endWindows(a).any { folded.contains(it) } }
}

private val WORD_THEN_NUMBER = Regex("^[A-Za-z][a-z]{2,}\\d{1,4}$")

/** walletLabel.ts `looksLikeAddressEnd`. */
private fun looksLikeAddressEnd(name: String): Boolean {
    val joined = Normalizer.normalize(name, Normalizer.Form.NFKC).replace(Regex("(?<=[A-Za-z0-9])[-._]+(?=[A-Za-z0-9])"), "")
    for (m in Regex("[A-Za-z0-9]{6,}").findAll(joined)) {
        val run = m.value
        if (WORD_THEN_NUMBER.matches(run)) continue
        if (run.any { it.isDigit() } || run.drop(1).any { it in 'A'..'Z' }) return true
    }
    return false
}

/** walletLabel.ts `SEPARATOR`. */
private val SEPARATOR = Regex("[⋯․‥✓✔☑…··•‣‧∙⋅・･◦⁃⸱⸳᛫ᐧꞏ|¦❘]|\\.{2,}")

/** walletLabel.ts `DIGIT_LETTERS`. */
private val DIGIT_LETTERS = mapOf('0' to 'o', '1' to 'l', '3' to 'e', '4' to 'a', '5' to 's', '6' to 'b', '7' to 't', '8' to 'b', '9' to 'g')

/**
 * The common Cyrillic and Greek look-alikes of Latin letters (part of username.ts `HOMOGLYPHS`); the
 * web's full fold also runs the UTS #39 confusables skeleton, which this port does not carry.
 */
private val HOMOGLYPHS = mapOf(
    'а' to 'a', 'в' to 'b', 'е' to 'e', 'ё' to 'e', 'к' to 'k', 'м' to 'm', 'н' to 'h', 'о' to 'o', 'р' to 'p', 'с' to 'c', 'т' to 't',
    'у' to 'y', 'х' to 'x', 'і' to 'i', 'ї' to 'i', 'ј' to 'j', 'ѕ' to 's', 'ԁ' to 'd', 'ԛ' to 'q', 'ԝ' to 'w', 'ɡ' to 'g',
    'α' to 'a', 'β' to 'b', 'ε' to 'e', 'η' to 'n', 'ι' to 'i', 'κ' to 'k', 'ν' to 'v', 'ο' to 'o', 'ρ' to 'p', 'τ' to 't', 'υ' to 'u', 'χ' to 'x',
    'ı' to 'i', 'ł' to 'l',
)

/** username.ts `lookAlikeKey`, without the confusables skeleton (see [HOMOGLYPHS]). */
fun lookAlikeKey(name: String): String {
    val strip = { x: String -> Normalizer.normalize(x, Normalizer.Form.NFKD).replace(Regex("[\\p{M}\\p{Cf}]"), "") }
    val folded = strip(name).lowercase().map { HOMOGLYPHS[it] ?: it }.joinToString("")
    return folded.map { c -> when (c) { '0' -> 'o'; '1', 'i' -> 'l'; else -> c } }.joinToString("").replace("rn", "m")
}

private val STATUS_WORDS = listOf("default", "ready", "usable", "waiting", "verified").map(::lookAlikeKey)
private val STATUS_PHRASES = listOf(listOf("in", "use"), listOf("one", "trade", "only")).map { p -> p.map(::lookAlikeKey) }

private fun hasStatusWord(name: String): Boolean {
    val words = lookAlikeKey(name.map { DIGIT_LETTERS[it] ?: it }.joinToString("")).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    if (words.any { it in STATUS_WORDS }) return true
    return STATUS_PHRASES.any { p -> words.indices.any { i -> p.indices.all { j -> words.getOrNull(i + j) == p[j] } } }
}

private val HANGUL_FILLERS = setOf(0x115F, 0x1160, 0x3164, 0xFFA0)

private fun invisible(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT.toInt() || cp in HANGUL_FILLERS ||
        cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF || cp == 0x034F || cp in 0x180B..0x180F

private fun rtl(cp: Int): Boolean = Character.getDirectionality(cp).let {
    it == Character.DIRECTIONALITY_RIGHT_TO_LEFT || it == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
}

private fun isMark(cp: Int): Boolean = Character.getType(cp).let {
    it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt()
}

private val JAPANESE = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)
private val CHINESE = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.BOPOMOFO)
private val KOREAN = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HANGUL)

/**
 * username.ts `highlyRestrictive` (UTS #39 §5.2) by each character's script: one script, or Latin with
 * Japanese, Chinese (Han and Bopomofo) or Korean. The web resolves Script_Extensions; this uses Script.
 */
private fun highlyRestrictive(text: String): Boolean {
    val scripts = text.codePoints().toArray().map { Character.UnicodeScript.of(it) }
        .filter { it != Character.UnicodeScript.COMMON && it != Character.UnicodeScript.INHERITED }.toSet()
    if (scripts.size <= 1) return true
    val rest = scripts - Character.UnicodeScript.LATIN
    return rest.isNotEmpty() && (JAPANESE.containsAll(rest) || CHINESE.containsAll(rest) || KOREAN.containsAll(rest))
}

/** username.ts `unsafeScripts`: an invisible character, a right-to-left letter, a misplaced mark, or mixed scripts. */
private fun unsafeScripts(text: String): Boolean {
    val cps = text.codePoints().toArray()
    if (cps.any { invisible(it) || rtl(it) }) return true
    // A combining mark at the start or after a space or punctuation (username.ts `BAD_MARK`).
    for ((i, cp) in cps.withIndex()) {
        if (isMark(cp) && (i == 0 || !Character.isLetterOrDigit(cps[i - 1]) && !isMark(cps[i - 1]))) return true
    }
    return !highlyRestrictive(text)
}

/** walletLabel.ts `walletLabelProblem`: why [raw] may not be a wallet's name, or null when it may. */
fun walletLabelProblem(raw: String, addresses: List<String> = emptyList()): WalletLabelProblem? {
    if (raw.length > WALLET_LABEL_MAX * 4) return WalletLabelProblem.LENGTH
    val clean = Normalizer.normalize(raw, Normalizer.Form.NFC).trim()
    val length = clean.codePointCount(0, clean.length)
    if (length < 1 || length > WALLET_LABEL_MAX) return WalletLabelProblem.LENGTH
    if (clean.codePoints().anyMatch { Character.getType(it) == Character.CONTROL.toInt() || Character.getType(it) == Character.FORMAT.toInt() } ||
        unsafeScripts(clean)
    ) return WalletLabelProblem.CHARACTERS
    if (SEPARATOR.containsMatchIn(clean) || SEPARATOR.containsMatchIn(Normalizer.normalize(clean, Normalizer.Form.NFKC)) ||
        SEPARATOR.containsMatchIn(lookAlikeKey(clean))
    ) return WalletLabelProblem.SEPARATOR
    if (hasStatusWord(clean)) return WalletLabelProblem.STATUS
    if (looksLikeAddressEnd(clean) || labelSpoofsAddress(clean, addresses)) return WalletLabelProblem.ADDRESS
    return null
}

/** walletsCopy.ts `walletNameHelp`: the sentence for a typed name, or null when it may be saved (empty says nothing). */
fun walletNameHelp(typed: String, addresses: List<String> = emptyList()): String? {
    if (typed.isBlank()) return null
    return walletLabelProblem(typed, addresses)?.let { WALLET_NAME_HELP.getValue(it) }
}

/** The label sent: the typed name (NFC, trimmed), or [DEFAULT_NEW_NAME] when left empty (NewAddressSheet.tsx). */
fun newAddressLabel(typed: String): String = Normalizer.normalize(typed, Normalizer.Form.NFC).trim().ifEmpty { DEFAULT_NEW_NAME }

// ------------------------------------------------------------------------------------ refusals

/** Wallets.tsx `ADD_FAILED`. */
const val ADD_FAILED = "That could not be saved. Check the addresses and try again."

/** Wallets.tsx `ADDRESS_NOT_YOURS`. */
const val ADDRESS_NOT_YOURS = "One of those addresses belongs to someone else on X2F. Use an address from your own wallet app."

/** Wallets.tsx `CONFIRM_INVALID_WALLETS`. */
const val CONFIRM_INVALID_WALLETS = "Your confirmation ran out before the wallets were saved. Save again and confirm once more."

/** refusals.ts `STEP_EXPIRED`. */
const val STEP_EXPIRED = "That step has expired. Start again."

/** refusals.ts `waitSentence` (minutes up to an hour; past that, how many hours, as the device has no UTC clock line here). */
fun waitSentence(seconds: Long?): String {
    val s = seconds?.takeIf { it > 0 } ?: 60
    if (s <= 3600) {
        val min = maxOf(1, ((s + 59) / 60).toInt())
        return "Too many tries. Try again in $min ${if (min == 1) "minute" else "minutes"}."
    }
    val hours = ((s + 3599) / 3600).toInt()
    return "Too many tries. Try again in $hours hours."
}

/** refusals.ts `refusalText`, the parts an add and a confirm can meet; [fallback] for the rest. */
fun refusalText(e: Throwable, fallback: String): String {
    val api = e as? X2fApiException ?: return fallback
    return when (api.error.code) {
        "slow-down", "locked" -> waitSentence(api.body?.retryAfterSeconds)
        "challenge-expired" -> STEP_EXPIRED
        "key-expired" -> "That key has expired. Extend it in your PGP app, then paste it again."
        "key-revoked" -> "That key has been revoked, so it cannot be used to log in. Use a key that is still valid."
        else -> fallback
    }
}

/** Wallets.tsx `addError`: the add's error line (shared with the quote's new-address sheet). */
fun addError(e: Throwable): String {
    val api = e as? X2fApiException
    return when (api?.error?.code) {
        "address-invalid" -> "One of those doesn't look like a Monero address on this network."
        "address-integrated" -> "Use a plain address, not an integrated address."
        "wallet-exists" -> "One of those wallets is already linked."
        "recovery-address-refused" -> ADDRESS_NOT_YOURS
        "confirm-invalid" -> CONFIRM_INVALID_WALLETS
        else -> refusalText(e, ADD_FAILED)
    }
}

// ------------------------------------------------------------------------------- confirm-it's-you

/** ConfirmSheet.tsx `CONFIRM_CANCELLED` / `CONFIRM_BUSY`: callers treat both as "nothing to report". */
class ConfirmAbort(val busy: Boolean) : Exception(if (busy) "confirm busy" else "confirm cancelled")

/** confirm.ts `withConfirm`: the API asked to confirm another action than [action] (never proved). */
class ConfirmActionMismatch(asked: String?) : IllegalStateException("withConfirm: the API asks to confirm ${asked ?: "an unnamed action"}")

/**
 * confirm.ts `withConfirm`: [run] without a token; on 403 `confirm-required` for this [action]'s kind,
 * [prove] once and [run] again with the token. Any other error, a failed proof or a second refusal
 * propagates; it never loops. A `confirm-required` for another action throws before any proof.
 */
suspend fun <T, A : ConfirmAction> withConfirm(
    action: A,
    run: suspend (confirmToken: String?) -> T,
    prove: suspend (A) -> String,
): T {
    try {
        return run(null)
    } catch (e: X2fApiException) {
        if (e.error.code != "confirm-required") throw e
        val asked = (e.body?.raw?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (asked != action.kind) throw ConfirmActionMismatch(asked)
    }
    val token = prove(action)
    return run(token)
}

/** The login methods the confirm offers, in the sheet's order (no authenticator code or recovery code confirms). */
fun confirmMethods(accountMethods: List<String>): List<String> = listOf("passkey", "security-key", "pgp").filter { it in accountMethods }

// ------------------------------------------------------------------------------- the quote's hand-off

/**
 * Quote.tsx `canAddAddress` (`session.status === 'signed-in' && session.me.member == null`): only for a
 * session known to be signed in as the account's own owner; never before the session is read (Unknown),
 * and never for a team member. The add screen reads the account again and the API refuses a member anyway.
 */
fun liveAddWalletOffered(phase: LiveAuthPhase): Boolean = (phase as? LiveAuthPhase.SignedIn)?.me?.isOwner == true

/**
 * The quote's draft with [walletId] picked (NewAddressSheet.tsx `onDone` usable: picked for this
 * trade). Without a draft yet, an empty one for [target]'s offer.
 */
fun quoteDraftPicking(draft: QuoteDraft?, target: LiveQuoteTarget?, walletId: String): QuoteDraft? =
    draft?.copy(picked = walletId)
        ?: target?.let { QuoteDraft(it.offerId, "", quoteCopyOf(it.adSide).defaultUnit, walletId) }

/**
 * [com.x2f.demo.model.DemoRoute.LIVE_ADD_WALLET] shows the form only in live mode, signed in, with a live
 * quote to hand the wallet back to; anything else (the screen directory, a stale back stack) is a placeholder.
 */
fun liveAddWalletShown(liveMode: Boolean, signedIn: Boolean, hasQuoteTarget: Boolean): Boolean = liveMode && signedIn && hasQuoteTarget

/**
 * This app's own words for [com.x2f.demo.model.DemoRoute.LIVE_ADD_WALLET] with nothing to add to (demo mode, the
 * screen directory, a stale back stack, signed out): the route opens only from a live quote (#41 re-review).
 */
object AddWalletPlaceholderCopy {
    const val TITLE = "Add a new address"
    const val NOTICE_TITLE = "No address is being added"
    const val NOTICE_BODY = "A new payout address is added from a live quote, while connected to a live server and signed in."
}
