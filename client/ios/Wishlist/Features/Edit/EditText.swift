import Foundation
import Shared

/// Which face the detail shows (C8): a ready item's view (FProductDetail) or its in-place edit
/// (FProductEdit); an incomplete item's fill view (FProductFill) or fill edit (FProductFillEdit).
/// Processing and gone items never edit.
enum DetailEditMode: Equatable {
    case view, edit, fill, fillEdit

    static func of(kind: DetailKind?, editing: Bool) -> DetailEditMode {
        switch kind {
        case .incomplete: editing ? .fillEdit : .fill
        case .ready: editing ? .edit : .view
        default: .view
        }
    }

    var editing: Bool { self == .edit || self == .fillEdit }
}

/// The ⋯ menu's actions.
enum DetailMenuAction: Equatable {
    case edit, delete
}

/// What the photo slot shows over the photo while editing.
enum DetailPhotoLayer: Equatable {
    /// The item's own photo (nothing over it).
    case none
    /// The picked photo's local preview, still encoding, preparing or uploading (spinner).
    case busy
    /// The picked photo's local preview, ready to save.
    case ready
    /// The upload failed: "사진을 올리지 못했어요" with 다시 시도 / 되돌리기.
    case failed
    /// `고른 사진 빼기`: the user photo goes away on save (placeholder).
    case removed

    static func of(_ photo: PhotoDraft?, encoding: Bool) -> DetailPhotoLayer {
        if encoding { return .busy }
        guard let photo else { return .none }
        switch onEnum(of: photo) {
        case .keep: return .none
        case .removed: return .removed
        case .picked(let picked):
            switch picked.status {
            case .preparing, .uploading: return .busy
            case .ready: return .ready
            case .failed: return .failed
            }
        }
    }

    /// The local preview is drawn instead of the item's photo.
    var showsPreview: Bool { self == .busy || self == .ready || self == .failed }
}

/// C8 detail copy and rules for the platform (pure; Android `EditText`). The shared code decides
/// commands, validation and notices; this only maps them to string keys.
enum EditText {
    /// ⋯: a processing item offers 삭제 only; otherwise 편집 (EDIT, or MANUAL_COMPLETE for an incomplete
    /// item: both open the same in-place edit) and 삭제, each when the server allows it.
    static func menuActions(allowed: Set<ItemAction>, kind: DetailKind) -> [DetailMenuAction] {
        var actions: [DetailMenuAction] = []
        switch kind {
        case .gone: return []
        case .processing: break
        case .ready, .incomplete:
            if allowed.contains(.edit) || (kind == .incomplete && allowed.contains(.manualComplete)) { actions.append(.edit) }
        }
        if allowed.contains(.delete) { actions.append(.delete) }
        return actions
    }

    /// The brief notice line for a Presenter notice (`retryAfterSeconds` for 429), as Android `EditText.notice`.
    /// A SAVE_FAILED that ended editing (`editing` false, STATE conflict) is "지금은 편집할 수 없어요"; one whose
    /// draft is still open (the 409 re-read failed) is a plain save failure. An ACTION_FAILED before the user
    /// pressed 삭제 (`deleteConfirmed` false) is the deletion-impact read (ITEM-03) failing.
    static func notice(_ kind: DetailNoticeKind, error: ClientError?, editing: Bool = false, deleteConfirmed: Bool = true) -> DetailLine {
        switch kind {
        case .saveFailed:
            if !editing, error?.code == "WISHLIST_ITEM_STATE_CONFLICT" { return DetailLine("edit.notice.not.editable") }
            if error?.kind == .network || error?.kind == .timeout { return DetailLine("edit.notice.save.offline") }
            return DetailLine("edit.notice.save.failed")
        case .changedElsewhere: return DetailLine("edit.notice.changed.elsewhere")
        case .photoFailed: return DetailLine("edit.photo.failed")
        case .reanalyzeLimited:
            if let seconds = error?.retryAfterSeconds?.int64Value, seconds > 0 {
                return DetailLine("edit.notice.reanalyze.limited.after", [.int(Int32(clamping: seconds))])
            }
            return DetailLine("edit.notice.reanalyze.limited")
        case .reanalyzeFailed: return DetailLine("edit.notice.reanalyze.failed")
        case .actionFailed: return DetailLine(deleteConfirmed ? "edit.notice.delete.failed" : "edit.notice.delete.impact.failed")
        }
    }

    /// A picked photo still on its way (loading or encoding on the device, sent and not in the draft yet, or
    /// PREPARING/UPLOADING): `다시 분석하기` waits (final review I-1).
    static func photoOnItsWay(_ photo: PhotoDraft?, pickBusy: Bool) -> Bool {
        DetailPhotoLayer.of(photo, encoding: pickBusy) == .busy
    }

    /// The line under a marked field. Name: empty or breaking the text rule; category: none chosen or no
    /// longer available.
    static func fieldError(_ field: DraftField, draft: ItemDraft?) -> String {
        switch field {
        case .name: isBlank(draft?.name) ? "edit.error.name.required" : "edit.error.text"
        case .brand: "edit.error.text"
        case .category: draft?.category == nil ? "edit.error.category.required" : "edit.error.category.unavailable"
        case .purpose: "edit.error.purpose.unavailable"
        case .photo: "edit.error.photo.unavailable"
        }
    }

    /// The delete confirmation's bullets: "‘{purpose}’ 후보에서 빠져요" (only with a purpose), "되돌릴 수 없어요".
    static func deleteBullets(purpose: String?) -> [DetailLine] {
        var lines: [DetailLine] = []
        if let purpose { lines.append(DetailLine("edit.delete.line.purpose", [.string(purpose)])) }
        lines.append(DetailLine("local.delete.line.irreversible"))
        return lines
    }

    /// The `?` help: with a purpose, how many candidates stay (none left: its own first sentence) and that
    /// the purpose and archives stay; without one, that nothing else changes.
    /// Without a purpose the wording follows the board: FProductProcessing "아직 목적에 연결되지 않은 …",
    /// FProductDetail/Fill "목적에 연결되지 않은 …" (review M6).
    static func deleteHelp(purpose: String?, remaining: Int32, processing: Bool = false) -> [DetailLine] {
        guard purpose != nil else { return [DetailLine(processing ? "edit.delete.help.no.purpose" : "edit.delete.help.no.purpose.item")] }
        return [
            remaining > 0 ? DetailLine("edit.delete.help.remaining", [.int(remaining)]) : DetailLine("edit.delete.help.none.left"),
            DetailLine("edit.delete.help.purpose.stays"),
            DetailLine("edit.delete.help.archive"),
        ]
    }

    /// The help sentence shown in bold (the last candidate: "마지막 후보를 지워도 목적은 남아요").
    static func deleteHelpEmphasis(purpose: String?, remaining: Int32) -> Int? {
        purpose != nil && remaining == 0 ? 1 : nil
    }

    /// The dialog's item row: "브랜드 이름" (the name alone when it has no brand or already starts with it),
    /// "분석 중 · host" while processing, else the host.
    static func deleteTarget(brand: String?, name: String?, host: String, processing: Bool) -> DetailLine {
        if processing { return DetailLine("edit.delete.target.processing", [.string(host)]) }
        guard let name = name?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty else {
            return DetailLine("edit.literal", [.string(host)])
        }
        // A name that already starts with the brand (extracted titles often do) is not prefixed again.
        guard let brand = brand?.trimmingCharacters(in: .whitespacesAndNewlines), !brand.isEmpty, !name.hasPrefix(brand) else {
            return DetailLine("edit.literal", [.string(name)])
        }
        return DetailLine("edit.literal", [.string("\(brand) \(name)")])
    }

    private static func isBlank(_ text: String?) -> Bool {
        (text ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}

/// The 200 code point limit of the draft's name and brand (the board's max 200). It is applied to committed text
/// only: while the IME composes (marked text) nothing is cut, like `WLInput` (C5; PR #29 review).
enum DraftTextLimit {
    /// The text to show instead of `text`, or nil to keep it.
    static func limited(_ text: String, composing: Bool) -> String? {
        guard !composing else { return nil }
        let limited = WLInput.truncate(text, maxLength: Int(ItemDraftRules.shared.TEXT_LIMIT), unit: .codePoint)
        return limited == text ? nil : limited
    }
}

/// Keeps an in-place text field and its draft value apart while intents are on their way: the field shows
/// what is typed, and takes a draft value only when it did not come from this field (a 409 or refresh
/// rebase, the first draft). Values the field sent are remembered until the draft catches up with the text.
struct DraftTextSync {
    private var sent: [String] = []

    /// The user typed `value` (it is sent to the Presenter).
    mutating func typed(_ value: String) {
        sent.append(value)
        if sent.count > 64 { sent.removeFirst(sent.count - 64) }
    }

    /// The value the field should now show for a new draft value, or nil to keep the typed text.
    mutating func incoming(_ draft: String, text: String) -> String? {
        if draft == text {
            sent.removeAll()
            return nil
        }
        if sent.contains(draft) { return nil }
        sent.removeAll()
        return draft
    }
}

/// The platform half of a photo pick, before the Presenter knows it: encoding on the device, then
/// `pickPhoto` sent until the draft shows a pick token newer than the one before (review I1). While it is
/// `busy`, 저장 and 사진 변경 wait, so a save never runs without the photo the user sees uploading.
struct PhotoPickTracker: Equatable {
    struct Pending: Equatable {
        let id: Int
        /// The draft's pick token when this pick began (nil: no pick in the draft).
        let baseToken: Int64?
        var sent = false
        var sawSaving = false
    }

    /// How a state update ended the pending pick.
    enum Outcome: Equatable {
        /// Still waiting (or nothing pending).
        case none
        /// The draft now holds this pick.
        case landed
        /// The edit ended; the pick is gone with it.
        case ended
        /// A save ran and ended without this pick (the Presenter refused it): the user is told.
        case dropped
    }

    private(set) var pending: Pending?
    private var lastId = 0

    var busy: Bool { pending != nil }

    /// A pick starts encoding over the draft's current pick token. A newer begin replaces an older one.
    mutating func begin(currentToken: Int64?) -> Int {
        lastId += 1
        pending = Pending(id: lastId, baseToken: currentToken)
        return lastId
    }

    /// `pickPhoto` was sent for pick `id`; false when that pick is no longer the pending one.
    mutating func sent(_ id: Int) -> Bool {
        guard pending?.id == id else { return false }
        pending?.sent = true
        return true
    }

    /// Encoding failed or the pick was given up before sending.
    mutating func cancel(_ id: Int) {
        if pending?.id == id { pending = nil }
    }

    /// One Presenter state: `editing` (a draft is open), the draft's pick token, `saving`, `reanalyzing`. A sent
    /// pick the draft does not show is dropped once 다시 분석 runs or a save ends without it (the Presenter refuses
    /// picks while busy; final review I-1).
    mutating func observe(editing: Bool, token: Int64?, saving: Bool, reanalyzing: Bool = false) -> Outcome {
        guard var p = pending else { return .none }
        guard editing else {
            pending = nil
            return .ended
        }
        guard p.sent else { return .none }
        if let token, token != p.baseToken {
            pending = nil
            return .landed
        }
        if reanalyzing {
            pending = nil
            return .dropped
        }
        if saving {
            p.sawSaving = true
            pending = p
            return .none
        }
        if p.sawSaving {
            pending = nil
            return .dropped
        }
        return .none
    }
}

/// The preview of each pick the draft held in this edit, by pick token. KMP `DraftPhotoUploads` gives every pick
/// and every 다시 시도 a new token; 되돌리기 puts back the earlier pick (its token goes back). So a token seen before
/// shows its preview again, and a new token without a new pick (다시 시도: the same bytes) keeps the shown one.
/// Call only while no pick is pending (`PhotoPickTracker.busy` false). Same rules as Android `PickedPreviews`.
struct PickedPreviews<Image> {
    private var byToken: [Int64: Image] = [:]
    private var shownToken: Int64?

    /// The draft's pick token now (nil: no pick) and the preview shown; returns the preview to show (nil without a pick).
    mutating func follow(token: Int64?, shown: Image?) -> Image? {
        guard let token else {
            // A pick from before a Keep or Remove never comes back: 되돌리기 returns to the photo before the latest pick.
            byToken = [:]
            shownToken = nil
            return nil
        }
        guard token != shownToken else { return shown }
        shownToken = token
        if let earlier = byToken[token] { return earlier }
        if let shown { byToken[token] = shown }
        return shown
    }
}
