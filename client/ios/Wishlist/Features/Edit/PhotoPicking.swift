import PhotosUI
import Shared
import SwiftUI
import UIKit

extension ItemDetailPresenterOwner {
    /// A photo was chosen: the pick starts now, before its file loads (an iCloud photo may take a while), so
    /// 저장 and 사진 변경 wait from the choice (final review I-1). Nil: no edit open, or it is saving.
    func beginPhotoPick() -> Int? {
        guard state.draft != nil, !state.saving else { return nil }
        return beginPick()
    }

    /// The chosen file's bytes (nil: it could not be loaded) → upload JPEG (`JpegEncoder`, off the main thread)
    /// → the local preview and `pickPhoto` (KMP cleans, checks and uploads at once), for pick `id`. False when
    /// the bytes are not a usable image. Nothing happens when the edit ended meanwhile; a save that started
    /// meanwhile is told (the pick did not go with it).
    func pickPhoto(data: Data?, id: Int) async -> Bool {
        guard pick.pending?.id == id else { return true }
        guard let data else {
            dropPick(id)
            return false
        }
        let encoded = await Task.detached(priority: .userInitiated) { () -> (Data, UIImage?)? in
            guard let jpeg = JpegEncoder.encode(data) else { return nil }
            // Decoded here, not at first draw on the main thread.
            return (jpeg, UIImage(data: jpeg)?.preparingForDisplay())
        }.value
        guard let encoded else {
            dropPick(id)
            return false
        }
        let (jpeg, preview) = encoded
        // The edit ended, or a newer pick replaced this one meanwhile.
        guard state.draft != nil, pick.pending?.id == id else {
            dropPick(id)
            return true
        }
        guard !state.saving else {
            dropPick(id)
            noteDroppedPick()
            return true
        }
        _ = pick.sent(id)
        pickedPreview = preview
        presenter.pickPhoto(photo: PhotoBytesIosKt.photoBytes(data: jpeg))
        return true
    }

    /// A pick from bytes already at hand (tests, DEBUG screens).
    func pickPhoto(data: Data) async -> Bool {
        guard let id = beginPhotoPick() else { return true }
        return await pickPhoto(data: data, id: id)
    }

    /// Starts a pending pick over the draft's current photo (`PhotoPickTracker`).
    func beginPick() -> Int {
        previewBeforePick = pickedPreview
        return pick.begin(currentToken: (state.draft?.photo as? PhotoDraftPicked)?.token)
    }

    private func dropPick(_ id: Int) {
        guard pick.pending?.id == id else { return }
        pick.cancel(id)
        pickedPreview = previewBeforePick
    }

    /// `고른 사진 빼기`.
    func removePhoto() { presenter.removePhoto() }
}

/// iOS PhotosPicker (images only) for the detail edit: `isPresented` opens it, the chosen item is read as
/// file data and handed to `ItemDetailPresenterOwner.pickPhoto(data:)`. `onUnreadable` reports bytes that
/// are not an image.
struct DetailPhotoPicker: ViewModifier {
    @Binding var isPresented: Bool
    let owner: ItemDetailPresenterOwner
    let onUnreadable: () -> Void

    @State private var selection: PhotosPickerItem?

    func body(content: Content) -> some View {
        content
            .photosPicker(isPresented: $isPresented, selection: $selection, matching: .images, preferredItemEncoding: .current)
            .onChange(of: selection) { _, item in
                guard let item else { return }
                selection = nil
                // The pick (and the wait) starts at the choice, before the file loads (final review I-1).
                guard let id = owner.beginPhotoPick() else { return }
                Task { @MainActor in
                    let data = try? await item.loadTransferable(type: Data.self)
                    if !(await owner.pickPhoto(data: data, id: id)) { onUnreadable() }
                }
            }
    }
}
