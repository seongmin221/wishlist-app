#if DEBUG
import OSLog
import Shared
import SwiftUI
import UIKit

/// C8 screenshot / device-check hook (no UI driver on the simulator, like C7's `-wl.c7.screen`):
///
///     xcrun simctl launch --terminate-running-process <udid> app.wishlist.ios -wl.c8.screen edit
///
/// signs the Fake in, opens a seed item's detail and drives its owner into the state:
/// `detail` · `menu` (⋯ open) · `edit` · `fill` · `fill-edit` · `purpose` (purpose sheet) · `category`
/// (category picker) · `delete` (confirmation, help open) · `discard` · `uploading` (a picked photo still
/// encoding) · `photo-failed` (an unusable pick) · `conflict` (another device renamed it, then save → 409
/// notice) · `save-failed` (ITEM-04 fails NETWORK) · `processing-menu` (⋯ of an item still analyzing).
/// Runs (state changes through the same intents a tap sends): `edit-save` · `fill-save` · `purpose-pick` ·
/// `purpose-unlink` · `purpose-create` · `discard-confirm` · `delete-run` · `delete-failed` (ITEM-05 NETWORK) ·
/// `photo-picker` (system picker open) · `photo-save` · `photo-remove` · `photo-failed-real` / `photo-retry-real`
/// (MEDIA-01 fails once, then 다시 시도) · `fill-reanalyze` / `fill-reanalyze-run` (REANALYZE allowed, then 다시 분석).
/// Cold start only. RELEASE never compiles it.
enum C8DebugScreens {
    static let key = "wl.c8.screen"
    private static let log = Logger(subsystem: "app.wishlist.ios", category: "debug")

    static var screen: String? { DebugLaunchHooks.string(of: key, in: ProcessInfo.processInfo.arguments) }
    /// The ⋯ menu opens by itself once the detail shows.
    static var opensMenu: Bool { screen == "menu" || screen == "processing-menu" }
    /// The delete confirmation's help starts open.
    static var opensHelp: Bool { screen == "delete" }

    @MainActor
    static func open(_ screen: String, runtime: SharedRuntime, navigator: WLNavigator, owners: WLEntryOwners, overlay: OverlayHostState) async {
        await runtime.purposeUntilReady()
        if runtime.auth().account.value == nil { _ = try? await runtime.auth().signIn(provider: .google) }
        try? await Task.sleep(for: .milliseconds(800))
        if screen.hasPrefix("flow-") {
            await flow(screen, runtime: runtime, navigator: navigator, owners: owners, overlay: overlay)
            return
        }
        let result = try? await runtime.catalogRepository().items(categoryId: nil, purposeId: nil)
        let items = (result as? ClientResultSuccess<NSArray>)?.value as? [WishlistItem] ?? []
        let kind = { (item: WishlistItem) in DetailKinds.shared.of(item: item).kind }
        let target: WishlistItem?
        switch screen {
        case "fill", "fill-edit", "fill-save", "fill-reanalyze", "fill-reanalyze-run": target = await groupItems(runtime, .informationCompletion).first { kind($0) == .incomplete }
        case "processing-menu": target = await groupItems(runtime, .analysisInProgress).first { kind($0) == .processing }
        default: target = items.first { kind($0) == .ready && $0.purpose.id != nil && $0.allowedActions.contains(.edit) }
        }
        guard let target else {
            log.error("c8 screen \(screen, privacy: .public): no seed item (\(items.count) items)")
            return
        }
        if screen.hasPrefix("fill-reanalyze") {
            // FAILED_RETRYABLE in the Fake, so REANALYZE is allowed when the detail loads.
            let made = try? await runtime.debugControls()?.makeReanalyzable(itemId: target.id)
            log.info("c8 make reanalyzable: \(String(describing: made), privacy: .public)")
        }
        navigator.push(AppDestination.item(target.id).route, sourceKey: "debug/c8")
        try? await Task.sleep(for: .milliseconds(900))
        guard let id = navigator.entries(.home).last?.id else { return }
        let owner = owners.itemDetail(id)
        for _ in 0..<100 where owner.item == nil { try? await Task.sleep(for: .milliseconds(50)) }
        let presenter = owner.presenter
        func edit() async {
            presenter.startEdit()
            for _ in 0..<100 where owner.state.draft == nil { try? await Task.sleep(for: .milliseconds(50)) }
            try? await Task.sleep(for: .milliseconds(300))
        }
        switch screen {
        case "edit", "fill-edit":
            await edit()
        case "purpose":
            await edit()
            showPurposeSheet(overlay: overlay, owners: owners, selectedId: owner.state.draft?.purpose?.id) { presenter.setPurpose(purpose: $0) }
        case "category":
            await edit()
            showCategoryPicker(overlay: overlay, owners: owners, selectedId: owner.state.draft?.category?.id) { entry in
                presenter.setCategory(id: entry.id, name: entry.name)
            }
        case "delete":
            presenter.requestDelete()
        case "discard":
            await edit()
            presenter.setName(value: (target.product.name ?? "") + " 2")
            try? await Task.sleep(for: .milliseconds(300))
            presenter.cancelEdit()
        case "uploading":
            // A pick still encoding (never sent): the spinner, and 저장 waiting.
            await edit()
            _ = owner.beginPick()
            owner.pickedPreview = sample()
        case "photo-failed":
            // Bytes KMP's JpegPhoto.prepare refuses → FAILED.
            await edit()
            let pick = owner.beginPick()
            owner.pickedPreview = sample()
            _ = owner.pick.sent(pick)
            presenter.pickPhoto(photo: PhotoBytesIosKt.photoBytes(data: Data("not a jpeg".utf8)))
        case "photo-failed-real", "photo-retry-real":
            // The real path with MEDIA-01 failing once (NETWORK) → FAILED; `photo-retry-real` then sends 다시 시도
            // (`retryPhoto`, a new MEDIA-01 key) and saves once READY.
            await edit()
            runtime.debugControls()?.failNextItemMutation(api: .media01, kind: .network, code: nil)
            guard let data = sample().jpegData(compressionQuality: 0.9) else { return }
            _ = await owner.pickPhoto(data: data)
            for _ in 0..<200 where DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy) != .failed {
                try? await Task.sleep(for: .milliseconds(50))
            }
            guard screen == "photo-retry-real" else { break }
            try? await Task.sleep(for: .milliseconds(2500))
            presenter.retryPhoto()
            for _ in 0..<200 where DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy) != .ready {
                try? await Task.sleep(for: .milliseconds(50))
            }
            presenter.save()
        case "fill-reanalyze-run":
            // 다시 분석 (ITEM-06): the item becomes 분석 중.
            try? await Task.sleep(for: .milliseconds(2500))
            presenter.reanalyze()
        case "conflict":
            await edit()
            let elsewhere = try? await runtime.debugControls()?.editItemElsewhere(itemId: target.id, name: "다른 기기에서 바꾼 이름")
            log.info("c8 edit elsewhere: \(String(describing: elsewhere), privacy: .public)")
            presenter.setBrand(value: "C8 브랜드")
            try? await Task.sleep(for: .milliseconds(1500))
            presenter.save()
        case "save-failed":
            await edit()
            runtime.debugControls()?.failNextItemMutation(api: .item04, kind: .network, code: nil)
            presenter.setName(value: (target.product.name ?? "") + " 2")
            try? await Task.sleep(for: .milliseconds(1500))
            presenter.save()
        case "edit-save":
            await edit()
            presenter.setName(value: (target.product.name ?? "") + " ✓")
            presenter.save()
        case "fill-save":
            // A name and a category (the first catalog item's) → ITEM-07: the card becomes FProductDetail.
            await edit()
            presenter.setName(value: "C8 보완한 이름")
            if let category = items.first(where: { $0.category.id != nil })?.category, let id = category.id {
                presenter.setCategory(id: id, name: category.name)
            }
            try? await Task.sleep(for: .milliseconds(300))
            presenter.save()
        case "purpose-pick", "purpose-unlink", "purpose-create":
            // The sheet's own intents (what a tap sends): pick the second row / 목적 연결 해제 / the in-sheet C6 form.
            await edit()
            showPurposeSheet(overlay: overlay, owners: owners, selectedId: owner.state.draft?.purpose?.id) { presenter.setPurpose(purpose: $0) }
            try? await Task.sleep(for: .milliseconds(1500))
            guard let model = PurposeSheetModel.debugLast else { return }
            switch screen {
            case "purpose-pick":
                if let option = model.picker.state.options.first(where: { $0.id != owner.state.draft?.purpose?.id }) {
                    model.picker.presenter.select(id: option.id)
                }
            case "purpose-unlink":
                model.picker.presenter.clear()
            default:
                model.startCreate()
                try? await Task.sleep(for: .milliseconds(800))
                model.form?.presenter.changeName(value: "C8 새 목적")
                try? await Task.sleep(for: .milliseconds(800))
                model.form?.presenter.submit()
            }
        case "discard-confirm":
            // 버리기 through the dialog's own confirm (what the button sends).
            await edit()
            presenter.setName(value: (target.product.name ?? "") + " 2")
            try? await Task.sleep(for: .milliseconds(300))
            presenter.cancelEdit()
            try? await Task.sleep(for: .milliseconds(1500))
            if let top = overlay.entries.last { overlay.confirm(top.id) }
        case "delete-run", "delete-failed":
            if screen == "delete-failed" { runtime.debugControls()?.failNextItemMutation(api: .item05, kind: .network, code: nil) }
            presenter.requestDelete()
            try? await Task.sleep(for: .milliseconds(1500))
            owner.deleteConfirmed = true // what the 삭제 button sets
            presenter.confirmDelete()
        case "photo-picker":
            await edit()
            owner.photoPickerShown = true
        case "photo-save", "photo-remove":
            // The picker's hand-off without the system UI: encode → MEDIA-01/PUT/MEDIA-02 → save → shown through
            // the DEBUG media host. `photo-remove` then releases that user photo and saves again.
            await edit()
            if screen == "photo-save" {
                guard let data = sample().jpegData(compressionQuality: 0.9) else { return }
                _ = await owner.pickPhoto(data: data)
                for _ in 0..<200 where DetailPhotoLayer.of(owner.state.draft?.photo, encoding: owner.photoBusy) != .ready {
                    try? await Task.sleep(for: .milliseconds(50))
                }
            } else {
                owner.removePhoto()
                try? await Task.sleep(for: .milliseconds(1500))
            }
            presenter.save()
        default:
            break
        }
        log.info("c8 screen \(screen, privacy: .public) target \(target.id, privacy: .public)")
    }

    /// Phase B flows: `flow-review` · `flow-review-changed` (card draft: category 헤드폰, purpose cleared) ·
    /// `flow-review-category` / `flow-review-purpose` (sheets over the card) · `flow-review-failed` (ITEM-08
    /// NETWORK → the card comes back with a notice) · `flow-review-saving` (decisions delayed → "마지막 결정을
    /// 저장하고 있어요") · `flow-review-done` (확정 2 · 보류 1) · `flow-fill` · `flow-fill-input` (name, category,
    /// a real photo upload) · `flow-fill-error` (save without a category) · `flow-fill-reanalyze` (REANALYZE
    /// allowed) · `flow-fill-done` (save, skip, 다시 분석 → summary) · `flow-fill-pick-wait` (final review I-1: a photo
    /// chosen and still loading for 8 s on a REANALYZE card, then it arrives) · `flow-review-ai` (M2: 변경 of the
    /// category drops it from the AI line).
    @MainActor
    private static func flow(_ screen: String, runtime: SharedRuntime, navigator: WLNavigator, owners: WLEntryOwners, overlay: OverlayHostState) async {
        let review = screen.hasPrefix("flow-review")
        let controls = runtime.debugControls()
        if screen == "flow-fill-reanalyze" || screen == "flow-fill-done" || screen == "flow-fill-pick-wait" {
            // The first fill card becomes FAILED_RETRYABLE, so 다시 분석하기 shows on it.
            if let first = await groupItems(runtime, .informationCompletion).first {
                _ = try? await controls?.makeReanalyzable(itemId: first.id)
            }
        }
        let target = HomeFlowTarget(kind: review ? .review : .fill, startAnchor: nil)
        navigator.push(AppDestination.homeFlow(target).route, sourceKey: "debug/c8/flow")
        try? await Task.sleep(for: .milliseconds(900))
        guard let id = navigator.entries(.home).last?.id else { return }
        let owner = owners.homeFlow(id)
        owner.startOnce(target)
        for _ in 0..<200 where owner.state.phase != .active { try? await Task.sleep(for: .milliseconds(50)) }
        try? await Task.sleep(for: .milliseconds(600))
        func next() async {
            let current = owner.state.current?.item.id
            for _ in 0..<200 where owner.state.current?.item.id == current && owner.state.phase == .active {
                try? await Task.sleep(for: .milliseconds(50))
            }
            try? await Task.sleep(for: .milliseconds(500))
        }
        switch screen {
        case "flow-review-changed":
            // Another category and a purpose taken from catalog items, so the card visibly shows its draft.
            let result = try? await runtime.catalogRepository().items(categoryId: nil, purposeId: nil)
            let items = (result as? ClientResultSuccess<NSArray>)?.value as? [WishlistItem] ?? []
            let shown = owner.state.current.flatMap { FlowSaveText.category($0)?.id }
            if let category = items.map(\.category).first(where: { $0.id != nil && $0.id != shown }), let id = category.id {
                owner.changeCategory(id: id, name: category.name)
            }
            if let purpose = items.map(\.purpose).first(where: { $0.id != nil }), let id = purpose.id {
                owner.changePurpose(PurposeRef(id: id, name: purpose.name, colorKey: purpose.colorKey?.lowercased(), iconKey: purpose.iconKey?.lowercased()))
            }
        case "flow-review-ai":
            let result = try? await runtime.catalogRepository().items(categoryId: nil, purposeId: nil)
            let items = (result as? ClientResultSuccess<NSArray>)?.value as? [WishlistItem] ?? []
            let shown = owner.state.current.flatMap { FlowSaveText.category($0)?.id }
            if let category = items.map(\.category).first(where: { $0.id != nil && $0.id != shown }), let id = category.id {
                owner.changeCategory(id: id, name: category.name)
            }
        case "flow-fill-pick-wait":
            // The photo was chosen; its file is still loading (an iCloud download): 저장하고 다음 and 다시 분석하기 wait.
            guard let id = owner.beginFillPick() else { break }
            try? await Task.sleep(for: .seconds(8))
            _ = await owner.pickFillPhoto(data: sample().jpegData(compressionQuality: 0.9), id: id)
        case "flow-review-category":
            if let card = owner.state.current {
                showCategoryPicker(overlay: overlay, owners: owners, selectedId: FlowSaveText.category(card)?.id) { owner.changeCategory(id: $0.id, name: $0.name) }
            }
        case "flow-review-purpose":
            if let card = owner.state.current {
                showPurposeSheet(overlay: overlay, owners: owners, selectedId: FlowSaveText.purpose(card)?.id) { owner.changePurpose($0) }
            }
        case "flow-review-failed":
            controls?.failNextItemMutation(api: .item08, kind: .network, code: nil)
            owner.confirm()
        case "flow-review-saving":
            owner.confirm(); await next()
            owner.deferCard(); await next()
            controls?.delayNextReviewDecision(millis: 20_000)
            owner.confirm()
        case "flow-review-done":
            owner.confirm(); await next()
            owner.deferCard(); await next()
            owner.confirm()
        case "flow-fill-input", "flow-fill-error":
            owner.setFillName("C8 보완 이름")
            if screen == "flow-fill-error" {
                try? await Task.sleep(for: .milliseconds(300))
                owner.saveFill()
                break
            }
            owner.setFillCategory(id: "C026", name: "헤드폰")
            if let data = sample().jpegData(compressionQuality: 0.9) { _ = await owner.pickFillPhoto(data: data) }
        case "flow-fill-done":
            owner.reanalyze(); await next()
            owner.setFillName("C8 보완 이름")
            owner.setFillCategory(id: "C026", name: "헤드폰")
            try? await Task.sleep(for: .milliseconds(300))
            owner.saveFill(); await next()
            owner.skip()
        default:
            break
        }
        log.info("c8 flow \(screen, privacy: .public)")
    }

    /// The first page of a home group (incomplete and processing items are not in the catalog lists).
    @MainActor
    private static func groupItems(_ runtime: SharedRuntime, _ group: HomeActionGroup) async -> [WishlistItem] {
        let result = try? await runtime.homeRepository().group(group: group, cursor: nil, limit: 20)
        return ((result as? ClientResultSuccess<ItemPage>)?.value)?.items ?? []
    }

    /// A two-tone stand-in for a picked photo (the preview only).
    private static func sample() -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let size = CGSize(width: 900, height: 1200)
        return UIGraphicsImageRenderer(size: size, format: format).image { ctx in
            UIColor(red: 0.31, green: 0.45, blue: 0.62, alpha: 1).setFill()
            ctx.fill(CGRect(origin: .zero, size: size))
            UIColor(red: 0.93, green: 0.80, blue: 0.55, alpha: 1).setFill()
            ctx.fill(CGRect(x: 0, y: size.height * 0.6, width: size.width, height: size.height * 0.4))
        }
    }
}
#endif
