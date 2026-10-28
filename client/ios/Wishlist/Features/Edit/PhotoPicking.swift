import PhotosUI
import Shared
import SwiftUI
import UIKit

extension ItemDetailPresenterOwner {
    /// The picked file bytes → upload JPEG (`JpegEncoder`, off the main thread) → the local preview and
    /// `pickPhoto` (KMP cleans, checks and uploads at once). False when the bytes are not a usable image.
    /// Nothing happens when the edit ended meanwhile.
    func pickPhoto(data: Data) async -> Bool {
        guard state.draft != nil, !state.saving else { return true }
        let id = beginPick()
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
        // The edit ended, a save started, or a newer pick replaced this one meanwhile.
        guard state.draft != nil, !state.saving, pick.sent(id) else {
            dropPick(id)
            return true
        }
        pickedPreview = preview
        presenter.pickPhoto(photo: PhotoBytesIosKt.photoBytes(data: jpeg))
        return true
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
                Task { @MainActor in
                    guard let data = try? await item.loadTransferable(type: Data.self) else {
                        onUnreadable()
                        return
                    }
                    if !(await owner.pickPhoto(data: data)) { onUnreadable() }
                }
            }
    }
}
