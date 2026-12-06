import Observation
import Shared
import SwiftUI

/// The purpose sheet's Presenter (C8 `PurposePickerPresenter`), owned by the sheet.
@MainActor
@Observable
final class PurposePickerOwner: CategoryStateOwner<PurposePickerState> {
    @ObservationIgnored nonisolated(unsafe) let presenter: PurposePickerPresenter

    init(presenter: PurposePickerPresenter) {
        self.presenter = presenter
        super.init(initial: presenter.state.value, states: presenter.state, close: { presenter.close() })
    }
}

/// The sheet's two pages: the purpose list, and the C6 create form opened inside it (`+ 새 목적 만들기`).
@MainActor
@Observable
final class PurposeSheetModel {
    let picker: PurposePickerOwner
    private(set) var form: PurposeFormOwner?
    @ObservationIgnored private let makeForm: () -> PurposeFormOwner
    #if DEBUG
    /// The last sheet opened (`C8DebugScreens` drives it like taps would).
    static weak var debugLast: PurposeSheetModel?
    #endif

    init(picker: PurposePickerOwner, makeForm: @escaping () -> PurposeFormOwner) {
        self.picker = picker
        self.makeForm = makeForm
    }

    func startCreate() {
        let owner = makeForm()
        owner.presenter.startCreate()
        form = owner
    }

    /// Back to the list (the form's draft is dropped).
    func endCreate() {
        form?.close()
        form = nil
    }

    /// Back (or 취소) on the create page: asks first when the draft changed; locked while submitting.
    func back(overlay: OverlayHostState) {
        guard let form else { return }
        switch PurposePresentation.dismiss(submitting: form.state.submitting, dirty: form.state.dirty) {
        case .block: return
        case .confirm: overlay.showDialog(categoryDiscardDialog(overlay) { [weak self] in self?.endCreate() })
        case .allow: endCreate()
        }
    }

    /// Submitting blocks a close; a dirty form asks; otherwise the sheet closes.
    func decide() -> SheetDismiss {
        guard let state = form?.state else { return .allow }
        switch PurposePresentation.dismiss(submitting: state.submitting, dirty: state.dirty) {
        case .allow: return .allow
        case .block: return .block
        case .confirm: return .confirm
        }
    }

    func close() {
        endCreate()
        picker.close()
    }
}

/// Opens FProductPurposeSheet with the draft's purpose marked. A row or a purpose made in the sheet picks
/// at once and closes it; `목적 연결 해제` picks none. `onPick` runs after the sheet started closing.
@MainActor
func showPurposeSheet(overlay: OverlayHostState, owners: WLEntryOwners, selectedId: String?, onPick: @escaping (PurposeRef?) -> Void) {
    let model = PurposeSheetModel(picker: owners.purposePicker(), makeForm: { owners.purposeForm() })
    #if DEBUG
    PurposeSheetModel.debugLast = model
    #endif
    model.picker.presenter.open(selectedId: selectedId)
    let sheetGuard = SheetGuard(
        decide: { [weak model] in model?.decide() ?? .allow },
        onConfirm: { overlay.showDialog(categoryDiscardDialog(overlay) { overlay.dismissAll() }) }
    )
    overlay.showSheet(title: String(localized: "purpose.sheet.title"), guard: sheetGuard) {
        PurposeSheetContent(model: model, onPick: onPick)
    } footer: {
        PurposeSheetFooter(model: model)
    }
}

/// The create page's pinned 취소 · 만들기 (nothing on the list page).
private struct PurposeSheetFooter: View {
    let model: PurposeSheetModel

    @Environment(\.overlayHostState) private var overlay

    var body: some View {
        if let form = model.form {
            PurposeFormButtons(owner: form) { if let overlay { model.back(overlay: overlay) } }
        }
    }
}

private struct PurposeSheetContent: View {
    let model: PurposeSheetModel
    let onPick: (PurposeRef?) -> Void

    @Environment(\.overlayHostState) private var overlay
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        let switching = reduceMotion ? nil : WishlistTokens.Curve.emphasized.animation(ms: WishlistTokens.Motion.headerCollapseScroll)
        ZStack {
            if let form = model.form {
                PurposeSheetCreatePage(owner: form) { if let overlay { model.back(overlay: overlay) } }
                    .transition(.opacity)
                    .onChange(of: form.state.result, initial: true) { _, result in
                        guard let result else { return }
                        model.picker.presenter.onCreated(detail: result) // it becomes the pick
                    }
            } else {
                PurposeSheetList(owner: model.picker) { withAnimation(switching) { model.startCreate() } }
                    .transition(.opacity)
            }
        }
        .animation(switching, value: model.form == nil)
        .onChange(of: model.picker.state.result == nil, initial: true) { _, none in
            guard !none, let pick = model.picker.state.result else { return }
            model.picker.presenter.consumeResult()
            overlay?.dismissAll()
            onPick(pick.purpose)
        }
        .onDisappear { model.close() }
    }
}

/// "목적 선택": rows (icon tile 36 on the purpose color, name, radio 24), dashed `+ 새 목적 만들기`, `목적 연결 해제`.
private struct PurposeSheetList: View {
    let owner: PurposePickerOwner
    let onCreate: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        let state = owner.state
        VStack(alignment: .leading, spacing: WishlistTokens.Space.s12) {
            WLText(String(localized: "purpose.sheet.title"), wlSheetTitleStyle, color: c.text)
                .accessibilityAddTraits(.isHeader)
                .padding(.top, WishlistTokens.Space.s4)
            if state.options.isEmpty && state.loading {
                ProgressView().frame(maxWidth: .infinity).padding(.vertical, 80)
            } else if state.options.isEmpty, let error = state.error {
                DetailStatusBlock(message: DetailLine(DetailText.errorKey(error)).resolve(), buttonText: String(localized: "detail.retry")) {
                    owner.presenter.retry()
                }
                .padding(.vertical, -60)
            } else {
                VStack(spacing: 0) {
                    if state.options.isEmpty {
                        WLText(String(localized: "purpose.sheet.empty"), .body, color: c.textSecondary)
                            .frame(maxWidth: .infinity, minHeight: 56, alignment: .leading)
                    }
                    ForEach(state.options, id: \.id) { option in
                        PurposeSheetRow(option: option, selected: option.id == state.selectedId) {
                            owner.presenter.select(id: option.id)
                        }
                    }
                }
            }
            PurposeSheetCreateButton(action: onCreate)
            Button { owner.presenter.clear() } label: {
                WLText(String(localized: "purpose.sheet.unlink"), WLTextStyle.bodyStrong.resized(15), color: c.text, alignment: .center, maxLines: 1)
                    .frame(maxWidth: .infinity, minHeight: 52)
                    .background(c.sheetField, in: Capsule())
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
        }
    }
}

private struct PurposeSheetRow: View {
    let option: PurposeOption
    let selected: Bool
    let action: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        Button(action: action) {
            HStack(spacing: WishlistTokens.Space.s12) {
                WLIcon(PurposeStyle.icon(option.iconKey), size: 18, color: WishlistTokens.Purpose.onPurpose)
                    .frame(width: 36, height: 36)
                    .background(PurposeStyle.color(option.colorKey), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                WLText(option.name, WLTextStyle.body.resized(15), color: c.text, maxLines: 2)
                    .frame(maxWidth: .infinity, alignment: .leading)
                PurposeRadio(selected: selected)
            }
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(option.name)
        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
    }
}

/// 24 radio: the pick is an ink circle with a check, the others a 2pt underline-color ring.
private struct PurposeRadio: View {
    let selected: Bool

    @Environment(\.wlColors) private var c

    var body: some View {
        ZStack {
            if selected {
                Circle().fill(c.text)
                WLIcon(.checkBold, size: 14, color: c.onInverse)
            } else {
                Circle().strokeBorder(c.underline, lineWidth: 2)
            }
        }
        .frame(width: 24, height: 24)
        .accessibilityHidden(true)
    }
}

/// Dashed 52 pill "+ 새 목적 만들기" (15/700).
private struct PurposeSheetCreateButton: View {
    let action: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                WLIcon(.plus, size: 18, color: c.text)
                WLText(String(localized: "purpose.sheet.create"), WLTextStyle.bodyBold.resized(15), color: c.text, maxLines: 1)
            }
            .frame(maxWidth: .infinity, minHeight: 52)
            .overlay(Capsule().inset(by: 0.75).stroke(c.textSecondary, style: StrokeStyle(lineWidth: 1.5, dash: [4, 3])))
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .padding(.top, WishlistTokens.Space.s4)
    }
}

/// The C6 purpose create form inside the sheet: back + title, fields, palette, note, message.
private struct PurposeSheetCreatePage: View {
    let owner: PurposeFormOwner
    let onBack: () -> Void

    @Environment(\.wlColors) private var c

    var body: some View {
        VStack(alignment: .leading, spacing: 20) {
            HStack(spacing: WishlistTokens.Space.s8) {
                Button(action: onBack) {
                    WLIcon(.back, size: 20, color: c.text)
                        .frame(width: WishlistTokens.Space.minTouch, height: WishlistTokens.Space.minTouch)
                        .background(c.sheetField, in: Circle())
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(String(localized: "detail.back"))
                .padding(.leading, -8)
                WLText(String(localized: "purpose.form.title"), wlSheetTitleStyle, color: c.text)
                    .accessibilityAddTraits(.isHeader)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            PurposeFields(owner: owner)
            PurposePalette(owner: owner, inset: false)
            WLText(String(localized: "purpose.form.note"), WLTextStyle.body.resized(13))
            PurposeFormMessage(owner: owner)
        }
    }
}
