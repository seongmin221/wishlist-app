import Observation
import Shared
import SwiftUI
import UIKit

/// Lifetime owner of one shared `ItemDetailPresenter` (no UI). It collects the Presenter's
/// thread-safe state in a main-actor task and republishes the concrete item/error/loading for
/// SwiftUI. `close()` or `deinit` cancels that collection and closes the Presenter; C4's detail
/// screen keeps this ownership.
///
/// The screen's per-entry facts live here, not in view state, so a recreated view (the navigator keeps
/// every entry drawn) neither loads again nor repeats a notice: `loadOnce`, `seenWork` (for
/// `shouldClose`), the announced error (`refreshNotices`) and the foreground transitions.
@MainActor
@Observable
final class ItemDetailPresenterOwner {
    private(set) var item: WishlistItem?
    private(set) var error: ClientError?
    private(set) var loading = false
    /// Bumped once per failed refresh while an item is shown; the screen shows the short notice on each change.
    private(set) var refreshNotices = 0
    /// The whole Presenter state (C8 edit, delete and notice fields; `item`/`error`/`loading` above stay the C4 axes).
    private(set) var state: ItemDetailState = .companion.Initial
    /// C8: the picked photo's local preview while the draft holds that pick (`PhotoPicking`).
    var pickedPreview: UIImage?
    /// C8: a pick the Presenter does not hold yet (encoding, or sent and not in the draft): 저장 and 사진 변경 wait.
    var pick = PhotoPickTracker()
    /// The preview before the pending pick, put back if that pick never lands.
    @ObservationIgnored var previewBeforePick: UIImage?
    /// The previews of the picks this edit's draft held: 되돌리기 to an earlier pick shows its photo again.
    @ObservationIgnored private var previews = PickedPreviews<UIImage>()
    /// Bumped when a pick was dropped (a save ran or started without it); the screen says so.
    private(set) var photoDropNotices = 0
    /// C8: a local pick is still on its way to the draft.
    var photoBusy: Bool { pick.busy }
    /// C8: the photo picker is up (any edit view may ask for it; `DetailEditHost` presents it).
    var photoPickerShown = false
    /// C8: the user pressed 삭제 in the open confirmation (`DetailEditHost` resets it when one opens): an
    /// ACTION_FAILED before that is the deletion-impact read failing (Android `DeleteConfirmed`).
    @ObservationIgnored var deleteConfirmed = false
    /// A state other than Initial was seen (the first load started), so a later Initial means the account moved on.
    @ObservationIgnored private(set) var seenWork = false

    @ObservationIgnored private var started = false
    @ObservationIgnored private var noticedError: ClientError?
    @ObservationIgnored private var transitions: ForegroundTransitions = {
        var t = ForegroundTransitions()
        _ = t.isForeground(.active) // the screen opens while the app is in the foreground
        return t
    }()

    // Read from the nonisolated deinit; both are safe from any thread (Task / Kotlin close).
    @ObservationIgnored nonisolated(unsafe) let presenter: ItemDetailPresenter
    @ObservationIgnored private nonisolated(unsafe) var collection: Task<Void, Never>?

    init(presenter: ItemDetailPresenter) {
        self.presenter = presenter
        let states = presenter.state
        // Weak self: the collection never keeps the owner alive, so deinit can end it.
        collection = Task { @MainActor [weak self] in
            for await state in states {
                guard let self else { return }
                self.apply(state)
            }
        }
    }

    /// A new Presenter from the process's single runtime (its one session, gated ITEM-03 facade).
    convenience init(runtime: SharedRuntime) {
        self.init(presenter: runtime.itemDetailPresenter())
    }

    func load(id: String) {
        presenter.load(id: id)
    }

    func retry() {
        presenter.retry()
    }

    /// The screen's first appearance loads; a recreated view asking again does not.
    func loadOnce(id: String) {
        if started { return }
        started = true
        load(id: id)
    }

    /// Pull to refresh and foreground returns; keeps the shown item. Nothing before the first load or after an account change.
    func refresh() {
        presenter.refresh()
    }

    /// For `.refreshable`: refreshes and returns once that refresh ended (Ruling 2). Returns at once
    /// when nothing is shown (no load yet, or the account moved on: the Presenter has nothing to repeat).
    /// Cancelling the pull ends only the wait.
    func refreshAndWait() async {
        guard item != nil || error != nil else { return }
        try? await presenter.refreshNow()
        // The collection may not have delivered the final state yet; the pull ends showing it.
        // (Applying it twice is harmless: the notice is keyed by the error instance.)
        apply(presenter.state.value)
    }

    /// The scene's phase; a return from the background refreshes (C3 `ForegroundTransitions`). True when it refreshed.
    @discardableResult
    func scenePhaseChanged(_ phase: ScenePhase) -> Bool {
        guard transitions.isForeground(phase) else { return false }
        refresh()
        return true
    }

    /// The screen closes itself (Android `shouldClose`).
    var shouldClose: Bool { Self.shouldClose(item: item, loading: loading, error: error, seenWork: seenWork) }

    /// Initial after work started (the account generation changed), or signed out with nothing shown
    /// (a stack restored while signed out): the screen closes.
    nonisolated static func shouldClose(item: WishlistItem?, loading: Bool, error: ClientError?, seenWork: Bool) -> Bool {
        (seenWork && item == nil && !loading && error == nil) || (item == nil && !loading && error?.kind == .unauthenticated)
    }

    /// Whether this state carries a failed refresh not announced yet: an item is shown, the load ended
    /// with an error, and that error instance is new.
    func takeRefreshNotice(item: WishlistItem?, loading: Bool, error: ClientError?) -> Bool {
        guard item != nil, let error, !loading, error !== noticedError else { return false }
        noticedError = error
        return true
    }

    /// A chosen photo did not go with the edit (a save started first): the screen says so.
    func noteDroppedPick() { photoDropNotices += 1 }

    /// Idempotent: stops collecting and closes the Presenter; later intents are ignored.
    func close() {
        collection?.cancel()
        collection = nil
        presenter.close()
    }

    deinit {
        collection?.cancel()
        presenter.close()
    }

    private func apply(_ state: ItemDetailState) {
        if state.item != nil || state.loading || state.error != nil { seenWork = true }
        item = state.item
        error = state.error
        loading = state.loading
        self.state = state
        let token = (state.draft?.photo as? PhotoDraftPicked)?.token
        switch pick.observe(editing: state.draft != nil, token: token, saving: state.saving, reanalyzing: state.reanalyzing) {
        case .dropped:
            pickedPreview = previewBeforePick
            photoDropNotices += 1
        case .none, .landed, .ended:
            break
        }
        // The preview belongs to the pick the draft holds: a revert shows the earlier pick's again (or none for the
        // photo before any pick); a discard or a saved edit drops it.
        if !pick.busy {
            let shown = previews.follow(token: token, shown: pickedPreview)
            if shown !== pickedPreview { pickedPreview = shown }
        }
        if takeRefreshNotice(item: state.item, loading: state.loading, error: state.error) { refreshNotices += 1 }
    }
}
