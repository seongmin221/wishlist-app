package app.wishlist.shared.presentation

import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.core.canonicalUuidOrNull
import app.wishlist.shared.di.UnavailableItemMutationRepository
import app.wishlist.shared.di.randomIds
import app.wishlist.shared.domain.CategoryRef
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.JpegPhoto
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import app.wishlist.shared.domain.PreparedPhoto
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ManualCompletion
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.repository.GetItemRepository
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Error code of a repository step that ended in a cancellation the Presenter did not ask for. */
internal const val DETAIL_STEP_FAILURE = "DETAIL_STEP_FAILURE"

/**
 * ITEM-03 detail lookup (C4 product detail) and, since C8, the item's edit, manual completion, photo,
 * delete and reanalysis (ITEM-04/05/06/07, MEDIA-01/02).
 *
 * [repository] is the only item read dependency; cache sync belongs to the Get facade's decorator (and
 * to the mutation facade's decorator, which also tells other screens about saved changes).
 * Intents may arrive on any thread (normally the UI thread) and return at once. Their handling,
 * the session observer and every state publication are serialized on a single-lane view of
 * [dispatcher]; repository calls run on [dispatcher] itself, never on the caller's thread.
 *
 * C4 load rules:
 * - IDs are normalized to the canonical lowercase UUID form before use (a non-UUID is kept as
 *   given), so the shown item survives a refresh whatever casing the caller passed.
 * - Last request wins: a new load/retry/refresh cancels the previous request, and a late answer
 *   whose request ID is no longer current is dropped.
 * - [refresh] and [retry] repeat the last ID and keep the shown item while loading; a general
 *   error keeps it, NOT_FOUND removes it. Before the first load they do nothing.
 * - An account or generation change (same-account relogin included) cancels the request, forgets
 *   the last ID (D3: a previous account's item is never requested again, so retry/refresh then do
 *   nothing) and resets to [ItemDetailState.Initial]. Each answer is published only inside
 *   [AuthSession.withCurrent] for the snapshot it was requested under, so no answer from a
 *   previous session is ever published.
 * - [onLoaded] runs on the lane after each success or NOT_FOUND state is published (the runtime uses
 *   it to republish the submission view from the refreshed cache; NOT_FOUND already dropped the row),
 *   and after each successful save, delete or reanalysis (the cache changed too).
 *
 * C8 edit rules:
 * - [startEdit] (EDIT or MANUAL_COMPLETE allowed) makes the draft; set* change it (not while saving);
 *   a load while editing moves the draft onto the newer item, keeping only the fields the user changed,
 *   or drops it with [DetailNoticeKind.SAVE_FAILED] when the newer item can no longer be edited.
 *   [cancelEdit] ends a clean edit or raises [ItemDetailState.discardPrompt] ([discardEdit] / [keepEditing]).
 * - [save]: ITEM-07 when [ItemDraftRules.usesManualCompletion], else ITEM-04 with only the changed fields
 *   (nothing changed: editing ends without a request). It waits for a photo still being prepared or
 *   uploaded; a FAILED photo is not saved ([DetailNoticeKind.PHOTO_FAILED]). Invalid changed text is
 *   marked without a request. 409 VERSION/STATE: ITEM-03 again, the draft is rebased
 *   ([DetailNoticeKind.CHANGED_ELSEWHERE]) or, when the item can no longer be edited, dropped
 *   ([DetailNoticeKind.SAVE_FAILED]). `*_NOT_AVAILABLE` 409 and 422 fields mark their fields; other
 *   failures keep the draft ([DetailNoticeKind.SAVE_FAILED]).
 * - [pickPhoto] prepares (KMP JPEG clean-up) and uploads at once, for the current snapshot; [retryPhoto]
 *   starts a fresh upload (new MEDIA-01 key), [revertPhoto] goes back to the photo before the pick,
 *   [removePhoto] releases a user photo (`mediaId: null`). Unsaved uploads are left to the server cleanup.
 * - [requestDelete] reads ITEM-03 first when the item carries no deletionImpact; [confirmDelete] sends
 *   ITEM-05; success or NOT_FOUND sets [ItemDetailState.deleted].
 * - [reanalyze] (REANALYZE allowed, view mode only: refused while a draft is open) uses one Idempotency-Key per user action: after NETWORK/TIMEOUT/SERVER
 *   the next call reuses it; success or any other failure discards it.
 * - One command (save, delete or its impact read, reanalysis) at a time; others are ignored meanwhile.
 *   A command's answer is published only while its job is active and inside the session gate of the
 *   snapshot it was sent for. An account change cancels draft, upload and commands with the C4 reset.
 *
 * @param onLoaded called on the lane inside the session gate ([AuthSession.withCurrent]), so it must be
 *   non-blocking and must not throw. An answer that was superseded is never published and does not call it.
 * - [close] cancels everything, is idempotent, and later intents are ignored.
 * - A real cancellation (this request was replaced, the session changed, or [close]) propagates
 *   and is never an error state. A stray CancellationException from the repository while this
 *   request is still active becomes UNAVAILABLE / [DETAIL_STEP_FAILURE].
 */
class ItemDetailPresenter internal constructor(
    private val repository: GetItemRepository,
    private val session: AuthSession,
    private val dispatcher: CoroutineDispatcher,
    private val onLoaded: () -> Unit,
    private val mutations: SnapshotItemMutationRepository,
    private val uploadPhoto: suspend (PreparedPhoto, SessionSnapshot) -> ClientResult<MediaAsset>,
    private val ids: IdGenerator,
) : Presenter {
    /** A read-only detail (C4): every C8 command answers UNAVAILABLE. The runtime builds the full one. */
    constructor(repository: GetItemRepository, session: AuthSession, dispatcher: CoroutineDispatcher, onLoaded: () -> Unit = {}) :
        this(repository, session, dispatcher, onLoaded, UnavailableItemMutationRepository,
            { _, _ -> ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE)) }, randomIds)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher.limitedParallelism(1))
    private val mutableState = MutableStateFlow(ItemDetailState.Initial)

    /** Read-only and thread-safe; platform owners collect it and render on the main thread. */
    val state: StateFlow<ItemDetailState> = mutableState.asStateFlow()

    // Confined to the serial lane after construction.
    private var observedSession: SessionSnapshot = session.state.value
    private var lastId: String? = null
    private var requestId = 0L
    private var inFlight: Job? = null
    private var command: Job? = null
    /** The save's command was sent (it can no longer be discarded). */
    private var saveSent = false
    private var photoJob: Job? = null
    private var photoToken = 0L
    private var photoBytes: PhotoBytes? = null
    private var beforePick: PhotoDraft = PhotoDraft.Keep
    private var reanalyzeKey: String? = null

    init {
        scope.launch { session.state.collect { followSession(it) } }
    }

    /** Loads [id]; keeps the shown item (and an edit of it) while refreshing the same ID. */
    fun load(id: String) {
        scope.launch { start(canonicalUuidOrNull(id) ?: id) }
    }

    /** Tries the last load again after an error; same as [refresh]. */
    fun retry() {
        scope.launch { repeatLast() }
    }

    /**
     * Repeats the last load, keeping the shown item while loading. Does nothing before the first
     * load, after an account change or after the item was deleted.
     */
    fun refresh() {
        scope.launch { repeatLast() }
    }

    /**
     * [refresh], awaited: returns once that request ended (iOS `.refreshable` awaits it). Returns at
     * once when there is nothing to repeat or after [close]. Cancelling the caller stops only the wait;
     * a newer request or a session change ends this one, and the wait with it.
     */
    suspend fun refreshNow() {
        var started: Job? = null
        scope.launch {
            repeatLast()
            started = inFlight
        }.join()
        started?.join()
    }

    // --- edit draft ------------------------------------------------------------------------------

    /** Opens the edit (FProductEdit / FProductFillEdit) when the server allows EDIT or MANUAL_COMPLETE. */
    fun startEdit() {
        intent {
            val s = mutableState.value
            val item = s.item ?: return@intent
            if (s.draft != null || s.deleted || command != null) return@intent
            if (ItemAction.EDIT !in item.allowedActions && ItemAction.MANUAL_COMPLETE !in item.allowedActions) return@intent
            beforePick = PhotoDraft.Keep
            mutableState.value = s.copy(draft = ItemDraftRules.from(item), fieldErrors = emptySet())
        }
    }

    fun setName(value: String) = edit(DraftField.NAME) { it.copy(name = value) }

    fun setBrand(value: String) = edit(DraftField.BRAND) { it.copy(brand = value) }

    /** The category picker's result (C5 [CategoryPickerPresenter]); a category can be changed, never cleared. */
    fun setCategory(id: String, name: String?) = edit(DraftField.CATEGORY) { it.copy(category = CategoryRef(canonicalUuidOrNull(id) ?: id, name)) }

    /** The purpose sheet's result ([PurposePickerPresenter]); null = `목적 연결 해제`. */
    fun setPurpose(purpose: PurposeRef?) = edit(DraftField.PURPOSE) {
        it.copy(purpose = purpose?.let { p -> p.copy(id = canonicalUuidOrNull(p.id) ?: p.id) })
    }

    /** A photo the platform picked and encoded: prepared and uploaded at once; the platform previews its own copy. */
    fun pickPhoto(photo: PhotoBytes) {
        intent {
            val draft = editableDraft() ?: return@intent
            val current = draft.photo
            if (current !is PhotoDraft.Picked || current.status == PhotoUploadStatus.READY) beforePick = current
            photoBytes = photo
            startUpload()
        }
    }

    /** After a FAILED photo: a fresh upload of the same picked photo (a new MEDIA-01 key). */
    fun retryPhoto() {
        intent {
            val photo = editableDraft()?.photo as? PhotoDraft.Picked ?: return@intent
            if (photo.status == PhotoUploadStatus.FAILED && photoBytes != null) startUpload()
        }
    }

    /** Back to the photo before the last pick (its upload, if any, is dropped). */
    fun revertPhoto() {
        intent {
            val draft = editableDraft() ?: return@intent
            if (draft.photo !is PhotoDraft.Picked) return@intent
            dropPhoto()
            setDraft(draft.copy(photo = beforePick))
            beforePick = PhotoDraft.Keep
            closeCleanPrompt()
        }
    }

    /**
     * `고른 사진 빼기`: releases the user photo (offered while the item shows one, imageSource USER). A
     * picked photo is dropped; without a user photo this only goes back to the shown image.
     */
    fun removePhoto() {
        intent {
            val draft = editableDraft() ?: return@intent
            val item = mutableState.value.item ?: return@intent
            dropPhoto()
            beforePick = PhotoDraft.Keep
            setDraft(draft.copy(photo = if (ItemDraftRules.hasUserPhoto(item)) PhotoDraft.Removed else PhotoDraft.Keep))
            closeCleanPrompt()
        }
    }

    /**
     * `취소`, decided on the lane after every change queued before it: a draft without changes ends the
     * edit ([ItemDetailState.draft] becomes null); a draft with changes sets
     * [ItemDetailState.discardPrompt] (the platform shows "변경 사항을 버릴까요?" and answers with
     * [discardEdit] or [keepEditing]). Ignored while a sent save runs. The platform follows the state only.
     */
    fun cancelEdit() {
        intent {
            val s = mutableState.value
            val draft = s.draft ?: return@intent
            val item = s.item ?: return@intent
            if (s.saving && saveSent) return@intent
            if (!s.saving && ItemDraftRules.changedFields(item, draft).isEmpty()) exitEdit()
            else mutableState.value = s.copy(discardPrompt = true)
        }
    }

    /** The discard confirmation's `계속 편집`: the prompt closes, the draft stays. */
    fun keepEditing() {
        intent { mutableState.value = mutableState.value.copy(discardPrompt = false) }
    }

    /** Drops the draft (the discard confirmation's `버리기`). A save still waiting for its photo stops; a sent one does not. */
    fun discardEdit() {
        intent {
            val s = mutableState.value
            if (s.draft == null) return@intent
            if (s.saving) {
                if (saveSent) return@intent
                command?.cancel(); command = null
            }
            exitEdit()
            mutableState.value = mutableState.value.copy(saving = false)
        }
    }

    /** Saves the draft (see the class rules). */
    fun save() {
        intent {
            val s = mutableState.value
            if (s.draft == null || s.item == null || s.saving || command != null || s.deleted || s.delete != null) return@intent
            val snapshot = observedSession
            saveSent = false
            mutableState.value = s.copy(saving = true, fieldErrors = emptySet(), notice = null, noticeError = null)
            runCommand { runSave(snapshot) }
        }
    }

    // --- delete ----------------------------------------------------------------------------------

    /** Opens the delete confirmation; reads ITEM-03 first when the shown item has no deletionImpact. */
    fun requestDelete() {
        intent {
            val s = mutableState.value
            val item = s.item ?: return@intent
            if (s.delete != null || s.saving || s.deleted || command != null || ItemAction.DELETE !in item.allowedActions) return@intent
            item.deletionImpact?.let {
                mutableState.value = s.copy(delete = DeleteConfirmState(DeletePhase.CONFIRM, it))
                return@intent
            }
            val snapshot = observedSession
            mutableState.value = s.copy(delete = DeleteConfirmState(DeletePhase.LOADING_IMPACT, null))
            runCommand {
                val latest = call { repository.get(item.id) }
                commit(snapshot) {
                    val now = mutableState.value
                    when {
                        latest is ClientResult.Success -> {
                            val fresh = latest.value
                            // Without an edit the newer item is shown at once (a load in flight is older).
                            if (now.draft == null) invalidate()
                            mutableState.value = now.copy(
                                item = if (now.draft == null) fresh else now.item,
                                loading = if (now.draft == null) false else now.loading,
                                delete = DeleteConfirmState(DeletePhase.CONFIRM, fresh.deletionImpact),
                            )
                        }
                        (latest as ClientResult.Failure).error.kind == ErrorKind.NOT_FOUND -> {
                            markDeleted()
                            onLoaded()
                        }
                        else -> mutableState.value = now.copy(delete = null, notice = DetailNoticeKind.ACTION_FAILED, noticeError = latest.error)
                    }
                }
            }
        }
    }

    /** `삭제` in the confirmation: ITEM-05 (no version). */
    fun confirmDelete() {
        intent {
            val s = mutableState.value
            val item = s.item ?: return@intent
            if (s.delete?.phase != DeletePhase.CONFIRM || command != null) return@intent
            val snapshot = observedSession
            mutableState.value = s.copy(delete = s.delete.copy(phase = DeletePhase.DELETING))
            runCommand {
                val result = call { mutations.delete(item.id, snapshot) }
                commit(snapshot) {
                    if (result is ClientResult.Failure && result.error.kind != ErrorKind.NOT_FOUND) {
                        mutableState.value = mutableState.value.copy(delete = null, notice = DetailNoticeKind.ACTION_FAILED, noticeError = result.error)
                    } else {
                        markDeleted()
                        onLoaded()
                    }
                }
            }
        }
    }

    /** Closes the confirmation (a running impact read stops); ignored once ITEM-05 was sent. */
    fun dismissDelete() {
        intent {
            val s = mutableState.value
            val phase = s.delete?.phase ?: return@intent
            if (phase == DeletePhase.DELETING) return@intent
            if (phase == DeletePhase.LOADING_IMPACT) { command?.cancel(); command = null }
            mutableState.value = s.copy(delete = null)
        }
    }

    // --- reanalysis ------------------------------------------------------------------------------

    /** `다시 분석`: ITEM-06 when REANALYZE is allowed (see the class rules for the key). */
    fun reanalyze() {
        intent {
            val s = mutableState.value
            val item = s.item ?: return@intent
            if (s.draft != null || s.deleted || s.delete != null || command != null || ItemAction.REANALYZE !in item.allowedActions) return@intent
            val key = reanalyzeKey ?: ids.newId().also { reanalyzeKey = it }
            val snapshot = observedSession
            mutableState.value = s.copy(reanalyzing = true, notice = null, noticeError = null)
            runCommand {
                val result = call { mutations.reanalyze(item.id, key, snapshot) }
                commit(snapshot) {
                    val now = mutableState.value
                    when (result) {
                        is ClientResult.Success -> {
                            reanalyzeKey = null
                            showSaved(now.copy(reanalyzing = false), result.value, keepEdit = true)
                        }
                        is ClientResult.Failure -> {
                            val error = result.error
                            if (error.kind !in RETRY_SAME_KEY) reanalyzeKey = null
                            when {
                                error.kind == ErrorKind.NOT_FOUND -> {
                                    showGone(error)
                                    onLoaded()
                                }
                                error.kind == ErrorKind.RATE_LIMITED ->
                                    mutableState.value = now.copy(reanalyzing = false, notice = DetailNoticeKind.REANALYZE_LIMITED, noticeError = error)
                                else -> mutableState.value = now.copy(reanalyzing = false, notice = DetailNoticeKind.ACTION_FAILED, noticeError = error)
                            }
                        }
                    }
                }
            }
        }
    }

    /** The platform showed [ItemDetailState.notice]. */
    fun consumeNotice() {
        intent { mutableState.value = mutableState.value.copy(notice = null, noticeError = null) }
    }

    override fun close() {
        scope.cancel()
    }

    // --- lane ------------------------------------------------------------------------------------

    private fun intent(block: suspend () -> Unit) {
        scope.launch {
            // An account change the observer has not seen yet is handled first.
            followSession(session.state.value)
            block()
        }
    }

    private fun repeatLast() {
        // Sync first: an account change the observer has not seen yet must clear lastId before it is read (D3).
        followSession(session.state.value)
        if (mutableState.value.deleted) return
        lastId?.let { start(it) }
    }

    private fun followSession(current: SessionSnapshot) {
        if (current == observedSession) return
        observedSession = current
        invalidate()
        cancelCommands()
        lastId = null // D3: a previous account's item is never requested again
        mutableState.value = ItemDetailState.Initial
    }

    private fun invalidate() {
        requestId++
        inFlight?.cancel()
        inFlight = null
    }

    /** Cancels the command, the upload and forgets the reanalysis key (account change, another item). */
    private fun cancelCommands() {
        command?.cancel(); command = null
        saveSent = false
        dropPhoto()
        beforePick = PhotoDraft.Keep
        reanalyzeKey = null
    }

    private fun start(id: String) {
        // An account change the observer has not seen yet must not cancel this new request later.
        followSession(session.state.value)
        invalidate()
        val request = requestId
        val snapshot = observedSession
        lastId = id
        val shown = mutableState.value.takeIf { it.item?.id == id }
        mutableState.value = if (shown != null) {
            shown.copy(loading = true, error = null)
        } else {
            cancelCommands() // another item: its draft, upload, command and key do not carry over
            ItemDetailState(item = null, loading = true, error = null)
        }
        inFlight = scope.launch {
            val result = try {
                withContext(dispatcher) { repository.get(id) }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive() // a real cancel propagates
                ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, DETAIL_STEP_FAILURE))
            }
            if (request != requestId) return@launch
            // Publication is a short commit: serialized with account changes, refused when stale.
            session.withCurrent(snapshot) {
                if (request == requestId) {
                    inFlight = null
                    val now = mutableState.value
                    when (result) {
                        is ClientResult.Success -> {
                            mutableState.value = followed(now, result.value).copy(loading = false, error = null)
                            closeCleanPrompt()
                        }
                        is ClientResult.Failure ->
                            if (result.error.kind == ErrorKind.NOT_FOUND) showGone(result.error)
                            else mutableState.value = now.copy(loading = false, error = result.error)
                    }
                    if (result is ClientResult.Success ||
                        (result is ClientResult.Failure && result.error.kind == ErrorKind.NOT_FOUND)
                    ) onLoaded()
                }
                ClientResult.Success(Unit)
            }
        }
    }

    /**
     * [now] with [fresh] shown: an edit moves onto it (only the user's fields stay), or ends when it can no
     * longer be edited, with the same notice as a 409 that ends editing ([DetailNoticeKind.SAVE_FAILED] with
     * a `WISHLIST_ITEM_STATE_CONFLICT` error), so one platform message ("지금은 편집할 수 없어요") covers both.
     */
    private fun followed(now: ItemDetailState, fresh: WishlistItem): ItemDetailState {
        val draft = now.draft ?: return now.copy(item = fresh)
        if (!editable(fresh)) {
            dropPhoto()
            return now.copy(item = fresh, draft = null, fieldErrors = emptySet(), discardPrompt = false,
                notice = DetailNoticeKind.SAVE_FAILED, noticeError = ClientError(ErrorKind.CONFLICT, STATE_CONFLICT, currentVersion = fresh.version))
        }
        return now.copy(item = fresh, draft = ItemDraftRules.rebase(now.item ?: fresh, fresh, draft))
    }

    private fun editable(item: WishlistItem) =
        ItemAction.EDIT in item.allowedActions || ItemAction.MANUAL_COMPLETE in item.allowedActions

    // --- save ------------------------------------------------------------------------------------

    private suspend fun runSave(snapshot: SessionSnapshot) {
        // Wait for a photo still being prepared or uploaded (its job ends after it published its status).
        photoJob?.join()
        val s = mutableState.value
        val draft = s.draft
        val item = s.item
        if (draft == null || item == null) {
            mutableState.value = s.copy(saving = false)
            return
        }
        val photo = draft.photo
        if (photo is PhotoDraft.Picked && photo.status != PhotoUploadStatus.READY) {
            mutableState.value = s.copy(saving = false, notice = DetailNoticeKind.PHOTO_FAILED, noticeError = photo.error)
            return
        }
        val completing = ItemDraftRules.usesManualCompletion(item)
        val invalid = ItemDraftRules.invalidFields(item, draft, completing)
        if (invalid.isNotEmpty()) {
            mutableState.value = s.copy(saving = false, fieldErrors = invalid)
            return
        }
        val changed = ItemDraftRules.changedFields(item, draft)
        if (!completing && changed.isEmpty()) {
            exitEdit()
            mutableState.value = mutableState.value.copy(saving = false)
            return
        }
        saveSent = true
        val result = call {
            if (completing) mutations.completeManually(item.id, item.version, completion(draft, changed), snapshot)
            else mutations.edit(item.id, item.version, edit(draft, changed), snapshot)
        }
        if (result is ClientResult.Failure && result.error.code in EDIT_CONFLICTS) {
            reread(snapshot, item.id, result.error)
            return
        }
        commit(snapshot) {
            val now = mutableState.value
            when (result) {
                is ClientResult.Success -> showSaved(now.copy(saving = false), result.value, keepEdit = false)
                is ClientResult.Failure -> saveFailed(now, result.error)
            }
        }
    }

    /** 409 VERSION/STATE: the latest item; the user's fields stay on it, or the edit ends when it is no longer allowed. */
    private suspend fun reread(snapshot: SessionSnapshot, id: String, conflict: ClientError) {
        val latest = call { repository.get(id) }
        commit(snapshot) {
            val now = mutableState.value
            when {
                latest is ClientResult.Success -> {
                    invalidate() // a load in flight is older than this answer
                    val fresh = latest.value
                    val draft = now.draft
                    mutableState.value = if (draft != null && editable(fresh)) {
                        now.copy(item = fresh, loading = false, error = null, saving = false,
                            draft = ItemDraftRules.rebase(now.item ?: fresh, fresh, draft),
                            notice = DetailNoticeKind.CHANGED_ELSEWHERE, noticeError = conflict)
                    } else {
                        dropPhoto()
                        // A VERSION 409 whose latest item cannot be edited ends the same way as a STATE 409.
                        now.copy(item = fresh, loading = false, error = null, saving = false, draft = null, fieldErrors = emptySet(), discardPrompt = false,
                            notice = DetailNoticeKind.SAVE_FAILED,
                            noticeError = conflict.copy(code = STATE_CONFLICT, currentVersion = fresh.version))
                    }
                    onLoaded()
                }
                (latest as ClientResult.Failure).error.kind == ErrorKind.NOT_FOUND -> {
                    showGone(latest.error)
                    onLoaded()
                }
                else -> mutableState.value = now.copy(saving = false, notice = DetailNoticeKind.SAVE_FAILED, noticeError = conflict)
            }
        }
    }

    private fun saveFailed(now: ItemDetailState, error: ClientError) {
        if (error.kind == ErrorKind.NOT_FOUND) {
            showGone(error)
            onLoaded()
            return
        }
        val fields = when (error.code) {
            "CATEGORY_NOT_AVAILABLE" -> setOf(DraftField.CATEGORY)
            "PURPOSE_NOT_AVAILABLE" -> setOf(DraftField.PURPOSE)
            "MEDIA_NOT_AVAILABLE" -> setOf(DraftField.PHOTO)
            "INVALID_WISHLIST_ITEM_INPUT" -> error.fields.mapNotNullTo(mutableSetOf()) { WIRE_FIELDS[it] }
            else -> emptySet()
        }
        mutableState.value = if (fields.isNotEmpty()) now.copy(saving = false, fieldErrors = fields)
        else now.copy(saving = false, notice = DetailNoticeKind.SAVE_FAILED, noticeError = error)
    }

    private fun edit(draft: ItemDraft, changed: Set<DraftField>) = ItemEdit(
        name = if (DraftField.NAME in changed) Change.Set(draft.name) else Change.Keep,
        brand = brandChange(draft, changed),
        categoryId = draft.category?.takeIf { DraftField.CATEGORY in changed }?.let { Change.Set(it.id) } ?: Change.Keep,
        purposeId = purposeChange(draft, changed),
        mediaId = mediaChange(draft, changed),
    )

    /** ITEM-07 always sends the name and the category (checked present by [ItemDraftRules.invalidFields]). */
    private fun completion(draft: ItemDraft, changed: Set<DraftField>) = ManualCompletion(
        name = draft.name,
        categoryId = checkNotNull(draft.category).id,
        brand = brandChange(draft, changed),
        purposeId = purposeChange(draft, changed),
        mediaId = mediaChange(draft, changed),
    )

    private fun brandChange(draft: ItemDraft, changed: Set<DraftField>): Change<String> = when {
        DraftField.BRAND !in changed -> Change.Keep
        app.wishlist.shared.domain.CategoryInputRules.isBlank(draft.brand) -> Change.Clear
        else -> Change.Set(draft.brand)
    }

    private fun purposeChange(draft: ItemDraft, changed: Set<DraftField>): Change<String> = when {
        DraftField.PURPOSE !in changed -> Change.Keep
        else -> draft.purpose?.let { Change.Set(it.id) } ?: Change.Clear
    }

    private fun mediaChange(draft: ItemDraft, changed: Set<DraftField>): Change<String> {
        if (DraftField.PHOTO !in changed) return Change.Keep
        return when (val photo = draft.photo) {
            PhotoDraft.Keep -> Change.Keep
            PhotoDraft.Removed -> Change.Clear
            is PhotoDraft.Picked -> photo.mediaId?.let { Change.Set(it) } ?: Change.Keep
        }
    }

    // --- photo -----------------------------------------------------------------------------------

    private fun startUpload() {
        val bytes = photoBytes ?: return
        photoJob?.cancel()
        val token = ++photoToken
        val snapshot = observedSession
        mutableState.value.draft?.let { setDraft(it.copy(photo = PhotoDraft.Picked(token, PhotoUploadStatus.PREPARING, null, null))) }
        photoJob = scope.launch {
            val prepared = call { JpegPhoto.prepare(bytes.bytes) }
            val photo = when (prepared) {
                is ClientResult.Failure -> {
                    commit(snapshot) { setPhoto(token, PhotoDraft.Picked(token, PhotoUploadStatus.FAILED, null, prepared.error)) }
                    return@launch
                }
                is ClientResult.Success -> prepared.value
            }
            commit(snapshot) { setPhoto(token, PhotoDraft.Picked(token, PhotoUploadStatus.UPLOADING, null, null)) }
            val result = call { uploadPhoto(photo, snapshot) }
            commit(snapshot) {
                setPhoto(token, when (result) {
                    is ClientResult.Success -> PhotoDraft.Picked(token, PhotoUploadStatus.READY, result.value.id, null)
                    is ClientResult.Failure -> PhotoDraft.Picked(token, PhotoUploadStatus.FAILED, null, result.error)
                })
            }
        }
    }

    /** Publishes [photo] only while the draft still shows this pick ([token]). */
    private fun setPhoto(token: Long, photo: PhotoDraft.Picked) {
        val draft = mutableState.value.draft ?: return
        if ((draft.photo as? PhotoDraft.Picked)?.token != token) return
        setDraft(draft.copy(photo = photo))
    }

    /** Stops the upload of the current pick (its result is dropped; the server cleans an unused media). */
    private fun dropPhoto() {
        photoJob?.cancel(); photoJob = null
        photoBytes = null
        photoToken++
    }

    // --- helpers ---------------------------------------------------------------------------------

    /** The draft when it may change now (editing, not saving). */
    private fun editableDraft(): ItemDraft? = mutableState.value.takeIf { !it.saving }?.draft

    private fun edit(field: DraftField, change: (ItemDraft) -> ItemDraft) {
        intent {
            val s = mutableState.value
            val draft = editableDraft() ?: return@intent
            mutableState.value = s.copy(draft = change(draft), fieldErrors = s.fieldErrors - field)
            closeCleanPrompt()
        }
    }

    /**
     * The discard prompt asks about changes: once the draft has none left (the user undid them, or a
     * refresh brought the same values), the `취소` it answers completes as for a clean draft.
     */
    private fun closeCleanPrompt() {
        val s = mutableState.value
        val draft = s.draft ?: return
        val item = s.item ?: return
        if (s.discardPrompt && !s.saving && ItemDraftRules.changedFields(item, draft).isEmpty()) exitEdit()
    }

    private fun setDraft(draft: ItemDraft) {
        mutableState.value = mutableState.value.copy(draft = draft)
    }

    private fun exitEdit() {
        dropPhoto()
        beforePick = PhotoDraft.Keep
        val s = mutableState.value
        mutableState.value = s.copy(draft = null, fieldErrors = emptySet(), discardPrompt = false,
            notice = s.notice.takeUnless { it in EDIT_NOTICES }, noticeError = s.noticeError.takeUnless { s.notice in EDIT_NOTICES })
    }

    /** A save or reanalysis answer: shown at once (a load in flight is older); [keepEdit] keeps an edit that is still allowed. */
    private fun showSaved(now: ItemDetailState, saved: WishlistItem, keepEdit: Boolean) {
        invalidate()
        val base = now.copy(loading = false, error = null)
        mutableState.value = if (keepEdit) {
            followed(base, saved)
        } else {
            dropPhoto()
            beforePick = PhotoDraft.Keep
            base.copy(item = saved, draft = null, fieldErrors = emptySet(), discardPrompt = false)
        }
        onLoaded()
    }

    /** The item no longer exists (C4 NOT_FOUND): nothing of it stays. */
    private fun showGone(error: ClientError) {
        cancelCommands()
        mutableState.value = mutableState.value.copy(item = null, loading = false, error = error, draft = null, fieldErrors = emptySet(), discardPrompt = false,
            saving = false, delete = null, reanalyzing = false)
    }

    private fun markDeleted() {
        invalidate()
        cancelCommands()
        mutableState.value = mutableState.value.copy(deleted = true, delete = null, draft = null, fieldErrors = emptySet(), discardPrompt = false,
            saving = false, reanalyzing = false, loading = false)
    }

    /** Runs one command on the lane; [command] is cleared when it ends (unless something replaced it). */
    private fun runCommand(block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (command === currentCoroutineContext()[Job]) { command = null; saveSent = false }
            }
        }
        command = job
        job.start()
    }

    /** A repository step on [dispatcher]; a stray cancellation while still active becomes UNAVAILABLE. */
    private suspend fun <T> call(block: suspend () -> ClientResult<T>): ClientResult<T> = try {
        withContext(dispatcher) { block() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive() // a real cancel propagates
        ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, DETAIL_STEP_FAILURE))
    }

    /** Publishes inside the session gate of [snapshot], only while this job was not superseded. */
    private suspend fun commit(snapshot: SessionSnapshot, publish: () -> Unit) {
        session.withCurrent(snapshot) {
            // The lane is single-threaded: nothing can cancel this job between the check and the publish.
            if (currentCoroutineContext().isActive) publish()
            ClientResult.Success(Unit)
        }
    }

    private companion object {
        const val STATE_CONFLICT = "WISHLIST_ITEM_STATE_CONFLICT"
        val EDIT_CONFLICTS = setOf("WISHLIST_ITEM_VERSION_CONFLICT", STATE_CONFLICT)
        val RETRY_SAME_KEY = setOf(ErrorKind.NETWORK, ErrorKind.TIMEOUT, ErrorKind.SERVER)
        val EDIT_NOTICES = setOf(DetailNoticeKind.SAVE_FAILED, DetailNoticeKind.CHANGED_ELSEWHERE, DetailNoticeKind.PHOTO_FAILED)
        /** Server `details.fields` of ITEM-04/07 → the screen's fields. */
        val WIRE_FIELDS = mapOf(
            "name" to DraftField.NAME, "brand" to DraftField.BRAND, "categoryId" to DraftField.CATEGORY,
            "purposeId" to DraftField.PURPOSE, "mediaId" to DraftField.PHOTO,
        )
    }
}
