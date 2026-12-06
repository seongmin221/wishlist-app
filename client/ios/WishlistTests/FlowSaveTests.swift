import Shared
import UniformTypeIdentifiers
import XCTest
@testable import Wishlist

/// C8 continuous processing on iOS: the wording and card values (`FlowSaveText`) and the flow owner wired to
/// the real commands over the Debug Fake (in-memory per runtime: 분류·목적 확인 3, 정보 보완 3).
final class FlowSaveTests: XCTestCase {
    private func ko() throws -> Bundle { try XCTUnwrap(HomeRowText.bundle(for: "ko")) }

    // MARK: Pure

    func testSummariesFollowTheBoard() throws {
        XCTAssertEqual(FlowSaveText.reviewSummary(confirmed: 2, deferred: 1).resolve(try ko()), "확정 2 · 보류 1")
        XCTAssertEqual(FlowSaveText.reviewSummary(confirmed: 0, deferred: 0).resolve(try ko()), "확정 0 · 보류 0")
        XCTAssertEqual(FlowSaveText.fillSummary(saved: 1, skipped: 1, reanalyzed: 0).resolve(try ko()), "저장 1 · 건너뜀 1")
        XCTAssertEqual(FlowSaveText.fillSummary(saved: 1, skipped: 0, reanalyzed: 2).resolve(try ko()), "저장 1 · 건너뜀 0 · 다시 분석 2")
    }

    func testSavingLastDecisionsIsNotTheFirstLoad() {
        XCTAssertTrue(FlowSaveText.savingLastDecisions(phase: .loading, hasCurrent: false, passed: 3))
        XCTAssertFalse(FlowSaveText.savingLastDecisions(phase: .loading, hasCurrent: false, passed: 0))
        XCTAssertFalse(FlowSaveText.savingLastDecisions(phase: .loading, hasCurrent: true, passed: 3))
        XCTAssertFalse(FlowSaveText.savingLastDecisions(phase: .done, hasCurrent: false, passed: 3))
    }

    func testNoticeCopyPerFlow() throws {
        let offline = ClientError(kind: .network, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: nil, fields: [], reason: nil)
        let limited = ClientError(kind: .rateLimited, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: KotlinLong(value: 20), fields: [], reason: nil)
        XCTAssertEqual(FlowSaveText.notice(.saveFailed, flow: .review, error: offline).resolve(try ko()), "저장하지 못해 이 상품을 다시 보여 드려요")
        XCTAssertEqual(FlowSaveText.notice(.saveFailed, flow: .fill, error: offline).key, "edit.notice.save.offline")
        XCTAssertEqual(FlowSaveText.notice(.saveFailed, flow: .fill, error: nil).key, "edit.notice.save.failed")
        XCTAssertEqual(FlowSaveText.notice(.changedElsewhere, flow: .review, error: nil).key, "flow.notice.review.changed")
        XCTAssertEqual(FlowSaveText.notice(.changedElsewhere, flow: .fill, error: nil).key, "edit.notice.changed.elsewhere")
        XCTAssertEqual(FlowSaveText.notice(.photoFailed, flow: .fill, error: nil).key, "edit.photo.failed")
        XCTAssertEqual(FlowSaveText.notice(.reanalyzeLimited, flow: .fill, error: limited).resolve(try ko()), "20초 뒤에 다시 분석할 수 있어요")
        XCTAssertEqual(FlowSaveText.notice(.reanalyzeFailed, flow: .fill, error: nil).key, "edit.notice.reanalyze.failed")
    }

    /// Final review M3: one C8 copy table for both platforms (Android `FlowTextTest.the_c8_copy_table_matches_ios`).
    func testC8CopyTable() throws {
        let ko = try ko()
        let offline = ClientError(kind: .network, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: nil, fields: [], reason: nil)
        let server = ClientError(kind: .server, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: nil, fields: [], reason: nil)
        let limited = ClientError(kind: .rateLimited, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: nil, fields: [], reason: nil)
        let after = ClientError(kind: .rateLimited, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: KotlinLong(value: 20), fields: [], reason: nil)
        XCTAssertEqual(FlowSaveText.notice(.saveFailed, flow: .review, error: server).resolve(ko), "저장하지 못해 이 상품을 다시 보여 드려요")
        XCTAssertEqual(FlowSaveText.notice(.saveFailed, flow: .fill, error: server).resolve(ko), "저장하지 못했어요. 다시 시도해 주세요")
        XCTAssertEqual(FlowSaveText.notice(.saveFailed, flow: .fill, error: offline).resolve(ko), "연결이 불안정해 저장하지 못했어요. 다시 저장해 주세요")
        XCTAssertEqual(FlowSaveText.notice(.reanalyzeLimited, flow: .fill, error: limited).resolve(ko), "잠시 뒤에 다시 분석할 수 있어요")
        XCTAssertEqual(FlowSaveText.notice(.reanalyzeLimited, flow: .fill, error: after).resolve(ko), "20초 뒤에 다시 분석할 수 있어요")
        XCTAssertEqual(FlowSaveText.notice(.reanalyzeFailed, flow: .fill, error: nil).resolve(ko), "다시 분석을 시작하지 못했어요")
        XCTAssertEqual(FlowSaveText.notice(.photoFailed, flow: .fill, error: nil).resolve(ko), "사진을 올리지 못했어요")
        XCTAssertEqual(EditText.notice(.reanalyzeFailed, error: nil).resolve(ko), "다시 분석을 시작하지 못했어요")
        XCTAssertEqual(EditText.notice(.actionFailed, error: nil).resolve(ko), "지우지 못했어요")
        XCTAssertEqual(DetailLine("edit.photo.unreadable").resolve(ko), "이 사진을 열 수 없어요")
        XCTAssertEqual(DetailLine("edit.photo.uploading").resolve(ko), "사진을 올리는 중")
    }

    /// Final review M2 (Android `aiLine(card)`): a field the card draft changed (`변경`) is the user's, so it leaves the AI line.
    func testAILineDropsWhatTheCardDraftChanged() {
        let keep = FlowCardDraft(category: ChangeKeep.shared, purpose: ChangeKeep.shared)
        XCTAssertEqual(FlowSaveText.aiLineKey(draft: keep, category: .ai, purpose: .ai), "flow.review.ai.both")
        let category = FlowCardDraft(category: ChangeSet<CategoryRef>(value: CategoryRef(id: "C027", name: "이어폰")), purpose: ChangeKeep.shared)
        XCTAssertEqual(FlowSaveText.aiLineKey(draft: category, category: .ai, purpose: .ai), "flow.review.ai.purpose")
        let purpose = FlowCardDraft(category: ChangeKeep.shared, purpose: ChangeClear.shared)
        XCTAssertEqual(FlowSaveText.aiLineKey(draft: purpose, category: .ai, purpose: .ai), "flow.review.ai.category")
        let both = FlowCardDraft(category: ChangeSet<CategoryRef>(value: CategoryRef(id: "C027", name: nil)), purpose: ChangeClear.shared)
        XCTAssertNil(FlowSaveText.aiLineKey(draft: both, category: .ai, purpose: .ai))
    }

    // MARK: Owner over the Fake

    @MainActor
    private func started(_ runtime: SharedRuntime, _ kind: HomeFlowTarget.Kind) async -> HomeFlowOwner {
        let owner = HomeFlowOwner(presenter: runtime.homeFlowPresenter())
        owner.startOnce(HomeFlowTarget(kind: kind, startAnchor: nil))
        await SharedTestRuntime.eventually { owner.state.phase == .active }
        return owner
    }

    @MainActor
    func testCardDraftShowsOverTheItemAndConfirmAndDeferAreCounted() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let owner = await started(runtime, .review)
        defer { owner.close() }

        // 변경 on the purpose row: only the card shows it (purpose cleared = 목적 미지정); then confirm.
        let first = try XCTUnwrap(owner.state.current)
        owner.changePurpose(nil)
        await SharedTestRuntime.eventually { owner.state.current.map { FlowSaveText.purpose($0) == nil } ?? false }
        XCTAssertEqual(FlowSaveText.category(try XCTUnwrap(owner.state.current))?.id, first.item.category.id)
        owner.confirm()
        await SharedTestRuntime.eventually { owner.state.current?.item.id != first.item.id }

        // 변경 on the category row, then defer.
        let second = try XCTUnwrap(owner.state.current)
        owner.changeCategory(id: "C026", name: "헤드폰")
        await SharedTestRuntime.eventually { owner.state.current.flatMap { FlowSaveText.category($0)?.name } == "헤드폰" }
        owner.deferCard()
        await SharedTestRuntime.eventually { owner.state.current?.item.id != second.item.id }
        owner.deferCard()

        await SharedTestRuntime.eventually(timeout: 10) { owner.state.phase == .done }
        XCTAssertEqual(owner.state.confirmed, 1)
        XCTAssertEqual(owner.state.deferred, 2)
        XCTAssertEqual(FlowSaveText.reviewSummary(confirmed: owner.state.confirmed, deferred: owner.state.deferred).resolve(try ko()), "확정 1 · 보류 2")
    }

    @MainActor
    func testAFailedDecisionBringsTheCardBackWithANotice() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let owner = await started(runtime, .review)
        defer { owner.close() }

        let first = try XCTUnwrap(owner.state.current?.item.id)
        try XCTUnwrap(runtime.debugControls()).failNextItemMutation(api: .item08, kind: .network, code: nil)
        owner.confirm()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.notice == .saveFailed && owner.state.current?.item.id == first }
        XCTAssertEqual(owner.state.confirmed, 0)
        owner.consumeNotice()
        await SharedTestRuntime.eventually { owner.state.notice == nil }
    }

    @MainActor
    func testFillSaveNeedsNameAndCategoryThenMovesOn() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let owner = await started(runtime, .fill)
        defer { owner.close() }

        let first = try XCTUnwrap(owner.state.current?.item.id)
        await SharedTestRuntime.eventually { owner.state.fill != nil }
        // Without a category the card stays and says which field.
        owner.setFillName("C8 보완 이름")
        if owner.state.fill?.category == nil {
            owner.saveFill()
            await SharedTestRuntime.eventually { owner.state.fieldErrors.contains(.category) && !owner.state.saving }
            XCTAssertEqual(owner.state.current?.item.id, first)
            XCTAssertEqual(EditText.fieldError(.category, draft: owner.state.fill), "edit.error.category.required")
        }
        owner.setFillCategory(id: "C026", name: "헤드폰")
        await SharedTestRuntime.eventually { owner.state.fill?.category?.id == "C026" && owner.state.fill?.name == "C8 보완 이름" }
        owner.saveFill()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.saved == 1 && owner.state.current?.item.id != first }
    }

    /// PR #29 review: 저장하고 다음 waits while the chosen photo is still on its way (the Presenter does not hold it
    /// yet, a save now would go without it); once the pick lands, the save carries it.
    @MainActor
    func testFillPhotoKeepsTheSaveWaitingUntilThePickLands() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let owner = await started(runtime, .fill)
        defer { owner.close() }
        await SharedTestRuntime.eventually { owner.state.fill != nil }
        let first = try XCTUnwrap(owner.state.current?.item.id)
        // A card a save would take at once: name and category filled.
        owner.setFillName("C8 사진 대기 이름")
        owner.setFillCategory(id: "C026", name: "헤드폰")
        await SharedTestRuntime.eventually { owner.state.fill?.category?.id == "C026" && owner.state.fill?.name == "C8 사진 대기 이름" }

        // Chosen, not yet loaded: the save is ignored (no request, the card stays).
        let id = try XCTUnwrap(owner.beginFillPick())
        XCTAssertTrue(owner.photoBusy)
        owner.saveFill()
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertFalse(owner.state.saving)
        XCTAssertEqual(owner.state.saved, 0)
        XCTAssertEqual(owner.state.current?.item.id, first)

        // The first upload fails, 다시 시도 lands it.
        try XCTUnwrap(runtime.debugControls()).failNextItemMutation(api: .media01, kind: .network, code: nil)
        let picked = await owner.pickFillPhoto(data: try XCTUnwrap(Self.photo()), id: id)
        XCTAssertTrue(picked)
        XCTAssertNotNil(owner.pickedPreview)
        await SharedTestRuntime.eventually(timeout: 10) {
            DetailPhotoLayer.of(owner.state.fill?.photo, encoding: owner.photoBusy) == .failed
        }
        owner.retryFillPhoto()
        await SharedTestRuntime.eventually(timeout: 10) {
            DetailPhotoLayer.of(owner.state.fill?.photo, encoding: owner.photoBusy) == .ready
        }
        let mediaId = try XCTUnwrap((owner.state.fill?.photo as? PhotoDraftPicked)?.mediaId)
        XCTAssertFalse(owner.photoBusy)

        // Landed: the save goes, with the photo.
        owner.saveFill()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.saved == 1 && owner.state.current?.item.id != first }
        let detail = ItemDetailPresenterOwner(runtime: runtime)
        defer { detail.close() }
        detail.load(id: first)
        await SharedTestRuntime.eventually(timeout: 10) { detail.item?.id == first && !detail.loading }
        XCTAssertEqual(detail.item?.product.imageMediaId, mediaId)
        XCTAssertFalse(owner.photoBusy)
        XCTAssertNil(owner.pickedPreview)
    }

    /// Final review I-1: the pick starts when the photo is chosen (before its file loads), so 저장하고 다음 and
    /// 다시 분석하기 wait through the iCloud download too; a chosen file that never arrives ends the wait.
    @MainActor
    func testFillPickWaitsFromTheChoiceAndAFailedLoadEndsIt() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let owner = await started(runtime, .fill)
        defer { owner.close() }
        await SharedTestRuntime.eventually { owner.state.fill != nil }

        let id = try XCTUnwrap(owner.beginFillPick())
        XCTAssertTrue(owner.photoBusy)
        XCTAssertTrue(EditText.photoOnItsWay(owner.state.fill?.photo, pickBusy: owner.photoBusy))
        let readable = await owner.pickFillPhoto(data: nil, id: id)
        XCTAssertFalse(readable)
        XCTAssertFalse(owner.photoBusy)
        XCTAssertEqual(owner.photoDropNotices, 0)
    }

    /// Final review I-1: a pick that meets 다시 분석 is never stuck nor lost silently: either the Presenter took it
    /// (the draft holds it) or the owner says it was not applied. (The Fake answers fast, so either can happen.)
    @MainActor
    func testAPickArrivingDuringReanalysisIsDroppedWithANotice() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let probe = await started(runtime, .fill)
        let target = try XCTUnwrap(probe.state.current?.item)
        probe.close()
        _ = try await XCTUnwrap(runtime.debugControls()).makeReanalyzable(itemId: target.id)
        let owner = await started(runtime, .fill)
        defer { owner.close() }
        await SharedTestRuntime.eventually { owner.state.current?.item.id == target.id && owner.state.fill != nil }

        // The file was chosen; 다시 분석 then started (it fails offline, so the card stays).
        let id = try XCTUnwrap(owner.beginFillPick())
        try XCTUnwrap(runtime.debugControls()).failNextItemMutation(api: .item06, kind: .network, code: nil)
        owner.reanalyze()
        await SharedTestRuntime.eventually { owner.state.reanalyzing || owner.state.notice != nil }
        _ = await owner.pickFillPhoto(data: try XCTUnwrap(Self.photo()), id: id)
        await SharedTestRuntime.eventually(timeout: 10) { !owner.state.reanalyzing && !owner.photoBusy }
        XCTAssertFalse(owner.photoBusy)
        let landed = owner.state.fill?.photo is PhotoDraftPicked
        XCTAssertTrue(landed != (owner.photoDropNotices == 1), "landed \(landed), notices \(owner.photoDropNotices)")
        XCTAssertEqual(owner.state.current?.item.id, target.id)
    }

    @MainActor
    func testReanalyzeShowsOnlyWhenAllowedAndMovesOn() async throws {
        let runtime = await SharedTestRuntime.readyDebug()
        defer { runtime.close() }
        let probe = await started(runtime, .fill)
        let target = try XCTUnwrap(probe.state.current?.item)
        probe.close()
        _ = try await XCTUnwrap(runtime.debugControls()).makeReanalyzable(itemId: target.id)

        let owner = await started(runtime, .fill)
        defer { owner.close() }
        await SharedTestRuntime.eventually { owner.state.current?.item.id == target.id }
        XCTAssertTrue(owner.state.current?.item.allowedActions.contains(.reanalyze) ?? false)
        owner.reanalyze()
        await SharedTestRuntime.eventually(timeout: 10) { owner.state.reanalyzed == 1 && owner.state.current?.item.id != target.id }
    }

    private static func photo() -> Data? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: 64, height: 48, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.setFillColor(CGColor(srgbRed: 0.3, green: 0.5, blue: 0.4, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: 64, height: 48))
        guard let image = ctx.makeImage() else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, nil)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }
}
