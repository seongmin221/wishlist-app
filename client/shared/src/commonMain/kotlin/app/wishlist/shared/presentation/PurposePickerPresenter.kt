package app.wishlist.shared.presentation

import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.core.canonicalUuidOrNull
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.PurposeDetail
import app.wishlist.shared.model.PurposeOption
import app.wishlist.shared.repository.PurposeRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The sheet's answer: [purpose] null means `목적 연결 해제` (no purpose). */
data class PurposePick(val purpose: PurposeRef?)

/**
 * FProductPurposeSheet. [options] is PUR-01 SELECT (activity order, UI style keys), [selectedId] the row
 * marked now, [result] the pick to hand back (the platform passes `result.purpose` to
 * [ItemDetailPresenter.setPurpose], then calls [PurposePickerPresenter.consumeResult]).
 */
data class PurposePickerState(
    val options: List<PurposeOption> = emptyList(),
    val selectedId: String? = null,
    val loading: Boolean = false,
    val error: ClientError? = null,
    val result: PurposePick? = null,
)

/**
 * Intents: [open] (the sheet opens with the draft's purpose; reads PUR-01 SELECT), [select] (a row: picks
 * it, the platform closes the sheet), [clear] (`목적 연결 해제`), [onCreated] (the in-sheet C6 form made one:
 * it is picked at once and stays on top of the list), [retry] (after a failed read), [consumeResult].
 * Intents before [open] do nothing. A session change cancels the read and resets.
 */
class PurposePickerPresenter internal constructor(
    private val purposes: PurposeRepository,
    session: AuthSession,
    dispatcher: CoroutineDispatcher,
) : SessionLane(session, dispatcher) {
    private val mutableState = MutableStateFlow(PurposePickerState())
    val state: StateFlow<PurposePickerState> = mutableState.asStateFlow()

    // Lane-confined.
    private var opened = false
    private var job: Job? = null
    /** Purposes made in this sheet, kept on top even when a read in flight does not know them yet. */
    private var created: List<PurposeOption> = emptyList()

    fun open(selectedId: String?) {
        intent {
            opened = true
            created = emptyList()
            mutableState.value = PurposePickerState(selectedId = selectedId?.let { canonicalUuidOrNull(it) ?: it }, loading = true)
            fetch()
        }
    }

    fun retry() {
        intent {
            val s = mutableState.value
            if (!opened || s.error == null || job != null) return@intent
            mutableState.value = s.copy(loading = true, error = null)
            fetch()
        }
    }

    fun select(id: String) {
        intent {
            if (!opened) return@intent
            val s = mutableState.value
            val option = s.options.firstOrNull { it.id == (canonicalUuidOrNull(id) ?: id) } ?: return@intent
            mutableState.value = s.copy(selectedId = option.id, result = PurposePick(option.ref()))
        }
    }

    fun clear() {
        intent {
            if (!opened) return@intent
            mutableState.value = mutableState.value.copy(selectedId = null, result = PurposePick(null))
        }
    }

    fun onCreated(detail: PurposeDetail) {
        intent {
            if (!opened) return@intent
            val option = PurposeOption(detail.id, detail.name, detail.colorKey, detail.iconKey, detail.version)
            created = listOf(option) + created.filter { it.id != option.id }
            val s = mutableState.value
            mutableState.value = s.copy(options = merged(s.options), selectedId = option.id, result = PurposePick(option.ref()))
        }
    }

    fun consumeResult() {
        intent { mutableState.value = mutableState.value.copy(result = null) }
    }

    override fun onSessionChanged(current: SessionSnapshot) {
        job?.cancel(); job = null
        opened = false
        created = emptyList()
        mutableState.value = PurposePickerState()
    }

    private fun fetch() {
        job?.cancel()
        job = request({ purposes.options() }) { result ->
            job = null
            val s = mutableState.value
            mutableState.value = when (result) {
                is ClientResult.Success -> s.copy(options = merged(result.value), loading = false, error = null)
                is ClientResult.Failure -> s.copy(loading = false, error = result.error)
            }
        }
    }

    /** Purposes made in the sheet first, then the read; one row per id (a purpose that moved between PUR-01 pages comes once). */
    private fun merged(options: List<PurposeOption>): List<PurposeOption> = (created + options).distinctBy { it.id }

    private fun PurposeOption.ref() = PurposeRef(id, name, colorKey, iconKey)
}
