import Shared
import SwiftUI

private let deleteBody = WLTextStyle.body.resized(15, lineHeight: 15 * 1.6)
private let deleteTarget = WLTextStyle.bodyBold.resized(15)

/// The dialog spec of FProductDeleteConfirm: a custom card that follows `ItemDetailState.delete`
/// (impact loading, help, deleting). Closing it any other way than 삭제 dismisses the request.
@MainActor
func productDeleteDialog(owner: ItemDetailPresenterOwner) -> WLDialogSpec {
    WLDialogSpec(
        title: String(localized: "edit.delete.title"), bullets: [], cancelText: String(localized: "dialog.cancel"),
        confirmText: String(localized: "local.delete"), confirmKind: .danger,
        onDismissed: { [weak owner] in
            guard let owner, let delete = owner.state.delete, delete.phase != .deleting else { return }
            owner.presenter.dismissDelete()
        },
        onDropped: { [weak owner] in owner?.presenter.dismissDelete() },
        custom: { AnyView(DeleteConfirmCard(owner: owner)) },
        onConfirm: {}
    )
}

/// "변경 사항을 버릴까요?" for `ItemDetailState.discardPrompt`: 계속 편집 → `keepEditing`, 버리기 → `discardEdit`.
@MainActor
func productDiscardDialog(owner: ItemDetailPresenterOwner) -> WLDialogSpec {
    final class Answer { var discarded = false }
    let answer = Answer()
    return WLDialogSpec(
        title: String(localized: "category.form.discard.title"),
        bullets: [String(localized: "category.form.discard.body")],
        cancelText: String(localized: "category.form.discard.keep"),
        confirmText: String(localized: "category.form.discard.confirm"),
        confirmKind: .primary,
        // A 버리기 the Presenter refused (a sent save) leaves the prompt up: it goes back too (review M1).
        onDismissed: { [weak owner] in
            guard let owner else { return }
            if !answer.discarded || owner.state.discardPrompt { owner.presenter.keepEditing() }
        },
        onDropped: { [weak owner] in owner?.presenter.keepEditing() },
        onConfirm: { [weak owner] in
            answer.discarded = true
            owner?.presenter.discardEdit()
        }
    )
}

/// FProductDeleteConfirm: title + `?` (help toggle), the item row, the impact bullets ("‘목적’ 후보에서 빠져요"
/// only with a purpose, "되돌릴 수 없어요"), the help box, 취소 · red 삭제. While the impact loads the bullets
/// are a spinner and 삭제 waits; while deleting 삭제 shows progress and nothing else can be pressed.
struct DeleteConfirmCard: View {
    let owner: ItemDetailPresenterOwner

    @Environment(\.wlColors) private var c
    @Environment(\.overlayHostState) private var overlay
    @Environment(\.colorScheme) private var scheme
    #if DEBUG
    @State private var help = C8DebugScreens.opensHelp
    #else
    @State private var help = false
    #endif
    @State private var lastShown: DeleteConfirmState?

    var body: some View {
        let state = owner.state
        // While the card fades out `delete` is already nil: it keeps drawing the last state (review M2).
        let confirm = state.delete ?? lastShown
        let phase = confirm?.phase
        let loading = phase == .loadingImpact || phase == nil
        let deleting = phase == .deleting
        let purpose = confirm?.impact?.purpose
        let processing = state.item.map { DetailKinds.shared.of(item: $0).kind == .processing } ?? false
        VStack(alignment: .leading, spacing: WishlistTokens.Space.s12) {
            HStack(spacing: WishlistTokens.Space.s8) {
                WLText(String(localized: "edit.delete.title"), wlSheetTitleStyle, color: c.text)
                    .accessibilityAddTraits(.isHeader)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Button { help.toggle() } label: {
                    WLIcon(.help, size: 20, color: c.text)
                        .frame(width: WishlistTokens.Space.minTouch, height: WishlistTokens.Space.minTouch)
                        .background(c.sheetField, in: Circle())
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .disabled(loading)
                .opacity(loading ? wlDisabledOpacity : 1)
                .accessibilityLabel(String(localized: "edit.delete.help"))
                .accessibilityValue(String(localized: help ? "wl.expanded" : "wl.collapsed"))
            }
            if let item = state.item { DeleteTargetRow(item: item) }
            if loading {
                HStack(spacing: WishlistTokens.Space.s8) {
                    ProgressView().controlSize(.small).tint(c.text)
                    WLText(String(localized: "edit.delete.loading"), deleteBody, color: c.textSecondary)
                }
                .accessibilityElement(children: .combine)
            } else {
                VStack(alignment: .leading, spacing: 2) {
                    ForEach(Array(EditText.deleteBullets(purpose: purpose?.name).enumerated()), id: \.offset) { _, line in
                        HStack(alignment: .top, spacing: 8) {
                            WLText("•", deleteBody, color: c.text).accessibilityHidden(true)
                            WLText(line.resolve(), deleteBody, color: c.text).frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                }
                .padding(.leading, 4)
                if help {
                    DeleteHelpText(purpose: purpose?.name, remaining: purpose?.remainingCount ?? 0, processing: processing)
                        .padding(.vertical, WishlistTokens.Space.s12)
                        .padding(.horizontal, WishlistTokens.Space.s16)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(c.sheetField, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous))
                }
            }
            HStack(spacing: 10) {
                WLButton(String(localized: "dialog.cancel"), kind: .secondary, enabled: !deleting) {
                    owner.presenter.dismissDelete()
                    overlay?.dismiss()
                }
                Button {
                    owner.deleteConfirmed = true
                    owner.presenter.confirmDelete()
                } label: {
                    ZStack {
                        if deleting {
                            ProgressView().tint(WishlistTokens.Danger.onSurface)
                        } else {
                            WLText(String(localized: "local.delete"), .button, color: WishlistTokens.Danger.onSurface, alignment: .center, maxLines: 1)
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: 52)
                    .background(WishlistTokens.Danger.surface, in: Capsule())
                    .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .disabled(loading || deleting)
                .opacity(loading ? wlDisabledOpacity : 1)
                .accessibilityLabel(String(localized: deleting ? "edit.delete.deleting" : "local.delete"))
            }
            .padding(.top, 4)
        }
        .wlOnSheet()
        .padding(.init(top: 24, leading: 20, bottom: 20, trailing: 20))
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(c.sheet, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.xl, style: .continuous))
        .animation(nil, value: help)
        .onChange(of: owner.state.delete, initial: true) { _, now in
            if let now { lastShown = now }
        }
    }
}

/// The dialog's item row: 44 thumbnail (sheet color, corners 10, photo inset 5) + 15/700 name, on the field color.
private struct DeleteTargetRow: View {
    let item: WishlistItem

    @Environment(\.wlColors) private var c
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        let kind = DetailKinds.shared.of(item: item).kind
        let host = DisplayFormat.shared.host(url: item.sourceUrl)
        HStack(spacing: WishlistTokens.Space.s12) {
            Group {
                if kind == .processing {
                    let tile = DetailTile.analyzing(scheme == .dark)
                    WLIconTile(size: 44, radius: WishlistTokens.Radius.xs, color: tile.surface) { WLIcon(.sorting, size: 22, color: tile.icon) }
                } else {
                    ProductPhoto(imageUrl: item.product.imageUrl, imageKey: item.product.imageKey, fill: false, inset: 5, placeholderColor: c.sheet)
                        .frame(width: 44, height: 44)
                        .background(c.sheet)
                        .clipShape(RoundedRectangle(cornerRadius: WishlistTokens.Radius.xs, style: .continuous))
                }
            }
            .accessibilityHidden(true)
            WLText(EditText.deleteTarget(brand: item.product.brand, name: item.product.name, host: host, processing: kind == .processing).resolve(),
                   deleteTarget, color: c.text)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(10)
        .background(c.sheetField, in: RoundedRectangle(cornerRadius: WishlistTokens.Radius.m, style: .continuous))
        .accessibilityElement(children: .combine)
    }
}

/// The help paragraph (13, line 1.6, secondary); the last-candidate sentence is bold.
private struct DeleteHelpText: View {
    let purpose: String?
    let remaining: Int32
    let processing: Bool

    @Environment(\.wlColors) private var c

    var body: some View {
        let lines = EditText.deleteHelp(purpose: purpose, remaining: remaining, processing: processing).map { $0.resolve() }
        let bold = EditText.deleteHelpEmphasis(purpose: purpose, remaining: remaining)
        let text = lines.enumerated().reduce(Text("")) { acc, pair in
            let (index, line) = pair
            let piece = Text((index > 0 ? " " : "") + line)
                .font((index == bold ? WLTextStyle.bodyBold : WLTextStyle.body).resized(13).font)
                .foregroundColor(index == bold ? c.text : c.textSecondary)
            return acc + piece
        }
        text
            .lineSpacing(13 * 0.6)
            .fixedSize(horizontal: false, vertical: true)
    }
}
