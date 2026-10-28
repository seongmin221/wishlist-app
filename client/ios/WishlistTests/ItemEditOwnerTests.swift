import ImageIO
import Shared
import UniformTypeIdentifiers
import XCTest
@testable import Wishlist

/// C8: the detail owner republishes the edit state the Presenter decides (draft, discard prompt, notices,
/// delete confirmation) and keeps the picked photo's preview only while the draft holds that pick.
/// Runs on the Debug Fake (ITEM-04~08, MEDIA-01/02); every changed name is put back.
final class ItemEditOwnerTests: XCTestCase {
    @MainActor
    private func editableItem(_ runtime: SharedRuntime) async throws -> WishlistItem {
        let result = try await runtime.catalogRepository().items(categoryId: nil, purposeId: nil)
        let items = (result as? ClientResultSuccess<NSArray>)?.value as? [WishlistItem] ?? []
        return try XCTUnwrap(items.first {
            $0.allowedActions.contains(.edit) && DetailKinds.shared.of(item: $0).kind == .ready && !($0.product.name ?? "").isEmpty
        })
    }

    @MainActor
    private func loadedOwner(_ runtime: SharedRuntime, _ item: WishlistItem) async -> ItemDetailPresenterOwner {
        let owner = ItemDetailPresenterOwner(runtime: runtime)
        owner.load(id: item.id)
        await SharedTestRuntime.eventually { owner.item?.id == item.id && !owner.loading }
        return owner
    }

    @MainActor
    private func rename(_ owner: ItemDetailPresenterOwner, to name: String) async {
        owner.presenter.startEdit()
        await SharedTestRuntime.eventually { owner.state.draft != nil }
        owner.presenter.setName(value: name)
        owner.presenter.save()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.draft == nil && owner.item?.product.name == name }
    }

    @MainActor
    func testDirtyCancelAsksAndDiscardEndsTheEdit() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let item = try await editableItem(runtime)
        let owner = await loadedOwner(runtime, item)
        defer { owner.close() }

        owner.presenter.startEdit()
        await SharedTestRuntime.eventually { owner.state.draft?.name == item.product.name }
        XCTAssertEqual(DetailEditMode.of(kind: .ready, editing: owner.state.draft != nil), .edit)

        owner.presenter.setName(value: "바뀐 이름")
        owner.presenter.cancelEdit()
        await SharedTestRuntime.eventually { owner.state.discardPrompt }
        owner.presenter.keepEditing()
        await SharedTestRuntime.eventually { !owner.state.discardPrompt && owner.state.draft != nil }

        owner.presenter.cancelEdit()
        await SharedTestRuntime.eventually { owner.state.discardPrompt }
        owner.presenter.discardEdit()
        await SharedTestRuntime.eventually { owner.state.draft == nil }
        XCTAssertEqual(owner.item?.product.name, item.product.name)
    }

    @MainActor
    func testSaveAndAConflictFromElsewhereKeepTheChangedField() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let item = try await editableItem(runtime)
        let original = try XCTUnwrap(item.product.name)
        let owner = await loadedOwner(runtime, item)
        defer { owner.close() }

        await rename(owner, to: "C8 저장 확인")

        // Another device renames it; the open edit's brand change meets the 409 and stays on the latest item.
        owner.presenter.startEdit()
        await SharedTestRuntime.eventually { owner.state.draft != nil }
        let controls = try XCTUnwrap(runtime.debugControls())
        _ = try await controls.editItemElsewhere(itemId: item.id, name: "다른 기기 이름")
        owner.presenter.setBrand(value: "C8 브랜드")
        owner.presenter.save()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.notice == .changedElsewhere }
        XCTAssertEqual(owner.state.draft?.brand, "C8 브랜드")
        XCTAssertEqual(owner.state.draft?.name, "다른 기기 이름")
        XCTAssertEqual(EditText.notice(.changedElsewhere, error: owner.state.noticeError).key, "edit.notice.changed.elsewhere")
        owner.presenter.consumeNotice()
        await SharedTestRuntime.eventually { owner.state.notice == nil }

        // Put both fields back.
        owner.presenter.setBrand(value: item.product.brand ?? "")
        owner.presenter.setName(value: original)
        owner.presenter.save()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.draft == nil && owner.item?.product.name == original }
    }

    @MainActor
    func testFailedSaveKeepsTheDraftWithANotice() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let item = try await editableItem(runtime)
        let owner = await loadedOwner(runtime, item)
        defer { owner.close() }

        owner.presenter.startEdit()
        await SharedTestRuntime.eventually { owner.state.draft != nil }
        try XCTUnwrap(runtime.debugControls()).failNextItemMutation(api: .item04, kind: .network, code: nil)
        owner.presenter.setName(value: "저장 안 될 이름")
        owner.presenter.save()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.notice == .saveFailed && !owner.state.saving }
        XCTAssertEqual(owner.state.draft?.name, "저장 안 될 이름")
        XCTAssertEqual(EditText.notice(.saveFailed, error: owner.state.noticeError).key, "edit.notice.save.offline")
        owner.presenter.discardEdit()
        await SharedTestRuntime.eventually { owner.state.draft == nil }
    }

    @MainActor
    func testDeleteConfirmationOpensAndCloses() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let item = try await editableItem(runtime)
        let owner = await loadedOwner(runtime, item)
        defer { owner.close() }

        owner.presenter.requestDelete()
        await SharedTestRuntime.eventually { owner.state.delete?.phase == .confirm }
        owner.presenter.dismissDelete()
        await SharedTestRuntime.eventually { owner.state.delete == nil }
        XCTAssertFalse(owner.state.deleted)
    }

    @MainActor
    func testPreviewFollowsThePickAndAReadyPickSavesAPhoto() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let item = try await editableItem(runtime)
        let owner = await loadedOwner(runtime, item)
        defer { owner.close() }

        owner.presenter.startEdit()
        await SharedTestRuntime.eventually { owner.state.draft != nil }
        let picked = await owner.pickPhoto(data: try XCTUnwrap(Self.photo()))
        XCTAssertTrue(picked)
        XCTAssertNotNil(owner.pickedPreview)
        await SharedTestRuntime.eventually(timeout: 10) {
            DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy) == .ready
        }
        XCTAssertNotNil(owner.pickedPreview)

        owner.presenter.revertPhoto()
        await SharedTestRuntime.eventually { owner.state.draft?.photo is PhotoDraftKeep && owner.pickedPreview == nil }

        let unreadable = await owner.pickPhoto(data: Data("no image".utf8))
        XCTAssertFalse(unreadable)
        XCTAssertFalse(owner.photoBusy)
        XCTAssertNil(owner.pickedPreview)
        owner.presenter.discardEdit()
        await SharedTestRuntime.eventually { owner.state.draft == nil }
    }

    /// Review I1: while a pick is still on its way the owner is busy (저장 and 사진 변경 wait), and it stops being
    /// busy only once the draft holds that pick; a MEDIA-01 failure then shows FAILED and 다시 시도 recovers.
    @MainActor
    func testBusyUntilThePickLandsAndARealUploadFailureRetries() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let item = try await editableItem(runtime)
        let owner = await loadedOwner(runtime, item)
        defer { owner.close() }

        owner.presenter.startEdit()
        await SharedTestRuntime.eventually { owner.state.draft != nil }
        // A pick that began but was not sent keeps the owner busy whatever the draft shows.
        let held = owner.beginPick()
        XCTAssertTrue(owner.photoBusy)
        XCTAssertEqual(DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy), .busy)
        owner.presenter.setBrand(value: "C8 바쁨 확인")
        await SharedTestRuntime.eventually { owner.state.draft?.brand == "C8 바쁨 확인" }
        XCTAssertTrue(owner.photoBusy)
        owner.pick.cancel(held)
        XCTAssertFalse(owner.photoBusy)

        try XCTUnwrap(runtime.debugControls()).failNextItemMutation(api: .media01, kind: .network, code: nil)
        let picked = await owner.pickPhoto(data: try XCTUnwrap(Self.photo()))
        XCTAssertTrue(picked)
        await SharedTestRuntime.eventually(timeout: 10) {
            DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy) == .failed
        }
        XCTAssertFalse(owner.photoBusy)
        XCTAssertNotNil(owner.pickedPreview)

        owner.presenter.retryPhoto()
        await SharedTestRuntime.eventually(timeout: 10) {
            DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy) == .ready
        }
        owner.presenter.discardEdit()
        await SharedTestRuntime.eventually { owner.state.draft == nil && owner.pickedPreview == nil }
    }

    private static func photo() -> Data? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: 64, height: 48, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.setFillColor(CGColor(srgbRed: 0.9, green: 0.4, blue: 0.3, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: 64, height: 48))
        guard let image = ctx.makeImage() else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, nil)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }
}
