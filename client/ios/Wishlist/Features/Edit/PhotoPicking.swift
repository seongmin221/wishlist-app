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
        encodingPhoto = true
        let jpeg = await Task.detached(priority: .userInitiated) { JpegEncoder.encode(data) }.value
        guard let jpeg, state.draft != nil, !state.saving else {
            encodingPhoto = false
            return jpeg != nil
        }
        pickedPreview = UIImage(data: jpeg)
        presenter.pickPhoto(photo: PhotoBytesIosKt.photoBytes(data: jpeg))
        // `encodingPhoto` stays until the draft shows the pick (see `apply`), so the preview is not dropped in between.
        awaitingPick = true
        return true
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
