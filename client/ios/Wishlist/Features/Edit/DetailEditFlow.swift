import Shared
import SwiftUI

/// The C8 detail flow around the screen (no layout of its own): the photo picker, the back guard (back and
/// the edge swipe cancel an open edit instead of leaving), the Presenter's notices as the brief line, the
/// discard and delete confirmations following `discardPrompt` / `delete`, and the pop once `deleted`.
struct DetailEditHost: ViewModifier {
    let owner: ItemDetailPresenterOwner
    let entryID: Int
    @Binding var notice: BriefNotice?

    @Environment(\.wlNavigator) private var nav
    @Environment(\.overlayHostState) private var overlay
    @State private var discardDialog: WLDialogSpec?
    @State private var deleteDialog: WLDialogSpec?
    /// Apart from the owner's refresh serials (C4), so both kinds of lines show again each time.
    @State private var serial = 100_000

    func body(content: Content) -> some View {
        let state = owner.state
        content
            .modifier(DetailPhotoPicker(
                isPresented: Binding(get: { owner.photoPickerShown }, set: { owner.photoPickerShown = $0 }),
                owner: owner,
                onUnreadable: { show(DetailLine("edit.photo.unreadable")) }
            ))
            .onAppear {
                nav.setBackGuard(entryID) { [weak owner] in
                    guard let owner, owner.state.draft != nil else { return true }
                    owner.presenter.cancelEdit()
                    return false
                }
            }
            .onChange(of: state.notice, initial: true) { _, kind in
                guard let kind else { return }
                show(EditText.notice(kind, error: owner.state.noticeError, editing: owner.state.draft != nil,
                                     deleteConfirmed: owner.deleteConfirmed))
                owner.presenter.consumeNotice()
            }
            .onChange(of: state.discardPrompt && state.draft != nil, initial: true) { _, ask in
                if ask { openDiscard() } else { closeDiscard() }
            }
            .onChange(of: state.delete != nil, initial: true) { _, open in
                if open { openDelete() } else { closeDelete() }
            }
            .onChange(of: owner.photoDropNotices) { _, _ in show(DetailLine("edit.photo.failed")) }
            // The edit ended (saved, discarded, or no longer possible): the picker must not open for it.
            .onChange(of: state.draft == nil) { _, ended in
                if ended { owner.photoPickerShown = false }
            }
            .task(id: state.deleted) {
                guard owner.state.deleted else { return }
                await overlay?.dismissAllWhenSettled()
                await nav.whenSettled(entryID: entryID) { nav.pop() }
            }
    }

    private func show(_ line: DetailLine) {
        serial += 1
        notice = BriefNotice(serial: serial, text: line.resolve())
    }

    private func openDiscard() {
        guard discardDialog == nil, let overlay else { return }
        let spec = productDiscardDialog(owner: owner)
        // Nothing else can open now (an overlay is still opening): the prompt goes back so a later 취소 asks again.
        if overlay.showDialog(spec) { discardDialog = spec } else { owner.presenter.keepEditing() }
    }

    private func openDelete() {
        guard deleteDialog == nil, let overlay else { return }
        owner.deleteConfirmed = false
        let spec = productDeleteDialog(owner: owner)
        if overlay.showDialog(spec) { deleteDialog = spec } else { owner.presenter.dismissDelete() }
    }

    private func closeDiscard() {
        guard let spec = discardDialog else { return }
        discardDialog = nil
        overlay?.dismissDialog(spec)
    }

    private func closeDelete() {
        guard let spec = deleteDialog else { return }
        deleteDialog = nil
        overlay?.dismissDialog(spec)
    }
}
