import Observation
import Shared
import SwiftUI
import UIKit

/// The continuous-processing route value: which flow, and the carousel preview's anchor to start at
/// (nil: from the first card). Only review and fill open a flow (분류 중 has none).
struct HomeFlowTarget: Hashable {
    enum Kind: Hashable {
        /// FHomeReviewFlow (CLASSIFICATION_REVIEW).
        case review
        /// FHomeFillFlow (INFORMATION_COMPLETION).
        case fill

        init?(group: HomeActionGroup) {
            switch group {
            case .classificationReview: self = .review
            case .informationCompletion: self = .fill
            default: return nil
            }
        }

        var group: HomeActionGroup {
            switch self {
            case .review: .classificationReview
            case .fill: .informationCompletion
            }
        }
    }

    let kind: Kind
    let startAnchor: String?
}

/// When the flow reads its window again: a real return from the background (`ForegroundTransitions`;
/// the screen opens while the app is active) while the flow is the visible top screen. Pure.
struct FlowForegroundGate {
    private var transitions: ForegroundTransitions = {
        var t = ForegroundTransitions()
        _ = t.isForeground(.active)
        return t
    }()

    mutating func shouldForeground(_ phase: ScenePhase, visible: Bool) -> Bool {
        transitions.isForeground(phase) && visible
    }
}

/// One flow entry's `HomeFlowPresenter` (closed with the entry, `WLEntryOwners`). A session is this
/// entry's lifetime: passes live in the Presenter until the screen closes or the account changes.
@MainActor
@Observable
final class HomeFlowOwner: CategoryStateOwner<HomeFlowState> {
    @ObservationIgnored private nonisolated(unsafe) let presenter: HomeFlowPresenter
    @ObservationIgnored private var started = false
    @ObservationIgnored private var gate = FlowForegroundGate()

    init(presenter: HomeFlowPresenter) {
        self.presenter = presenter
        super.init(initial: presenter.state.value, states: presenter.state, close: { presenter.close() })
    }

    /// The entry's first appearance starts the flow; a recreated view does not start it again.
    func startOnce(_ target: HomeFlowTarget) {
        if started { return }
        started = true
        presenter.start(group: target.kind.group, startAnchor: target.startAnchor)
    }

    // MARK: Review (C8: ITEM-08 with the card draft, optimistic; a failure brings the card back)

    /// 확정: called when the throw to the right starts.
    func confirm() { presenter.confirm() }
    /// 보류: called when the throw to the left starts.
    func deferCard() { presenter.`defer`() }
    /// The card's 카테고리 `변경` (category picker result): only the card draft changes.
    func changeCategory(id: String, name: String?) { presenter.changeCategory(id: id, name: name) }
    /// The card's 목적 `변경` (purpose sheet result; nil = 목적 연결 해제).
    func changePurpose(_ purpose: PurposeRef?) { presenter.changePurpose(purpose: purpose) }

    // MARK: Fill (C8: ITEM-07 / ITEM-04, waits for the result)

    /// 건너뛰기.
    func skip() { presenter.skip() }
    func setFillName(_ value: String) { presenter.setFillName(value: value) }
    func setFillCategory(id: String, name: String?) { presenter.setFillCategory(id: id, name: name) }
    func retryFillPhoto() { presenter.retryFillPhoto() }
    func revertFillPhoto() { presenter.revertFillPhoto() }
    /// 저장하고 다음 (ignored while a picked photo is still encoding: the save would go without it).
    func saveFill() {
        guard !pick.busy else { return }
        presenter.saveFill()
    }
    /// 다시 분석하기 (shown only when the card's item allows REANALYZE).
    func reanalyze() { presenter.reanalyze() }
    func consumeNotice() { presenter.consumeNotice() }

    /// A pick the Presenter does not hold yet (encoding, or sent and not in the fill draft); see `PhotoPickTracker`.
    private(set) var pick = PhotoPickTracker()
    /// The picked photo's local preview while the fill draft holds that pick.
    private(set) var pickedPreview: UIImage?
    /// Bumped when a pick was dropped (the Presenter was saving or sent the card to analysis); the screen says so.
    private(set) var photoDropNotices = 0
    @ObservationIgnored private var previewBeforePick: UIImage?
    /// The previews of the picks the card's fill draft held: 되돌리기 to an earlier pick shows its photo again.
    @ObservationIgnored private var previews = PickedPreviews<UIImage>()
    /// The card a pending pick belongs to: another card in front ends it.
    @ObservationIgnored private var pickCardID: String?

    var photoBusy: Bool { pick.busy }

    /// A photo was chosen for the card in front: the pick starts now, before its file loads (an iCloud photo may
    /// take a while), so 저장하고 다음 and 다시 분석하기 wait from the choice (final review I-1). Nil: no pick now.
    func beginFillPick() -> Int? {
        guard let card = state.current?.item.id, state.fill != nil, !state.saving, !state.reanalyzing else { return nil }
        previewBeforePick = pickedPreview
        pickCardID = card
        return pick.begin(currentToken: (state.fill?.photo as? PhotoDraftPicked)?.token)
    }

    /// The chosen file's bytes (nil: it could not be loaded) → upload JPEG (off the main thread) → preview +
    /// `pickFillPhoto`, for pick `id`. False when the file is not an image.
    func pickFillPhoto(data: Data?, id: Int) async -> Bool {
        guard pick.pending?.id == id else { return true }
        guard let data else {
            dropPick(id)
            return false
        }
        let encoded = await Task.detached(priority: .userInitiated) { () -> (Data, UIImage?)? in
            guard let jpeg = JpegEncoder.encode(data) else { return nil }
            return (jpeg, UIImage(data: jpeg)?.preparingForDisplay())
        }.value
        guard let encoded else {
            dropPick(id)
            return false
        }
        // Replaced by a newer pick, or its card left (saved, skipped, rebuilt): it ended with that card.
        guard pick.pending?.id == id, state.current?.item.id == pickCardID, state.fill != nil else {
            dropPick(id)
            return true
        }
        // The Presenter refuses a pick while it saves or sends the card to analysis: say so instead of losing it.
        guard !state.saving, !state.reanalyzing else {
            dropPick(id)
            photoDropNotices += 1
            return true
        }
        _ = pick.sent(id)
        pickedPreview = encoded.1
        presenter.pickFillPhoto(photo: PhotoBytesIosKt.photoBytes(data: encoded.0))
        return true
    }

    /// A pick from bytes already at hand (tests, DEBUG screens).
    func pickFillPhoto(data: Data) async -> Bool {
        guard let id = beginFillPick() else { return true }
        return await pickFillPhoto(data: data, id: id)
    }

    private func dropPick(_ id: Int) {
        guard pick.pending?.id == id else { return }
        pick.cancel(id)
        pickedPreview = previewBeforePick
    }

    override func applied(_ state: HomeFlowState) {
        let token = (state.fill?.photo as? PhotoDraftPicked)?.token
        // Another card in front (saved, skipped, a foreground rebuild) ends the pick of the previous one.
        let sameCard = state.current?.item.id == pickCardID
        switch pick.observe(editing: state.fill != nil && sameCard, token: token, saving: state.saving, reanalyzing: state.reanalyzing) {
        case .dropped:
            pickedPreview = previewBeforePick
            photoDropNotices += 1
        case .none, .landed, .ended:
            break
        }
        if !pick.busy {
            let shown = previews.follow(token: token, shown: pickedPreview)
            if shown !== pickedPreview { pickedPreview = shown }
        }
    }

    func restart() { presenter.restart() }
    func retry() { presenter.retry() }

    /// Scene phase changes while the screen is drawn; only a foreground return while visible reads again.
    func scenePhaseChanged(_ phase: ScenePhase, visible: Bool) {
        if gate.shouldForeground(phase, visible: visible) { presenter.foreground() }
    }

    /// The flow screen is the home tab's top entry (another tab or a pushed web view covers it otherwise).
    static func isVisible(entryID: Int?, navigator: WLNavigator) -> Bool {
        navigator.currentTab == .home && entryID != nil && navigator.entries(.home).last?.id == entryID
    }
}

#if DEBUG
/// C7 screenshot hook: `-wl.c7.screen <home|home-expanded|review|review-drag|review-done|fill|fill-done|category>`
/// signs the Fake in and opens that state (no UI driver on the simulator). `category` opens 헤드폰 (with
/// `-wl.fake.longCategory C026` a long list) and pulls a refresh anchored on its 9th card, so the restore runs.
enum C7DebugScreens {
    static let key = "wl.c7.screen"

    static var screen: String? { DebugLaunchHooks.string(of: key, in: ProcessInfo.processInfo.arguments) }
    /// Home cards open on launch for `home-expanded`.
    static var expandsHome: Bool { screen == "home-expanded" }
    /// The front card starts dragged this far for `review-drag` (mid-swipe).
    static var initialDrag: CGFloat { screen == "review-drag" ? 120 : 0 }

    @MainActor
    static func open(_ screen: String, runtime: SharedRuntime, navigator: WLNavigator, owners: WLEntryOwners) async {
        await runtime.purposeUntilReady()
        if runtime.auth().account.value == nil { _ = try? await runtime.auth().signIn(provider: .google) }
        try? await Task.sleep(for: .milliseconds(800))
        switch screen {
        case "review", "review-drag", "review-done": await flow(.review, done: screen == "review-done", navigator, owners)
        case "fill", "fill-done": await flow(.fill, done: screen == "fill-done", navigator, owners)
        case "category": await category(navigator, owners)
        default: break
        }
    }

    @MainActor
    private static func flow(_ kind: HomeFlowTarget.Kind, done: Bool, _ navigator: WLNavigator, _ owners: WLEntryOwners) async {
        navigator.push(AppDestination.homeFlow(HomeFlowTarget(kind: kind, startAnchor: nil)).route, sourceKey: "debug/flow")
        guard done, let id = navigator.entries(.home).last?.id else { return }
        let owner = owners.homeFlow(id)
        owner.startOnce(HomeFlowTarget(kind: kind, startAnchor: nil))
        for _ in 0..<3 {
            for _ in 0..<100 where owner.state.phase != .active && owner.state.phase != .done {
                try? await Task.sleep(for: .milliseconds(50))
            }
            if kind == .review { owner.confirm() } else { owner.skip() }
            try? await Task.sleep(for: .milliseconds(150))
        }
    }

    @MainActor
    private static func category(_ navigator: WLNavigator, _ owners: WLEntryOwners) async {
        navigator.selectTab(.category)
        try? await Task.sleep(for: .milliseconds(600))
        let target = CategoryListTarget(categoryId: "C026", name: "헤드폰", parentId: "G003", parentName: "디지털·IT", isCustom: false)
        navigator.push(AppDestination.categoryList(target).route, sourceKey: "debug/category")
        try? await Task.sleep(for: .milliseconds(600))
        guard let id = navigator.entries(.category).last?.id else { return }
        let owner = owners.categoryList(id)
        for _ in 0..<100 where owner.state.items.count < 10 || owner.plan.laidIds.isEmpty {
            try? await Task.sleep(for: .milliseconds(50))
        }
        try? await Task.sleep(for: .seconds(1))
        guard owner.state.items.count > 8 else { return }
        await owner.refreshAndWait(anchor: owner.state.items[8].id)
    }
}
#endif
