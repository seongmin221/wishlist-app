import PhotosUI
import Shared
import SwiftUI

/// FHomeFillFlow (정보 보완 연속 처리). C8: the photo, name and category inputs edit the card's fill draft
/// (`setFillName`, `setFillCategory`, `pickFillPhoto`); `저장하고 다음` saves (ITEM-07 or ITEM-04, decided
/// by the Presenter) and waits for the answer: progress on the button and the inputs locked meanwhile; field
/// errors stay on the card. `다시 분석하기` shows only when the item allows REANALYZE. `건너뛰기` skips.
/// 원본 opens the in-app web view (C4). End summary `저장 n · 건너뜀 n` (+ ` · 다시 분석 n`).
///
/// Motion (§5): header and bottom buttons stay; only the content between them slides (current 0 → −W, next
/// +W → 0, 320 `standard`, clipped) whenever the card in front changes (saved, skipped, sent to analysis).
/// The counter changes at the start, the keyboard is dismissed first, the next content starts at its top
/// (a new scroll view), and the buttons ignore taps during the 320.
struct FillFlowScreen: View {
    let owner: HomeFlowOwner

    @Environment(\.wlColors) private var c
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var locked = false
    @State private var barWidth: CGFloat = 0
    @State private var notice: BriefNotice?
    @State private var serial = 0
    @State private var pickerShown = false
    @State private var selection: PhotosPickerItem?

    var body: some View {
        let state = owner.state
        VStack(spacing: 0) {
            FlowHeader(title: String(localized: "home.group.fill.title"), position: state.positionText)
            ZStack(alignment: .top) {
                VStack(spacing: 0) {
                    if state.phase == .done {
                        FlowSummary(title: String(localized: "flow.fill.done.title"),
                                    summary: FlowSaveText.fillSummary(saved: state.saved, skipped: state.skipped, reanalyzed: state.reanalyzed).resolve(),
                                    restart: owner.restart)
                    } else if let current = state.current {
                        ZStack {
                            FillCardContent(owner: owner, card: current) { pickerShown = true }
                                .id(current.item.id)
                                .transition(.asymmetric(insertion: .move(edge: .trailing), removal: .move(edge: .leading)))
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .clipped()
                        .animation(reduceMotion ? nil : WishlistTokens.Curve.standard.animation(ms: FillFlowMotion.slideMillis), value: current.item.id)
                        bottomBar
                    } else {
                        FlowStatus(state: state, retry: owner.retry)
                    }
                }
                DetailNoticeLine(notice: notice)
                    .padding(.top, WishlistTokens.Space.s8)
            }
        }
        .photosPicker(isPresented: $pickerShown, selection: $selection, matching: .images, preferredItemEncoding: .current)
        .onChange(of: selection) { _, item in
            guard let item else { return }
            selection = nil
            // The pick (and the wait) starts at the choice, before the file loads (final review I-1).
            guard let id = owner.beginFillPick() else { return }
            Task { @MainActor in
                let data = try? await item.loadTransferable(type: Data.self)
                if !(await owner.pickFillPhoto(data: data, id: id)) { show(DetailLine("edit.photo.unreadable")) }
            }
        }
        .onChange(of: state.notice, initial: true) { _, kind in
            guard let kind else { return }
            show(FlowSaveText.notice(kind, flow: .fill, error: owner.state.noticeError))
            owner.consumeNotice()
        }
        .onChange(of: owner.photoDropNotices) { _, _ in show(DetailLine("edit.photo.failed")) }
        // Any change of the card in front (saved, skipped, reanalyzed) slides: lock the buttons for the 320.
        .onChange(of: state.current?.item.id) { old, new in
            guard old != nil, new != nil else { return }
            pickerShown = false
            dismissKeyboard()
            guard !reduceMotion else { return }
            locked = true
            // Unlocks when the 320 slide has run (a display delay, not a read).
            Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(FillFlowMotion.slideMillis))
                locked = false
            }
        }
    }

    /// 건너뛰기 (flex 1, card color) · 저장하고 다음 (flex 2, ink; progress while saving or while a picked photo
    /// still encodes).
    private var bottomBar: some View {
        let state = owner.state
        let waiting = state.saving || owner.photoBusy
        let busy = waiting || state.reanalyzing
        return HStack(spacing: 10) {
            Button(action: skip) {
                WLText(String(localized: "flow.fill.skip"), .buttonMedium, color: c.text, maxLines: 1)
                    .frame(maxWidth: .infinity, minHeight: 56)
                    .background(c.card, in: Capsule())
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .disabled(busy)
            .opacity(busy ? wlDisabledOpacity : 1)
            .frame(width: barWidth > 0 ? (barWidth - 10) / 3 : nil)
            Button(action: save) {
                ZStack {
                    if waiting {
                        ProgressView().tint(c.onInverse)
                    } else {
                        WLText(String(localized: "flow.fill.save"), .button, color: c.onInverse, maxLines: 1)
                    }
                }
                .frame(maxWidth: .infinity, minHeight: 56)
                .background(c.text, in: Capsule())
                .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .disabled(busy)
            .accessibilityLabel(String(localized: waiting ? "edit.saving" : "flow.fill.save"))
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { barWidth = $0 }
        .allowsHitTesting(!locked)
        .padding(.init(top: WishlistTokens.Space.s12, leading: WishlistTokens.Space.s20, bottom: 36, trailing: WishlistTokens.Space.s20))
        .background(c.background)
    }

    private func skip() {
        guard !locked, owner.state.phase == .active else { return }
        dismissKeyboard()
        owner.skip()
    }

    private func save() {
        guard !locked, owner.state.phase == .active else { return }
        dismissKeyboard()
        owner.saveFill()
    }

    private func dismissKeyboard() {
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
    }

    private func show(_ line: DetailLine) {
        serial += 1
        notice = BriefNotice(serial: serial, text: line.resolve())
    }
}

enum FillFlowMotion {
    static let slideMillis = 320
}

/// One card's fill content (board order): reason card with 원본, 다시 분석하기 + "또는 직접 입력" (REANALYZE
/// allowed), 대표 이미지 · 선택, 제품명 · 필수, 카테고리 · 필수. The inputs follow the card's fill draft and
/// are locked while it saves or is sent to analysis.
private struct FillCardContent: View {
    let owner: HomeFlowOwner
    let card: HomeFlowCard
    let openPicker: () -> Void

    @Environment(\.wlColors) private var c
    @Environment(\.colorScheme) private var scheme
    @Environment(\.overlayHostState) private var overlay
    @Environment(\.wlEntryOwners) private var owners

    var body: some View {
        let state = owner.state
        let item = card.item
        let draft = state.fill
        let locked = state.saving || state.reanalyzing
        let photoOnItsWay = EditText.photoOnItsWay(draft?.photo, pickBusy: owner.photoBusy)
        ScrollView {
            VStack(alignment: .leading, spacing: WishlistTokens.Space.s20) {
                reason
                if item.allowedActions.contains(.reanalyze) {
                    Button { owner.reanalyze() } label: {
                        HStack(spacing: WishlistTokens.Space.s8) {
                            if state.reanalyzing { ProgressView().tint(c.text) } else { WLIcon(.reload, size: 18) }
                            WLText(String(localized: "flow.fill.reanalyze"), .buttonMedium, maxLines: 1)
                        }
                        .frame(maxWidth: .infinity, minHeight: 52)
                        .background(c.card, in: Capsule())
                        .contentShape(Capsule())
                    }
                    .buttonStyle(.plain)
                    // Waits while a picked photo is on its way (final review I-1).
                    .disabled(locked || photoOnItsWay)
                    .opacity(state.saving || photoOnItsWay ? wlDisabledOpacity : 1)
                    .accessibilityLabel(String(localized: state.reanalyzing ? "edit.reanalyzing" : "flow.fill.reanalyze"))
                    HStack(spacing: 10) {
                        Rectangle().fill(c.line).frame(height: 1)
                        WLText(String(localized: "flow.fill.or"), WLTextStyle.body.resized(13), color: c.textSecondary, maxLines: 1).fixedSize()
                        Rectangle().fill(c.line).frame(height: 1)
                    }
                }
                Group {
                    field(String(localized: "flow.fill.image")) {
                        FillImageField(owner: owner, item: item, draft: draft, openPicker: openPicker)
                        FieldErrorLines(fields: [.photo], errors: state.fieldErrors, draft: draft)
                    }
                    field(String(localized: "flow.fill.name")) {
                        FillNameInput(value: draft?.name ?? "") { owner.setFillName($0) }
                        FieldErrorLines(fields: [.name, .brand], errors: state.fieldErrors, draft: draft)
                    }
                    field(String(localized: "flow.fill.category")) {
                        categoryRow(draft)
                        FieldErrorLines(fields: [.category, .purpose], errors: state.fieldErrors, draft: draft)
                    }
                }
                .disabled(locked)
            }
            .padding(.init(top: WishlistTokens.Space.s12, leading: WishlistTokens.Space.s20, bottom: WishlistTokens.Space.s24, trailing: WishlistTokens.Space.s20))
        }
        .scrollDismissesKeyboard(.immediately)
        .background(c.background)
    }

    /// Reason card (padding 16, r28): failed tile with pen, reason 15/700, host 12/500, 원본 → web view.
    private var reason: some View {
        let tile = DetailTile.failed(scheme == .dark)
        return HStack(spacing: WishlistTokens.Space.s12) {
            WLIconTile(color: tile.surface) { WLIcon(.pen, color: tile.icon) }
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: WishlistTokens.Space.s4) {
                WLText(String(localized: String.LocalizationValue(HomeTodoText.fillReasonKey(card.item))), WLTextStyle.bodyBold.resized(15))
                WLText(HomeTodoText.host(card.item.sourceUrl), .label, color: c.textSecondary, maxLines: 1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            OriginalLink(url: card.item.sourceUrl, sourceKey: "flow/fill/\(card.item.id)/original")
        }
        .padding(WishlistTokens.Space.s16)
        .background(c.card, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.l, style: .continuous))
    }

    /// 카테고리 선택 row (card color, r20, chevron): the C5 picker; the pick goes to the fill draft.
    private func categoryRow(_ draft: ItemDraft?) -> some View {
        let name = draft?.category?.name.flatMap { $0.trimmingCharacters(in: .whitespaces).isEmpty ? nil : $0 }
        return Button {
            guard let overlay else { return }
            let owner = owner
            let cardID = card.item.id
            showCategoryPicker(overlay: overlay, owners: owners, selectedId: draft?.category?.id) { entry in
                // The pick belongs to this card: another card in front is not changed.
                guard owner.state.current?.item.id == cardID else { return }
                owner.setFillCategory(id: entry.id, name: entry.name)
            }
        } label: {
            HStack {
                WLText(name ?? String(localized: "flow.fill.category.select"), name == nil ? WLTextStyle.buttonRegular : WLTextStyle.button,
                       color: name == nil ? c.textSecondary : c.text, maxLines: 1)
                Spacer(minLength: 0)
                WLIcon(.chevronRight, size: 18)
            }
            .padding(.leading, 18)
            .padding(.trailing, 14)
            .frame(maxWidth: .infinity, minHeight: 56)
            .background(c.card, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous))
            .contentShape(RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private func field<Content: View>(_ label: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: WishlistTokens.Space.s8) {
            WLText(label, WLTextStyle.body.resized(13), color: c.textSecondary)
            content()
        }
    }
}

/// 대표 이미지: the picked photo's preview (spinner while it encodes or uploads; on failure "사진을 올리지
/// 못했어요" with 되돌리기 / 다시 시도; once uploaded, 사진 변경), the item's photo (tap to choose another), or the dashed
/// "사진 보관함에서 추가" area.
private struct FillImageField: View {
    let owner: HomeFlowOwner
    let item: WishlistItem
    let draft: ItemDraft?
    let openPicker: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        let layer = DetailPhotoLayer.of(draft?.photo, encoding: owner.photoBusy)
        let shape = RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous)
        VStack(alignment: .leading, spacing: WishlistTokens.Space.s8) {
            if layer.showsPreview, let preview = owner.pickedPreview {
                ZStack {
                    c.card
                    Image(uiImage: preview).resizable().scaledToFit().padding(14)
                    if layer == .busy {
                        ProgressView().tint(c.text)
                            .frame(width: 44, height: 44)
                            .background(c.background, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.xs, style: .continuous))
                            .accessibilityLabel(String(localized: "edit.photo.uploading"))
                    }
                }
                .frame(width: 120, height: 120)
                .clipShape(shape)
                .accessibilityElement(children: .contain)
                if layer == .failed {
                    WLText(String(localized: "edit.photo.failed"), WLTextStyle.bodyBold.resized(14), color: WishlistTokens.Danger.surface)
                    HStack(spacing: WishlistTokens.Space.s8) {
                        SmallPill(text: String(localized: "edit.photo.revert"), primary: false) { owner.revertFillPhoto() }
                        SmallPill(text: String(localized: "edit.photo.retry"), primary: true) { owner.retryFillPhoto() }
                    }
                }
                // Uploaded: another photo can still be chosen on this card (PR #29 review, like Android 사진 변경
                // and the detail edit's pill). Busy and failed keep their own controls.
                if layer == .ready {
                    SmallPill(text: String(localized: "edit.photo.change"), primary: false, action: openPicker)
                }
            } else if remotePhotoURL(item.product.imageUrl) != nil {
                Button(action: openPicker) {
                    ProductPhoto(imageUrl: item.product.imageUrl, imageKey: item.product.imageKey, fill: false, inset: 14)
                        .frame(width: 120, height: 120)
                        .background(c.card, in: shape)
                        .clipShape(shape)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(String(localized: "edit.photo.change"))
            } else {
                Button(action: openPicker) {
                    VStack(spacing: 6) {
                        WLIcon(.image, size: 20, color: c.textSecondary)
                        WLText(String(localized: "flow.fill.image.add"), .body, color: c.textSecondary, maxLines: 1)
                    }
                    .frame(maxWidth: .infinity, minHeight: 120)
                    .overlay(shape.strokeBorder(c.underline, style: StrokeStyle(lineWidth: 1.5, dash: [4, 3])))
                    .contentShape(shape)
                }
                .buttonStyle(.plain)
                .disabled(owner.photoBusy)
            }
        }
    }
}

/// 제품명 · 필수: the C1 input over the fill draft's name (`DraftTextSync`: typed text is kept while the
/// lane catches up; a value from elsewhere, e.g. a 409 rebase, is taken).
private struct FillNameInput: View {
    let value: String
    let onChange: (String) -> Void

    @State private var text = ""
    @State private var sync = DraftTextSync()

    var body: some View {
        WLInput(value: $text, placeholder: String(localized: "flow.fill.name.placeholder"),
                maxLength: Int(ItemDraftRules.shared.TEXT_LIMIT), limitUnit: .codePoint)
            .accessibilityLabel(String(localized: "flow.fill.name"))
            .onChange(of: value, initial: true) { _, next in
                if let shown = sync.incoming(next, text: text) { text = shown }
            }
            .onChange(of: text) { _, typed in
                guard typed != value else { return }
                sync.typed(typed)
                onChange(typed)
            }
    }
}
