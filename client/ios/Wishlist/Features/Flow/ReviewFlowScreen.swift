import Shared
import SwiftUI

/// FHomeReviewFlow (분류·목적 확인 연속 처리). Header close · title · "n / 전체"; the card stack with the swipe
/// hint; 보류 · 확정. C8: a throw starts `confirm()` / `defer()` (ITEM-08 with the card draft, saved behind the
/// motion); `변경` opens the category picker / purpose sheet over the card draft. A failed save brings the card
/// back to the front with a brief notice. The summary counts successes only: `확정 n · 보류 n`.
/// The decision is recorded when a throw starts (Ruling 10), so the last throw shows the summary while its card
/// is still leaving: the summary rises under the leaving card (Android draws it the same way). While the last
/// decisions are still saving (LOADING, no card, passed > 0) "마지막 결정을 저장하고 있어요" shows instead.
struct ReviewFlowScreen: View {
    let owner: HomeFlowOwner

    @Environment(\.overlayHostState) private var overlay
    @Environment(\.wlEntryOwners) private var owners
    @State private var leaving: ReviewCardStack.Leaving?
    @State private var notice: BriefNotice?
    @State private var serial = 0

    var body: some View {
        let state = owner.state
        let done = state.phase == .done
        VStack(spacing: 0) {
            FlowHeader(title: String(localized: "home.group.review.title"), position: state.positionText)
            ZStack(alignment: .top) {
                if done {
                    FlowSummary(title: String(localized: "flow.review.done.title"),
                                summary: FlowSaveText.reviewSummary(confirmed: state.confirmed, deferred: state.deferred).resolve(),
                                restart: owner.restart)
                }
                if ReviewStackModel.showsStack(done: done, hasCurrent: state.current != nil, leaving: leaving != nil) {
                    ReviewCardStack(state: state, leaving: $leaving,
                                    onThrow: { $0 > 0 ? owner.confirm() : owner.deferCard() },
                                    onChangeCategory: changeCategory, onChangePurpose: changePurpose)
                } else if !done {
                    FlowStatus(state: state, retry: owner.retry)
                }
                DetailNoticeLine(notice: notice)
                    .padding(.top, WishlistTokens.Space.s8)
            }
        }
        .onChange(of: state.notice, initial: true) { _, kind in
            guard let kind else { return }
            serial += 1
            notice = BriefNotice(serial: serial, text: FlowSaveText.notice(kind, flow: .review, error: owner.state.noticeError).resolve())
            owner.consumeNotice()
        }
    }

    private func changeCategory(_ card: HomeFlowCard) {
        guard let overlay else { return }
        showCategoryPicker(overlay: overlay, owners: owners, selectedId: FlowSaveText.category(card)?.id) { [weak owner] entry in
            // The pick belongs to this card: a card that went away meanwhile is not changed.
            guard let owner, owner.state.current?.item.id == card.item.id else { return }
            owner.changeCategory(id: entry.id, name: entry.name)
        }
    }

    private func changePurpose(_ card: HomeFlowCard) {
        guard let overlay else { return }
        showPurposeSheet(overlay: overlay, owners: owners, selectedId: FlowSaveText.purpose(card)?.id) { [weak owner] purpose in
            guard let owner, owner.state.current?.item.id == card.item.id else { return }
            owner.changePurpose(purpose)
        }
    }
}
