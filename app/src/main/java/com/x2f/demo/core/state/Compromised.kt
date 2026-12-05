package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.CompromisedReportRequest
import com.x2f.demo.core.network.CompromisedTicketDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.retryAfterSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/*
 * "My account has been compromised" (web apps/web/src/screens/auth/Compromised.tsx, owner D-059, J-14):
 * open at the front door without a login, since the person may have lost every way in. Three steps:
 * the form (the private login name, the kinds of login method still in their hands or "None of these",
 * an optional comment), the check ("Freeze <name> now?"), and the frozen result (ticket CT-n, what
 * happens next, the moderator contact). `POST /v1/tickets/compromised` answers 202 the same whatever the
 * name matched, so the screen never says whether a name exists. The form has no field for a secret.
 * Nothing typed here goes in a Bundle: it lives in [CompromisedViewModel] only.
 */

/** @x2f/core tickets.ts `COMPROMISED_METHODS`, in its order. */
val COMPROMISED_METHODS: List<String> = listOf("passkey", "security-key", "pgp", "authenticator", "recovery-code")

/** Compromised.tsx `COMPROMISED_METHOD_LABEL`. COPY-UNSIGNED */
val COMPROMISED_METHOD_LABEL: Map<String, String> = mapOf(
    "passkey" to "Passkey",
    "security-key" to "Security key",
    "pgp" to "PGP key",
    "authenticator" to "Authenticator app",
    "recovery-code" to "Recovery code",
)

/** Compromised.tsx `COMPROMISED_NOTE_MAX`: the comment's length cap. */
const val COMPROMISED_NOTE_MAX = 2000

/** The username field's `maxLength` (the API takes 1 to 256). */
const val COMPROMISED_NAME_MAX = 256

/** tickets.ts `compromisedTicketLabel`. */
fun compromisedTicketLabel(n: Long): String = "CT-$n"

/** Compromised.tsx `COMPROMISED_COPY` (the board's draft copy). COPY-UNSIGNED */
object CompromisedCopy {
    const val TITLE = "My account has been compromised"
    const val LEAD = "Tell us which account it is. When you send this, we freeze the account straight away, so nobody can use it."
    const val USERNAME = "Username"
    const val METHODS = "Ways to log in you still have"
    const val METHODS_HINT = "Tick every one you can still use. A moderator uses these to check it's really you."
    const val NONE = "None of these"
    const val NOTE = "Anything else we should know (optional)"
    const val NOTE_PLACEHOLDER = "For example: when you noticed, and what changed"
    const val SEND = "Freeze my account"
    const val NEED_NAME = "Enter your username first."
    const val NEED_TICK = "Tick at least one box. Choose \"None of these\" if you have nothing left."
    const val CHECK_LABEL = "Check before you freeze"
    fun confirmTitle(name: String) = "Freeze $name now?"
    val EFFECTS = listOf(
        "Everyone is locked out at once, you included. Every device is logged out.",
        "If someone else has your login, they are locked out too.",
        "Your open trades are paused. Their timers stop, so nobody loses a trade while the account is frozen.",
        "To unfreeze it, you talk to a moderator, who checks it's really you.",
    )
    const val TOLD = "What you told us"
    const val STILL_HAVE = "Still have"
    const val COMMENT = "Comment"
    const val NO_COMMENT = "Nothing"
    const val YES = "Yes, freeze it now"
    const val EDIT = "Go back and edit"
    const val FROZEN_LABEL = "Account frozen"
    fun frozenTitle(name: String) = "Nobody can use $name now"
    const val FROZEN_LEAD = "Every device is logged out, including any the attacker used."
    const val TICKET = "Your ticket number"
    const val NEXT = "What happens next"
    val STEPS = listOf(
        "Message a moderator and give them your ticket number.",
        "They check it's really you, using the ways to log in you still have.",
        "Together you remove anything the attacker added and set up new ways to log in.",
        "Then we unfreeze the account, and your paused trades carry on where they stopped.",
    )
    const val REACH = "Reach a moderator"
    const val CONTACT = "Message a moderator"
    const val NO_CONTACT = "The moderator contact address is still to be announced. Keep your ticket number until then."
    const val FAILED = "That did not send. Try again in a moment."
    const val BACK = "Back to log in"

    /** Login.tsx's link to this screen. */
    const val LINK = "My account has been compromised"
}

private val HTTPS = Regex("^https://", RegexOption.IGNORE_CASE)

/** The moderator contact as the frozen step links it: only an `https://` string, else none. */
fun compromisedModeratorLink(url: JsonElement?): String? =
    (url as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { HTTPS.containsMatchIn(it) }

/** What has been typed and ticked. */
data class CompromisedForm(
    val name: String = "",
    /** The ticked kinds, in the order ticked (the web's array). */
    val have: List<String> = emptyList(),
    val none: Boolean = false,
    val note: String = "",
) {
    val user: String get() = name.trim()

    /** Lead default (board "Must the user tick at least one box to send?"): the name, then at least one tick. */
    val hint: String? get() = when {
        user.isEmpty() -> CompromisedCopy.NEED_NAME
        have.isEmpty() && !none -> CompromisedCopy.NEED_TICK
        else -> null
    }

    /** A method ticked (moved to the end, once) or unticked; ticking one unticks None of these. */
    fun toggle(m: String, on: Boolean): CompromisedForm {
        if (m !in COMPROMISED_METHODS) return this
        val rest = have.filterNot { it == m }
        return if (on) copy(have = rest + m, none = false) else copy(have = rest)
    }

    /** None of these ticked unticks every method. */
    fun pickNone(on: Boolean): CompromisedForm = if (on) copy(none = true, have = emptyList()) else copy(none = false)

    /** The ticked methods in COMPROMISED_METHODS' order. */
    val methodsLeft: List<String> get() = COMPROMISED_METHODS.filter { it in have }

    /** The check's "Still have" line. */
    val stillHave: String get() = if (none) CompromisedCopy.NONE else methodsLeft.joinToString(", ") { COMPROMISED_METHOD_LABEL.getValue(it) }

    /** The check's "Comment" line. */
    val commentShown: String get() = note.trim().ifEmpty { CompromisedCopy.NO_COMMENT }

    fun request(): CompromisedReportRequest = CompromisedReportRequest(user, methodsLeft, note.trim())

    /** Never prints the login name or the comment. */
    override fun toString(): String = "CompromisedForm(have=$have, none=$none, name=<redacted>, note=<redacted>)"
}

/** Compromised.tsx `Step`. */
sealed interface CompromisedStep {
    data object Form : CompromisedStep
    data object Confirm : CompromisedStep
    data class Frozen(val number: Long, val moderatorUrl: String?) : CompromisedStep
}

data class CompromisedState(
    val step: CompromisedStep = CompromisedStep.Form,
    val form: CompromisedForm = CompromisedForm(),
    val busy: Boolean = false,
    /** The check's "That did not send" line. */
    val fault: String? = null,
    /** A wait (429 / 503): CantDoThat with the wait sentence. */
    val refusal: CantDoSheet? = null,
)

/** What the screen sends (a fake in tests; [asCompromisedApi] in the app). */
fun interface CompromisedApi {
    suspend fun report(body: CompromisedReportRequest): CompromisedTicketDto
}

fun X2fApiEndpoints.asCompromisedApi(): CompromisedApi = CompromisedApi { tickets.compromised(it) }

class CompromisedViewModel(private val api: CompromisedApi, scope: CoroutineScope? = null) : ViewModel() {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(CompromisedState())
    val state: StateFlow<CompromisedState> = _state.asStateFlow()

    private fun form(f: (CompromisedForm) -> CompromisedForm) = _state.update { if (it.step == CompromisedStep.Form) it.copy(form = f(it.form)) else it }

    fun setName(v: String) = form { it.copy(name = v.take(COMPROMISED_NAME_MAX)) }
    fun setNote(v: String) = form { it.copy(note = v.take(COMPROMISED_NOTE_MAX)) }
    fun toggle(m: String, on: Boolean) = form { it.toggle(m, on) }
    fun pickNone(on: Boolean) = form { it.pickNone(on) }

    /** "Freeze my account": the check, only when the form may be sent. */
    fun next() = _state.update { if (it.step == CompromisedStep.Form && it.form.hint == null) it.copy(step = CompromisedStep.Confirm) else it }

    /** "Go back and edit" (held while sending). */
    fun edit() = _state.update { if (it.step == CompromisedStep.Confirm && !it.busy) it.copy(step = CompromisedStep.Form) else it }

    fun closeRefusal() = _state.update { it.copy(refusal = null) }

    /** "Yes, freeze it now": `POST /v1/tickets/compromised`, once at a time. */
    fun freeze() {
        val s = _state.value
        if (s.step != CompromisedStep.Confirm || s.busy || s.form.hint != null) return
        val body = s.form.request()
        _state.update { it.copy(busy = true, fault = null) }
        scope.launch {
            try {
                val r = api.report(body)
                _state.update { it.copy(step = CompromisedStep.Frozen(r.number, compromisedModeratorLink(r.moderatorUrl))) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wait = e as? X2fApiException
                if (wait != null && (wait.status == 429 || wait.status == 503)) {
                    _state.update { it.copy(refusal = CantDoSheet(CantDoTitle.COMPROMISED, waitSentence(wait.retryAfterSeconds), wait.error.code)) }
                } else {
                    _state.update { it.copy(fault = CompromisedCopy.FAILED) }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }
}
