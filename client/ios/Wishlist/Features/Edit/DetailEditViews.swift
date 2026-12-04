import Shared
import SwiftUI

/// FProductEdit (C8): the ready item's in-place edit. Text keeps its place; brand and name get underlines,
/// the category and purpose rows open their sheets, the photo slot carries `사진 변경`. The bottom bar is
/// `DetailEditBar`. Everything is locked while the save runs.
struct ProductEditContent: View {
    let owner: ItemDetailPresenterOwner
    let item: WishlistItem
    let draft: ItemDraft
    var showPhoto = true

    @Environment(\.wlColors) private var c

    var body: some View {
        let errors = owner.state.fieldErrors
        if showPhoto {
            DetailPhotoFrame { ProductPhoto(imageUrl: item.product.imageUrl, imageKey: item.product.imageKey, fill: false, inset: 56) }
                .overlay { DetailEditPhotoLayer(owner: owner, item: item, editing: true) }
        }
        VStack(alignment: .leading, spacing: WishlistTokens.Space.s20) {
            VStack(alignment: .leading, spacing: 0) {
                DraftTextField(value: draft.brand, style: DetailStyles.brand, placeholder: String(localized: "edit.brand"),
                               label: String(localized: "edit.brand")) { owner.presenter.setBrand(value: $0) }
                FieldErrorLines(fields: [.brand], errors: errors, draft: draft)
                DraftTextField(value: draft.name, style: DetailStyles.name, placeholder: String(localized: "edit.name"),
                               label: String(localized: "edit.name")) { owner.presenter.setName(value: $0) }
                    .padding(.top, WishlistTokens.Space.s8)
                FieldErrorLines(fields: [.name], errors: errors, draft: draft)
                DetailPriceLines(item: item)
            }
            VStack(alignment: .leading, spacing: WishlistTokens.Space.s8) {
                WLCard {
                    VStack(spacing: 0) {
                        DraftCategoryRow(owner: owner, draft: draft)
                        DraftPurposeRow(owner: owner, draft: draft)
                    }
                    .padding(.vertical, WishlistTokens.Space.s4)
                }
                FieldErrorLines(fields: [.category, .purpose, .photo], errors: errors, draft: draft)
            }
            SavedLine(item: item)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, WishlistTokens.Space.screenMargin)
        .padding(.top, WishlistTokens.Space.s20)
        .disabled(owner.state.saving)
    }
}

/// FProductFill / FProductFillEdit: an incomplete item. View: the dashed photo area `사진 추가 · 선택`, the
/// notice card (with `다시 분석` when REANALYZE is allowed), the guide line and dashed rows that open the
/// edit. Edit: the name input inline, category and purpose rows, 취소 · 저장 below.
struct ProductFillContent: View {
    let owner: ItemDetailPresenterOwner
    let item: WishlistItem
    let noticeKey: String?
    let editing: Bool
    var showPhoto = true

    @Environment(\.wlColors) private var c

    var body: some View {
        let state = owner.state
        let host = DisplayFormat.shared.host(url: item.sourceUrl)
        let layer = DetailPhotoLayer.of(state.draft?.photo, encoding: owner.photoBusy)
        let canEdit = item.allowedActions.contains(.edit) || item.allowedActions.contains(.manualComplete)
        if showPhoto {
            if remotePhotoURL(item.product.imageUrl) != nil || layer != .none {
                DetailPhotoFrame { ProductPhoto(imageUrl: item.product.imageUrl, imageKey: item.product.imageKey, fill: false, inset: 56) }
                    .overlay { DetailEditPhotoLayer(owner: owner, item: item, editing: editing) }
                    .contentShape(Rectangle())
                    .onTapGesture { if !editing, canEdit { owner.presenter.startEdit() } }
            } else {
                FillPhotoArea(enabled: canEdit && !state.saving && !owner.photoBusy) {
                    if editing { owner.photoPickerShown = true } else { owner.presenter.startEdit() }
                }
            }
        }
        VStack(alignment: .leading, spacing: WishlistTokens.Space.s20) {
            if let noticeKey {
                NoticeCard(text: DetailLine(noticeKey).resolve(), host: host) {
                    if !editing, item.allowedActions.contains(.reanalyze) { ReanalyzeButton(owner: owner) }
                }
            }
            WLText(String(localized: "edit.fill.guide"), WLTextStyle.body.resized(14, lineHeight: 14 * 1.5), color: c.textSecondary)
            if let draft = state.draft, editing {
                VStack(alignment: .leading, spacing: WishlistTokens.Space.s8) {
                    WLCard {
                        VStack(spacing: 0) {
                            FillNameRow(owner: owner, draft: draft)
                            DraftCategoryRow(owner: owner, draft: draft)
                            DraftPurposeRow(owner: owner, draft: draft)
                        }
                        .padding(.vertical, WishlistTokens.Space.s4)
                    }
                    FieldErrorLines(fields: [.name, .brand, .category, .purpose, .photo], errors: state.fieldErrors, draft: draft)
                }
                .disabled(state.saving)
            } else {
                VStack(spacing: WishlistTokens.Space.s8) {
                    FillDashedRow(label: String(localized: "edit.name"), value: nonBlank(item.product.name),
                                  placeholder: String(localized: "edit.name.empty"), enabled: canEdit) { owner.presenter.startEdit() }
                    FillDashedRow(label: String(localized: "detail.category"), value: nonBlank(item.category.name),
                                  placeholder: String(localized: "detail.category.empty"), enabled: canEdit) { owner.presenter.startEdit() }
                }
            }
            SavedLine(item: item)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, WishlistTokens.Space.screenMargin)
        .padding(.top, WishlistTokens.Space.s20)
    }

    private func nonBlank(_ value: String?) -> String? {
        guard let value, !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return value
    }
}

/// The photo slot while editing (over the item's photo frame, same inset and corners): the picked photo's
/// local preview, the removed photo's placeholder, the upload spinner or failure (다시 시도 / 되돌리기), and
/// the `사진 변경` pill (bottom right; a user photo first offers 고르기 / 빼기).
struct DetailEditPhotoLayer: View {
    let owner: ItemDetailPresenterOwner
    let item: WishlistItem
    let editing: Bool

    @Environment(\.wlColors) private var c

    var body: some View {
        let state = owner.state
        let layer = DetailPhotoLayer.of(state.draft?.photo, encoding: owner.photoBusy)
        let shape = RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous)
        ZStack {
            if layer.showsPreview, let preview = owner.pickedPreview {
                c.card
                Image(uiImage: preview).resizable().scaledToFit().padding(56).accessibilityHidden(true)
            } else if layer == .removed {
                DetailPhotoPlaceholder().accessibilityHidden(true)
            }
            switch layer {
            case .busy: PhotoBusyTile()
            case .failed: PhotoFailedPanel(owner: owner)
            default: EmptyView()
            }
            // Not while a pick is on its way (busy): a second pick could land before the first one.
            if editing, layer != .failed, layer != .busy {
                PhotoChangePill(owner: owner, item: item, removed: layer == .removed)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    .padding(WishlistTokens.Space.s12)
                    .disabled(state.saving)
                    .opacity(state.saving ? wlDisabledOpacity : 1)
            }
        }
        .clipShape(shape)
        .padding(.horizontal, WishlistTokens.Space.screenMargin)
    }
}

/// `사진 변경`: 40 high ink pill, camera 18 + 14/500. With a user photo it opens 사진 보관함에서 고르기 /
/// 고른 사진 빼기 (spec answer 4); otherwise the picker at once.
private struct PhotoChangePill: View {
    let owner: ItemDetailPresenterOwner
    let item: WishlistItem
    let removed: Bool

    @Environment(\.wlColors) private var c
    @Environment(\.overlayHostState) private var overlay
    @State private var anchor = WLAnchor()

    var body: some View {
        Button {
            if ItemDraftRules.shared.hasUserPhoto(item: item), let overlay {
                overlay.showMenu(anchor: anchor.frame, items: [
                    WLMenuItem(text: String(localized: "edit.photo.pick"), icon: AnyView(WLIcon(.image, size: 18))) { owner.photoPickerShown = true },
                    WLMenuItem(text: String(localized: "edit.photo.remove"), icon: AnyView(WLIcon(.trash, size: 18)), enabled: !removed) { owner.removePhoto() },
                ])
            } else {
                owner.photoPickerShown = true
            }
        } label: {
            HStack(spacing: 6) {
                WLIcon(.camera, size: 18, color: c.onInverse)
                WLText(String(localized: "edit.photo.change"), WLTextStyle.bodyStrong, color: c.onInverse, maxLines: 1)
            }
            .padding(.leading, WishlistTokens.Space.s12)
            .padding(.trailing, WishlistTokens.Space.s16)
            .frame(height: 40)
            .background(c.text, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .wlAnchor(anchor)
    }
}

/// The upload spinner: a 56 background-color tile in the middle of the photo.
private struct PhotoBusyTile: View {
    @Environment(\.wlColors) private var c

    var body: some View {
        ProgressView()
            .tint(c.text)
            .frame(width: 56, height: 56)
            .background(c.background, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous))
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(String(localized: "edit.photo.uploading"))
    }
}

/// "사진을 올리지 못했어요" with `다시 시도` (a fresh upload) and `되돌리기` (the photo before the pick).
private struct PhotoFailedPanel: View {
    let owner: ItemDetailPresenterOwner

    @Environment(\.wlColors) private var c

    var body: some View {
        VStack(spacing: WishlistTokens.Space.s12) {
            WLText(String(localized: "edit.photo.failed"), WLTextStyle.bodyBold.resized(15), color: c.text, alignment: .center)
            HStack(spacing: WishlistTokens.Space.s8) {
                SmallPill(text: String(localized: "edit.photo.revert"), primary: false) { owner.presenter.revertPhoto() }
                SmallPill(text: String(localized: "edit.photo.retry"), primary: true) { owner.presenter.retryPhoto() }
            }
        }
        .padding(WishlistTokens.Space.s16)
        .background(c.background, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous))
        .padding(WishlistTokens.Space.s16)
        .disabled(owner.state.saving)
    }
}

/// A 40 high pill with 13/500 text (`다시 분석`, photo retry/undo).
struct SmallPill<Leading: View>: View {
    let text: String
    let primary: Bool
    var busy = false
    @ViewBuilder var leading: () -> Leading
    let action: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        let fg = primary ? c.onInverse : c.text
        Button(action: action) {
            HStack(spacing: 6) {
                if busy { ProgressView().controlSize(.small).tint(fg) } else { leading() }
                WLText(text, WLTextStyle.bodyStrong.resized(13), color: fg, maxLines: 1)
            }
            .padding(.leading, WishlistTokens.Space.s12)
            .padding(.trailing, 14)
            .frame(height: 40)
            .background(primary ? c.text : c.sheetField, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
    }
}

extension SmallPill where Leading == EmptyView {
    init(text: String, primary: Bool, action: @escaping () -> Void) {
        self.init(text: text, primary: primary, leading: { EmptyView() }, action: action)
    }
}

/// `다시 분석` on the fill notice card: reload icon 16, progress and lock while ITEM-06 runs.
private struct ReanalyzeButton: View {
    let owner: ItemDetailPresenterOwner

    @Environment(\.wlColors) private var c

    var body: some View {
        let busy = owner.state.reanalyzing
        // Not while a picked photo is still on its way (final review I-1; the view has no draft, so normally never).
        let waits = EditText.photoOnItsWay(owner.state.draft?.photo, pickBusy: owner.photoBusy)
        SmallPill(text: String(localized: "edit.reanalyze"), primary: false, busy: busy) {
            WLIcon(.reload, size: 16, color: c.text)
        } action: {
            owner.presenter.reanalyze()
        }
        .disabled(busy || waits)
        .opacity(waits ? wlDisabledOpacity : 1)
        .accessibilityLabel(String(localized: busy ? "edit.reanalyzing" : "edit.reanalyze"))
    }
}

/// The fill view's dashed photo area (height 222, corners 28): image icon 28 + "사진 추가 · 선택".
private struct FillPhotoArea: View {
    let enabled: Bool
    let action: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: WishlistTokens.Radius.l, style: .continuous)
        Button(action: action) {
            VStack(spacing: WishlistTokens.Space.s8) {
                WLIcon(.image, size: 28, color: c.textSecondary)
                WLText(String(localized: "edit.photo.add"), .body, color: c.textSecondary, maxLines: 1)
            }
            .frame(maxWidth: .infinity)
            .frame(height: DetailLayout.waitingHeight)
            .overlay(shape.inset(by: 0.75).stroke(c.underline, style: StrokeStyle(lineWidth: 1.5, dash: [4, 3])))
            .contentShape(shape)
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .opacity(enabled ? 1 : wlDisabledOpacity)
        .padding(.horizontal, WishlistTokens.Space.screenMargin)
    }
}

/// A fill view row: dashed 1.5 outline (corners 20), label 60 + value or placeholder (right) + chevron.
private struct FillDashedRow: View {
    let label: String
    let value: String?
    let placeholder: String
    let enabled: Bool
    let action: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous)
        Button(action: action) {
            HStack(spacing: WishlistTokens.Space.s12) {
                WLText(label, .body, color: c.textSecondary, maxLines: 1).frame(width: 60, alignment: .leading)
                WLText(value ?? placeholder, value == nil ? DetailStyles.infoEmpty : DetailStyles.infoValue,
                       color: value == nil ? c.textSecondary : c.text, alignment: .trailing, maxLines: 1)
                    .frame(maxWidth: .infinity, alignment: .trailing)
                WLIcon(.chevronRight, size: 18, color: c.text)
            }
            .padding(.leading, WishlistTokens.Space.s16)
            .padding(.trailing, WishlistTokens.Space.s12)
            .frame(minHeight: 56)
            .overlay(shape.inset(by: 0.75).stroke(c.textSecondary, style: StrokeStyle(lineWidth: 1.5, dash: [4, 3])))
            .contentShape(shape)
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .opacity(enabled ? 1 : wlDisabledOpacity)
        .accessibilityElement(children: .combine)
    }
}

/// FProductFillEdit's name row: label 60 + a right-aligned 15/700 input with a 1.5 ink underline.
private struct FillNameRow: View {
    let owner: ItemDetailPresenterOwner
    let draft: ItemDraft

    @Environment(\.wlColors) private var c

    var body: some View {
        HStack(spacing: WishlistTokens.Space.s12) {
            WLText(String(localized: "edit.name"), .body, color: c.textSecondary, maxLines: 1).frame(width: 60, alignment: .leading)
            DraftInlineField(value: draft.name, placeholder: String(localized: "edit.name.placeholder"),
                             label: String(localized: "edit.name")) { owner.presenter.setName(value: $0) }
        }
        .padding(.horizontal, WishlistTokens.Space.s16)
        .frame(minHeight: 56)
    }
}

/// The edit card's category row: opens the C5 picker (in-sheet create included); the pick goes to the draft.
struct DraftCategoryRow: View {
    let owner: ItemDetailPresenterOwner
    let draft: ItemDraft

    @Environment(\.wlColors) private var c
    @Environment(\.overlayHostState) private var overlay
    @Environment(\.wlEntryOwners) private var owners

    var body: some View {
        EditRow(label: String(localized: "detail.category")) {
            if let name = draft.category?.name, !name.trimmingCharacters(in: .whitespaces).isEmpty {
                WLText(name, DetailStyles.infoValue, alignment: .trailing, maxLines: 1)
            } else {
                WLText(String(localized: "detail.category.empty"), DetailStyles.infoEmpty, color: c.textSecondary, maxLines: 1)
            }
        } action: {
            guard let overlay else { return }
            let presenter = owner.presenter
            showCategoryPicker(overlay: overlay, owners: owners, selectedId: draft.category?.id) { entry in
                presenter.setCategory(id: entry.id, name: entry.name)
            }
        }
    }
}

/// The edit card's purpose row: opens the purpose sheet; `목적 연결 해제` leaves "목적 미지정".
struct DraftPurposeRow: View {
    let owner: ItemDetailPresenterOwner
    let draft: ItemDraft

    @Environment(\.wlColors) private var c
    @Environment(\.overlayHostState) private var overlay
    @Environment(\.wlEntryOwners) private var owners

    var body: some View {
        EditRow(label: String(localized: "detail.purpose")) {
            if let purpose = draft.purpose, let name = purpose.name, !name.trimmingCharacters(in: .whitespaces).isEmpty {
                HStack(spacing: WishlistTokens.Space.s8) {
                    PurposeColorDot(colorKey: purpose.colorKey)
                    WLText(name, DetailStyles.infoValue, alignment: .trailing, maxLines: 1)
                }
            } else {
                WLText(String(localized: "detail.purpose.none"), DetailStyles.infoEmpty, color: c.textSecondary, maxLines: 1)
            }
        } action: {
            guard let overlay else { return }
            let presenter = owner.presenter
            showPurposeSheet(overlay: overlay, owners: owners, selectedId: draft.purpose?.id) { purpose in
                presenter.setPurpose(purpose: purpose)
            }
        }
    }
}

/// An edit card row: label 60 (14 secondary), value right, chevron 18; min 56, left 16 · right 12.
private struct EditRow<Value: View>: View {
    let label: String
    @ViewBuilder let value: () -> Value
    let action: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        Button(action: action) {
            HStack(spacing: WishlistTokens.Space.s12) {
                WLText(label, .body, color: c.textSecondary, maxLines: 1).frame(width: 60, alignment: .leading)
                value().frame(maxWidth: .infinity, alignment: .trailing)
                WLIcon(.chevronRight, size: 18, color: c.text)
            }
            .padding(.leading, WishlistTokens.Space.s16)
            .padding(.trailing, WishlistTokens.Space.s12)
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
    }
}

/// The marked fields' lines (danger color, label size) in `fields` order.
struct FieldErrorLines: View {
    let fields: [DraftField]
    let errors: Set<DraftField>
    let draft: ItemDraft?

    var body: some View {
        ForEach(fields.filter { errors.contains($0) }, id: \.self) { field in
            WLText(String(localized: String.LocalizationValue(EditText.fieldError(field, draft: draft))), .label, color: WishlistTokens.Danger.surface)
                .padding(.top, WishlistTokens.Space.s4)
        }
    }
}

/// An in-place underlined input (brand 14/700, name 22/700) over its draft value (`DraftTextSync`).
private struct DraftTextField: View {
    let value: String
    let style: WLTextStyle
    let placeholder: String
    let label: String
    let onChange: (String) -> Void

    @State private var text = ""
    @State private var sync = DraftTextSync()

    var body: some View {
        WLUnderlineField(value: $text, style: style, placeholder: placeholder, maxLength: ItemDraftRules.shared.TEXT_LIMIT.asInt, limitUnit: .codePoint)
            .accessibilityLabel(label)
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

/// FProductFillEdit's inline name input: right-aligned 15/700, 40 high, 1.5 ink underline.
private struct DraftInlineField: View {
    let value: String
    let placeholder: String
    let label: String
    let onChange: (String) -> Void

    @Environment(\.wlColors) private var c
    @State private var text = ""
    @State private var sync = DraftTextSync()
    @State private var composition = WLInputComposition()

    /// The IME committed its marked text: the limit applies now.
    private func reconcile() {
        if let limited = DraftTextLimit.limited(text, composing: composition.isComposing) { text = limited }
    }

    var body: some View {
        TextField("", text: $text, prompt: Text(placeholder).foregroundStyle(c.textSecondary))
            .multilineTextAlignment(.trailing)
            .wlText(DetailStyles.infoValue)
            .foregroundStyle(c.text)
            .tint(c.text)
            .frame(height: 40)
            .overlay(alignment: .bottom) { Rectangle().fill(c.text).frame(height: 1.5) }
            .accessibilityLabel(label)
            .background(WLInputCompositionProbe(composition: composition, onCommitted: reconcile))
            .onChange(of: value, initial: true) { _, next in
                if let shown = sync.incoming(next, text: text) { text = shown }
            }
            .onChange(of: text) { _, typed in
                // Marked text is never cut (PR #29 review): the limit waits for the composition to end.
                if let limited = DraftTextLimit.limited(typed, composing: composition.isComposing) { text = limited; return }
                guard typed != value else { return }
                sync.typed(typed)
                onChange(typed)
            }
    }
}

/// The edit's bottom bar: `취소` (1, card color) · `저장` (2, ink; progress while saving). 56 high.
struct DetailEditBar: View {
    let owner: ItemDetailPresenterOwner

    @Environment(\.wlColors) private var c

    var body: some View {
        let saving = owner.state.saving
        // 저장 also waits while a picked photo is still encoding on the device (review I1): the Presenter does not
        // hold that pick yet, so a save now would go without it. Uploading after the pick, the Presenter waits itself.
        let waiting = saving || owner.photoBusy
        GeometryReader { geo in
            let unit = max(0, geo.size.width - 10) / 3
            HStack(spacing: 10) {
                Button { owner.presenter.cancelEdit() } label: {
                    WLText(String(localized: "edit.cancel"), .buttonMedium, color: c.text, alignment: .center, maxLines: 1)
                        .frame(width: unit, height: DetailLayout.barButton)
                        .background(c.card, in: Capsule())
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                Button { owner.presenter.save() } label: {
                    ZStack {
                        if waiting {
                            ProgressView().tint(c.onInverse)
                        } else {
                            WLText(String(localized: "edit.save"), .button, color: c.onInverse, alignment: .center, maxLines: 1)
                        }
                    }
                    .frame(width: unit * 2, height: DetailLayout.barButton)
                    .background(c.text, in: Capsule())
                    .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .disabled(waiting)
                .accessibilityLabel(String(localized: waiting ? "edit.saving" : "edit.save"))
            }
        }
        .frame(height: DetailLayout.barButton)
    }
}

/// ⋯ → 편집 · 삭제 (processing: 삭제 only), from `EditText.menuActions`.
struct DetailMoreButton: View {
    let owner: ItemDetailPresenterOwner
    let actions: [DetailMenuAction]

    @Environment(\.overlayHostState) private var overlay
    @State private var anchor = WLAnchor()

    var body: some View {
        WLCircleButton(.more, label: DetailLine("detail.more").resolve()) { openMenu() }
            .wlAnchor(anchor)
            #if DEBUG
            .task {
                guard C8DebugScreens.opensMenu else { return }
                try? await Task.sleep(for: .milliseconds(600))
                openMenu()
            }
            #endif
    }

    private func openMenu() {
        guard let overlay else { return }
        let presenter = owner.presenter
        overlay.showMenu(anchor: anchor.frame, items: actions.map { action in
            switch action {
            case .edit:
                WLMenuItem(text: String(localized: "detail.menu.edit"), icon: AnyView(WLIcon(.pen, size: 18))) { presenter.startEdit() }
            case .delete:
                WLMenuItem(text: String(localized: "local.delete"), icon: AnyView(WLIcon(.trash, size: 18))) { presenter.requestDelete() }
            }
        })
    }
}

private extension Int32 {
    var asInt: Int { Int(self) }
}
