import Foundation
import Shared

/// C8 continuous-processing wording and card values (pure; Android `FlowSaveText`). The shared code decides
/// commands, counts and notices; this only maps them for display.
enum FlowSaveText {
    enum Flow { case review, fill }

    /// Review summary `확정 n · 보류 n` (board copy; both parts even when zero). Counts are successes only.
    static func reviewSummary(confirmed: Int32, deferred: Int32) -> DetailLine {
        DetailLine("flow.summary.review", [.int(confirmed), .int(deferred)])
    }

    /// Fill summary `저장 n · 건너뜀 n`, plus ` · 다시 분석 n` when something was sent to analysis again.
    static func fillSummary(saved: Int32, skipped: Int32, reanalyzed: Int32) -> DetailLine {
        reanalyzed > 0
            ? DetailLine("flow.summary.fill.reanalyzed", [.int(saved), .int(skipped), .int(reanalyzed)])
            : DetailLine("flow.summary.fill", [.int(saved), .int(skipped)])
    }

    /// `phase == LOADING && current == nil && passed > 0`: the last thrown decisions are still saving
    /// (Task 4 ruling), not the first load.
    static func savingLastDecisions(phase: HomeFlowPhase, hasCurrent: Bool, passed: Int32) -> Bool {
        phase == .loading && !hasCurrent && passed > 0
    }

    /// The brief line for a flow notice. Review: a failed save brought the card back to the front; a 409
    /// brought the latest values back (the card's draft kept). Fill: the detail's edit wording.
    static func notice(_ notice: FlowNotice, flow: Flow, error: ClientError?) -> DetailLine {
        switch notice {
        case .saveFailed:
            if flow == .review { return DetailLine("flow.notice.review.save.failed") }
            if error?.kind == .network || error?.kind == .timeout { return DetailLine("edit.notice.save.offline") }
            return DetailLine("edit.notice.save.failed")
        case .changedElsewhere:
            return DetailLine(flow == .review ? "flow.notice.review.changed" : "edit.notice.changed.elsewhere")
        case .photoFailed: return DetailLine("edit.photo.failed")
        case .reanalyzeLimited: return EditText.notice(.reanalyzeLimited, error: error)
        case .reanalyzeFailed: return DetailLine("edit.notice.reanalyze.failed")
        }
    }

    /// The card's AI line (Android `HomeFlowText.aiLine(card)`): a field the card draft changed (`변경`) is the
    /// user's now, so it leaves the line (final review M2).
    static func aiLineKey(_ card: HomeFlowCard) -> String? {
        aiLineKey(draft: card.draft, category: card.item.category.source, purpose: card.item.purpose.source)
    }

    static func aiLineKey(draft: FlowCardDraft, category: ValueSource?, purpose: ValueSource) -> String? {
        let categoryChanged = if case .set = onEnum(of: draft.category) { true } else { false }
        let purposeKept = if case .keep = onEnum(of: draft.purpose) { true } else { false }
        return HomeTodoText.aiLineKey(category: categoryChanged ? .user : category, purpose: purposeKept ? purpose : .user)
    }

    /// The review card's category: the card draft over the item (`Keep` = the item's).
    static func category(_ card: HomeFlowCard) -> CategoryRef? {
        switch onEnum(of: card.draft.category) {
        case .keep: card.item.category.id.map { CategoryRef(id: $0, name: card.item.category.name) }
        case .set(let set): set.value as? CategoryRef
        case .clear: nil
        }
    }

    /// The review card's purpose: the card draft over the item (`Clear` = 목적 미지정). Colors are UI keys.
    static func purpose(_ card: HomeFlowCard) -> PurposeRef? {
        switch onEnum(of: card.draft.purpose) {
        case .keep:
            card.item.purpose.id.map {
                PurposeRef(id: $0, name: card.item.purpose.name, colorKey: card.item.purpose.colorKey?.lowercased(), iconKey: card.item.purpose.iconKey?.lowercased())
            }
        case .set(let set): set.value as? PurposeRef
        case .clear: nil
        }
    }
}
