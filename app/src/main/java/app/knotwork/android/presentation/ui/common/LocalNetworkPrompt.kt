package app.knotwork.android.presentation.ui.common

import app.knotwork.android.domain.repositories.LocalNetworkAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Has the system ask for access to the local network before an action the user started — testing a
 * server, saving one, refreshing one — when that action needs it.
 *
 * A ViewModel owns one and calls [askIfNeeded] at the start of the action; its screen shows the
 * system's question through [LocalNetworkPermissionEffect]. The action waits for the answer and
 * then runs **whatever the answer was**: Android does not guard traffic through a VPN, so a
 * request without the permission may still arrive, and one that does not fails with the cause
 * named.
 *
 * Android stops showing the question after it was refused twice, and answers "no" at once; the
 * action then runs without a pause.
 *
 * @property access Says whether an address needs the permission.
 */
class LocalNetworkPrompt(private val access: LocalNetworkAccess) {

    private val _question = MutableStateFlow<Question?>(null)

    /** The question the screen has to put to the user, or `null` when there is none. */
    val question: StateFlow<Question?> = _question.asStateFlow()

    /**
     * Returns once the user has answered, or at once when [url] needs no permission.
     *
     * A second action started while the question is open waits for the same answer.
     *
     * @param url The address the action connects to.
     */
    suspend fun askIfNeeded(url: String) {
        if (!access.needsPermission(url)) return
        val question = _question.value ?: Question().also { _question.value = it }
        question.answer.await()
    }

    /** The system's dialog closed, with either answer. */
    fun onAnswered() {
        _question.value?.answer?.complete(Unit)
        _question.value = null
    }

    /**
     * One question to the user.
     *
     * It remembers that it was shown, because the screen is built anew on a rotation while the
     * system's dialog stays open — and must not open a second one.
     */
    class Question internal constructor() {
        internal val answer = CompletableDeferred<Unit>()
        private var shown = false

        /**
         * Marks the question as shown.
         *
         * @return `true` the first time, when the caller has to show it; `false` after that.
         */
        fun takeToShow(): Boolean = !shown.also { shown = true }
    }
}
