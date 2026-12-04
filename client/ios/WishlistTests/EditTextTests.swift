import Shared
import XCTest
@testable import Wishlist

/// C8 detail rules on the platform side: mode, ⋯ actions, photo layer, notice and field copy, delete copy,
/// and the text field / draft sync.
final class EditTextTests: XCTestCase {
    private var ko: Bundle { HomeRowText.bundle(for: "ko") ?? .main }

    func testModeFollowsKindAndDraft() {
        XCTAssertEqual(DetailEditMode.of(kind: .ready, editing: false), .view)
        XCTAssertEqual(DetailEditMode.of(kind: .ready, editing: true), .edit)
        XCTAssertEqual(DetailEditMode.of(kind: .incomplete, editing: false), .fill)
        XCTAssertEqual(DetailEditMode.of(kind: .incomplete, editing: true), .fillEdit)
        XCTAssertEqual(DetailEditMode.of(kind: .processing, editing: true), .view)
        XCTAssertEqual(DetailEditMode.of(kind: nil, editing: true), .view)
    }

    func testMenuOffersOnlyWhatTheServerAllows() {
        XCTAssertEqual(EditText.menuActions(allowed: [.edit, .delete, .reanalyze], kind: .ready), [.edit, .delete])
        XCTAssertEqual(EditText.menuActions(allowed: [.delete], kind: .ready), [.delete])
        // Processing: 삭제 only, even if EDIT came along.
        XCTAssertEqual(EditText.menuActions(allowed: [.edit, .delete], kind: .processing), [.delete])
        // An incomplete item that only allows manual completion still opens the same edit.
        XCTAssertEqual(EditText.menuActions(allowed: [.manualComplete, .delete], kind: .incomplete), [.edit, .delete])
        XCTAssertEqual(EditText.menuActions(allowed: [.manualComplete], kind: .ready), [])
        XCTAssertEqual(EditText.menuActions(allowed: [.edit, .delete], kind: .gone), [])
    }

    func testPhotoLayerFollowsThePickStatus() {
        XCTAssertEqual(DetailPhotoLayer.of(nil, encoding: false), .none)
        XCTAssertEqual(DetailPhotoLayer.of(PhotoDraftKeep.shared, encoding: false), .none)
        XCTAssertEqual(DetailPhotoLayer.of(PhotoDraftKeep.shared, encoding: true), .busy)
        XCTAssertEqual(DetailPhotoLayer.of(PhotoDraftRemoved.shared, encoding: false), .removed)
        func picked(_ status: PhotoUploadStatus) -> PhotoDraft { PhotoDraftPicked(token: 1, status: status, mediaId: nil, error: nil) }
        XCTAssertEqual(DetailPhotoLayer.of(picked(.preparing), encoding: false), .busy)
        XCTAssertEqual(DetailPhotoLayer.of(picked(.uploading), encoding: false), .busy)
        XCTAssertEqual(DetailPhotoLayer.of(picked(.ready), encoding: false), .ready)
        XCTAssertEqual(DetailPhotoLayer.of(picked(.failed), encoding: false), .failed)
        XCTAssertTrue(DetailPhotoLayer.failed.showsPreview)
        XCTAssertFalse(DetailPhotoLayer.removed.showsPreview)
    }

    func testNoticeCopy() {
        let conflict = ClientError(kind: .conflict, code: "WISHLIST_ITEM_STATE_CONFLICT", requestId: nil, currentVersion: nil, retryAfterSeconds: nil, fields: [], reason: nil)
        let offline = ClientError(kind: .network, code: nil, requestId: nil, currentVersion: nil, retryAfterSeconds: nil, fields: [], reason: nil)
        let limited = ClientError(kind: .rateLimited, code: "WISHLIST_ITEM_REANALYSIS_RATE_LIMITED", requestId: nil, currentVersion: nil,
                                  retryAfterSeconds: KotlinLong(value: 30), fields: [], reason: nil)
        XCTAssertEqual(EditText.notice(.saveFailed, error: conflict).resolve(ko), "지금은 편집할 수 없어요")
        XCTAssertEqual(EditText.notice(.saveFailed, error: offline).key, "edit.notice.save.offline")
        XCTAssertEqual(EditText.notice(.saveFailed, error: nil).key, "edit.notice.save.failed")
        XCTAssertEqual(EditText.notice(.saveFailed, error: offline).resolve(ko), "연결이 불안정해 저장하지 못했어요. 다시 저장해 주세요")
        XCTAssertEqual(EditText.notice(.saveFailed, error: nil).resolve(ko), "저장하지 못했어요. 다시 시도해 주세요")
        XCTAssertEqual(EditText.notice(.reanalyzeLimited, error: nil).resolve(ko), "잠시 뒤에 다시 분석할 수 있어요")
        XCTAssertEqual(EditText.notice(.actionFailed, error: nil).resolve(ko), "지우지 못했어요")
        XCTAssertEqual(EditText.notice(.changedElsewhere, error: nil).resolve(ko), "다른 곳에서 바뀐 내용을 불러왔어요. 확인한 뒤 다시 저장해 주세요")
        XCTAssertEqual(EditText.notice(.photoFailed, error: nil).resolve(ko), "사진을 올리지 못했어요")
        XCTAssertEqual(EditText.notice(.reanalyzeLimited, error: limited).resolve(ko), "30초 뒤에 다시 분석할 수 있어요")
        XCTAssertEqual(EditText.notice(.reanalyzeLimited, error: nil).key, "edit.notice.reanalyze.limited")
        XCTAssertEqual(EditText.notice(.reanalyzeFailed, error: nil).resolve(ko), "다시 분석을 시작하지 못했어요")
        XCTAssertEqual(EditText.notice(.actionFailed, error: nil).key, "edit.notice.delete.failed")
        // Android parity: a STATE 409 whose re-read failed keeps the draft, so it is a plain save failure.
        XCTAssertEqual(EditText.notice(.saveFailed, error: conflict, editing: true).key, "edit.notice.save.failed")
        // The impact read (ITEM-03) failing before 삭제 was pressed is not a failed delete.
        XCTAssertEqual(EditText.notice(.actionFailed, error: offline, deleteConfirmed: false).resolve(ko), "삭제 정보를 불러오지 못했어요")
        XCTAssertEqual(EditText.notice(.actionFailed, error: offline, deleteConfirmed: true).resolve(ko), "지우지 못했어요")
    }

    func testFieldErrorTellsMissingFromInvalid() {
        let empty = ItemDraft(name: "  ", brand: "", category: nil, purpose: nil, photo: PhotoDraftKeep.shared)
        let filled = ItemDraft(name: "a\nb", brand: "", category: CategoryRef(id: "C1", name: "헤드폰"), purpose: nil, photo: PhotoDraftKeep.shared)
        XCTAssertEqual(EditText.fieldError(.name, draft: empty), "edit.error.name.required")
        XCTAssertEqual(EditText.fieldError(.name, draft: filled), "edit.error.text")
        XCTAssertEqual(EditText.fieldError(.category, draft: empty), "edit.error.category.required")
        XCTAssertEqual(EditText.fieldError(.category, draft: filled), "edit.error.category.unavailable")
        XCTAssertEqual(EditText.fieldError(.photo, draft: filled), "edit.error.photo.unavailable")
    }

    func testDeleteCopyFollowsTheImpact() {
        XCTAssertEqual(EditText.deleteBullets(purpose: "출퇴근 헤드폰").map { $0.resolve(ko) }, ["‘출퇴근 헤드폰’ 후보에서 빠져요", "되돌릴 수 없어요"])
        XCTAssertEqual(EditText.deleteBullets(purpose: nil).map { $0.resolve(ko) }, ["되돌릴 수 없어요"])
        XCTAssertEqual(EditText.deleteHelp(purpose: "출퇴근 헤드폰", remaining: 4).map { $0.resolve(ko) }.joined(separator: " "),
                       "삭제 뒤 이 목적에는 후보 4개가 남아요. 마지막 후보를 지워도 목적은 남아요. 이미 아카이브한 기록은 바뀌지 않아요.")
        XCTAssertNil(EditText.deleteHelpEmphasis(purpose: "출퇴근 헤드폰", remaining: 4))
        // The last candidate: its own first sentence, and the purpose-stays sentence is the emphasis.
        let last = EditText.deleteHelp(purpose: "출퇴근 헤드폰", remaining: 0).map { $0.resolve(ko) }
        XCTAssertEqual(last.first, "삭제 뒤 이 목적에는 남는 후보가 없어요.")
        XCTAssertEqual(EditText.deleteHelpEmphasis(purpose: "출퇴근 헤드폰", remaining: 0).map { last[$0] }, "마지막 후보를 지워도 목적은 남아요.")
        XCTAssertEqual(EditText.deleteHelp(purpose: nil, remaining: 0, processing: true).map { $0.resolve(ko) }, ["아직 목적에 연결되지 않은 상품이라 다른 곳은 바뀌지 않아요."])
        XCTAssertEqual(EditText.deleteHelp(purpose: nil, remaining: 0).map { $0.resolve(ko) }, ["목적에 연결되지 않은 상품이라 다른 곳은 바뀌지 않아요."])
    }

    func testDeleteTargetLine() {
        XCTAssertEqual(EditText.deleteTarget(brand: "소니", name: "WH-1000XM6", host: "a.com", processing: false).resolve(ko), "소니 WH-1000XM6")
        XCTAssertEqual(EditText.deleteTarget(brand: nil, name: "WH-1000XM6", host: "a.com", processing: false).resolve(ko), "WH-1000XM6")
        XCTAssertEqual(EditText.deleteTarget(brand: "소니", name: "소니 WH-1000XM6", host: "a.com", processing: false).resolve(ko), "소니 WH-1000XM6")
        XCTAssertEqual(EditText.deleteTarget(brand: "소니", name: " ", host: "a.com", processing: false).resolve(ko), "a.com")
        XCTAssertEqual(EditText.deleteTarget(brand: nil, name: nil, host: "29cm.co.kr", processing: true).resolve(ko), "분석 중 · 29cm.co.kr")
    }

    func testDraftTextSyncKeepsTypingAndTakesOutsideValues() {
        var sync = DraftTextSync()
        // The first draft fills the empty field.
        XCTAssertEqual(sync.incoming("WH-1000XM6", text: ""), "WH-1000XM6")
        // Typing ahead of the lane: older echoes never replace the text.
        sync.typed("WH-1000XM6 ")
        sync.typed("WH-1000XM6 B")
        XCTAssertNil(sync.incoming("WH-1000XM6 ", text: "WH-1000XM6 B"))
        XCTAssertNil(sync.incoming("WH-1000XM6 B", text: "WH-1000XM6 B"))
        // A rebase from elsewhere (409, refresh) is taken.
        XCTAssertEqual(sync.incoming("WH-1000XM7", text: "WH-1000XM6 B"), "WH-1000XM7")
    }

    /// PR #29 review: the name field's 200 code point limit waits for the IME composition (marked text) to end.
    func testDraftTextLimitWaitsForTheComposition() {
        let full = String(repeating: "가", count: 199)
        XCTAssertNil(DraftTextLimit.limited(full + "かんじ", composing: true))
        XCTAssertEqual(DraftTextLimit.limited(full + "漢字", composing: false), full + "漢")
        XCTAssertNil(DraftTextLimit.limited(full + "漢", composing: false))
        XCTAssertNil(DraftTextLimit.limited("이름", composing: false))
    }

    func testPhotoMemoryKeyIsTheImageKeyWhenThereIsOne() throws {
        let signed = try XCTUnwrap(URL(string: "https://media.example/display/m1?sig=a"))
        let resigned = try XCTUnwrap(URL(string: "https://media.example/display/m1?sig=b"))
        let box = CGSize(width: 100, height: 50)
        let a = RemoteImageLoader.frameKey(signed, frame: box, scale: 3, fill: false, cacheKey: "media:m1")
        let b = RemoteImageLoader.frameKey(resigned, frame: box, scale: 3, fill: false, cacheKey: "media:m1")
        XCTAssertEqual(a, "media:m1#300x150#fit")
        XCTAssertEqual(a, b)
        // Without a key (or an empty one) the address names the entry, as before C8.
        XCTAssertEqual(RemoteImageLoader.frameKey(signed, frame: box, scale: 3, fill: true), "\(signed.absoluteString)#300x150#fill")
        XCTAssertEqual(RemoteImageLoader.frameKey(signed, frame: box, scale: 3, fill: true, cacheKey: ""), "\(signed.absoluteString)#300x150#fill")
        XCTAssertNil(RemoteImageLoader.frameKey(signed, frame: .zero, scale: 3, fill: true, cacheKey: "media:m1"))
    }

    func testPickStaysBusyUntilItsOwnTokenLands() {
        var tracker = PhotoPickTracker()
        XCTAssertFalse(tracker.busy)
        // Encoding over an older pick (token 4): busy, and an update still showing token 4 changes nothing.
        let id = tracker.begin(currentToken: 4)
        XCTAssertTrue(tracker.busy)
        XCTAssertEqual(tracker.observe(editing: true, token: 4, saving: false), .none)
        XCTAssertTrue(tracker.sent(id))
        XCTAssertEqual(tracker.observe(editing: true, token: 4, saving: false), .none)
        XCTAssertTrue(tracker.busy)
        // The newer token is this pick.
        XCTAssertEqual(tracker.observe(editing: true, token: 5, saving: false), .landed)
        XCTAssertFalse(tracker.busy)
    }

    // Code review: 되돌리기 after a failed second pick puts the first (READY) pick back; its preview must come back too.
    func testPreviewFollowsARevertToAnEarlierPickAndARetryKeepsIt() {
        var previews = PickedPreviews<String>()
        XCTAssertEqual(previews.follow(token: 1, shown: "A"), "A") // pick A landed
        XCTAssertEqual(previews.follow(token: 2, shown: "B"), "B") // pick B landed, then failed
        XCTAssertEqual(previews.follow(token: 3, shown: "B"), "B") // 다시 시도: a new token for the same bytes
        XCTAssertEqual(previews.follow(token: 1, shown: "B"), "A") // 되돌리기: the draft holds pick A again
        XCTAssertEqual(previews.follow(token: 1, shown: "A"), "A")
        XCTAssertNil(previews.follow(token: nil, shown: "A")) // Keep / Remove / edit ended: no preview
        XCTAssertEqual(previews.follow(token: 1, shown: "C"), "C") // forgotten: not an older edit's preview
    }

    func testPickEndsWithTheEditOrAnEncodeFailure() {
        var tracker = PhotoPickTracker()
        _ = tracker.begin(currentToken: nil)
        XCTAssertEqual(tracker.observe(editing: false, token: nil, saving: false), .ended)
        XCTAssertFalse(tracker.busy)

        let id = tracker.begin(currentToken: nil)
        tracker.cancel(id + 1) // another pick's cancel is ignored
        XCTAssertTrue(tracker.busy)
        tracker.cancel(id)
        XCTAssertFalse(tracker.busy)
        XCTAssertFalse(tracker.sent(id))
    }

    func testANewerPickReplacesAnOlderOne() {
        var tracker = PhotoPickTracker()
        let first = tracker.begin(currentToken: nil)
        let second = tracker.begin(currentToken: nil)
        XCTAssertFalse(tracker.sent(first))
        XCTAssertTrue(tracker.sent(second))
    }

    func testASaveThatRanWithoutThePickDropsIt() {
        var tracker = PhotoPickTracker()
        let id = tracker.begin(currentToken: nil)
        XCTAssertTrue(tracker.sent(id))
        // The Presenter was saving and refused the pick; the save failed and kept the draft (no token).
        XCTAssertEqual(tracker.observe(editing: true, token: nil, saving: true), .none)
        XCTAssertTrue(tracker.busy)
        XCTAssertEqual(tracker.observe(editing: true, token: nil, saving: false), .dropped)
        XCTAssertFalse(tracker.busy)
    }

    /// Final review I-1: 다시 분석 starting while a sent pick is not in the draft means the Presenter refused it.
    func testReanalysisStartingWithoutTheSentPickDropsIt() {
        var tracker = PhotoPickTracker()
        let id = tracker.begin(currentToken: 2)
        // Not sent yet (the file is still loading or encoding): nothing is decided.
        XCTAssertEqual(tracker.observe(editing: true, token: 2, saving: false, reanalyzing: true), .none)
        XCTAssertTrue(tracker.sent(id))
        XCTAssertEqual(tracker.observe(editing: true, token: 2, saving: false, reanalyzing: true), .dropped)
        XCTAssertFalse(tracker.busy)
    }

    func testAPickThatLandsDuringReanalysisIsNotDropped() {
        var tracker = PhotoPickTracker()
        let id = tracker.begin(currentToken: nil)
        XCTAssertTrue(tracker.sent(id))
        XCTAssertEqual(tracker.observe(editing: true, token: 1, saving: false, reanalyzing: true), .landed)
    }

    /// Final review I-1: 다시 분석하기 waits while a picked photo is on its way (loading, encoding, sent, preparing, uploading).
    func testReanalysisWaitsWhileAPhotoIsOnItsWay() {
        func picked(_ status: PhotoUploadStatus) -> PhotoDraft { PhotoDraftPicked(token: 1, status: status, mediaId: nil, error: nil) }
        XCTAssertTrue(EditText.photoOnItsWay(nil, pickBusy: true))
        XCTAssertTrue(EditText.photoOnItsWay(picked(.preparing), pickBusy: false))
        XCTAssertTrue(EditText.photoOnItsWay(picked(.uploading), pickBusy: false))
        XCTAssertFalse(EditText.photoOnItsWay(picked(.ready), pickBusy: false))
        XCTAssertFalse(EditText.photoOnItsWay(picked(.failed), pickBusy: false))
        XCTAssertFalse(EditText.photoOnItsWay(PhotoDraftKeep.shared, pickBusy: false))
        XCTAssertFalse(EditText.photoOnItsWay(nil, pickBusy: false))
    }
}
