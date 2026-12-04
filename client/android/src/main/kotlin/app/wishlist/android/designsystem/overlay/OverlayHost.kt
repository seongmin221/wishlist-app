package app.wishlist.android.designsystem.overlay

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLButtonKind
import app.wishlist.android.designsystem.WishlistTokens

/**
 * 확인창 내용. 확인(`onConfirm`)은 창이 닫히기 시작한 뒤에 한 번만 불린다. `target`은 제목 아래 대상 줄(썸네일 + 이름)이다.
 * `icon`은 제목 위 머리 타일(보드 FWebViewExternal의 48 상태색 타일)이다. `onDismissed`는 취소·확인·뒤로 어느 쪽이든
 * 창이 다 닫힌 뒤 한 번 불린다. `onDropped`는 앞 overlay가 닫히길 기다리던 창이 열리지 못하고 버려졌을 때 대신 한 번 불린다
 * (뒤 `show*`가 자리를 덮음, `dismissAll`, `dismissDialog`). 그때 `onDismissed`는 불리지 않는다.
 */
data class WLDialogSpec(
    val title: String,
    val bullets: List<String>,
    val cancelText: String,
    val confirmText: String,
    val confirmKind: WLButtonKind,
    val target: WLDialogTarget? = null,
    val icon: (@Composable () -> Unit)? = null,
    val onDismissed: () -> Unit = {},
    val onDropped: () -> Unit = {},
    /** C8: drawn right of the title (FProductDeleteConfirm `?`). */
    val titleAction: (@Composable () -> Unit)? = null,
    /** C8: drawn under the bullets; it may follow state while the dialog is open (a help box, a loading line). */
    val body: (@Composable () -> Unit)? = null,
    /** C8: the confirm button's state while open, read in composition (a command waiting for its answer). */
    val confirmState: @Composable () -> WLDialogConfirm = { WLDialogConfirm.Ready },
    /** C8: confirm calls [onConfirm] and leaves the dialog open; the caller closes it with `dismissDialog` when its command ends. */
    val keepOpenOnConfirm: Boolean = false,
    /** C8: while true, back and the scrim do not close this dialog (its command is running); `dismissDialog` still does. */
    val dismissBlocked: () -> Boolean = { false },
    val onConfirm: () -> Unit,
)

/** The confirm button of a [WLDialogSpec]: ready, not yet possible (dimmed), or waiting (progress; cancel is locked too). */
enum class WLDialogConfirm { Ready, Disabled, Loading }

/** 확인창 대상 줄(보드 삭제 확인): 묶음 면 위 썸네일 44 + 15/700 이름. */
data class WLDialogTarget(val text: String, val thumbnail: @Composable () -> Unit)

/** 메뉴 항목. 누르면 메뉴가 닫히기 시작하고 `onClick`이 불린다. `enabled`가 false면 흐리게(0.4) 그리고 누를 수 없다. */
data class WLMenuItem(
    val text: String,
    val icon: (@Composable () -> Unit)? = null,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

enum class OverlayPhase { Opening, Open, Closing }

internal sealed class OverlayEntry(val id: Long) {
    var phase by mutableStateOf(OverlayPhase.Opening)

    /** [OverlayHostState.dismissDialog] came while this was opening: it starts closing as soon as it is open. */
    var closeWhenOpened = false

    /** 뒤 화면을 흐리고 어둡게 하는 overlay(시트·확인창)인지. 메뉴는 아니다. */
    abstract val needsScrim: Boolean
}

/**
 * What a user dismiss (scrim tap, system back, drag down) does to a sheet: close it, ignore it (e.g. a
 * save in flight), or ask first ([OverlayHostState.showSheet] `onConfirmDismiss`, e.g. "변경 사항을 버릴까요?").
 */
enum class SheetDismiss { Allow, Block, Confirm }

internal class SheetEntry(
    id: Long,
    val draggable: Boolean,
    val title: String?,
    val dismissGuard: () -> SheetDismiss = { SheetDismiss.Allow },
    val onConfirmDismiss: () -> Unit = {},
    /** The content lays itself out (own side margins, own scroll area, a fixed footer over the nav bar inset). */
    val selfLaidOut: Boolean = false,
    /** Shows the signed-in account's data: closed (with whatever is above it) when the app leaves the account. */
    val accountScoped: Boolean = false,
    val content: @Composable () -> Unit,
) : OverlayEntry(id) {
    override val needsScrim get() = true
}

internal class DialogEntry(id: Long, val spec: WLDialogSpec) : OverlayEntry(id) {
    override val needsScrim get() = true
}

internal class MenuEntry(id: Long, val anchor: Rect, val items: List<WLMenuItem>) : OverlayEntry(id) {
    override val needsScrim get() = false
}

/**
 * overlay(시트·확인창·메뉴)의 상태 기계. 화면 루트의 `OverlayHost` 하나가 이 상태를 그린다.
 *
 * 각 overlay는 `Opening -> Open -> Closing -> (제거)`를 지난다. 화면 쪽 애니메이션이 `Opening`·`Closing`을 끝낼 때
 * `onOpened`·`onClosed`를 부른다. 전환 중(`isAnimating`)의 규칙은 항상 같다.
 *
 * - `dismiss`/`requestDismiss`: 가장 위 overlay가 `Open`일 때만 닫기 시작한다. 열리는 중·닫히는 중이면 무시(false).
 *   뒤로 연타·막 연타가 닫기 모션을 되돌리거나 겹치지 못한다.
 * - `show*`: 열리는 중이면 무시(false). 닫히는 중이면 **하나만 줄 세운다**: 닫기가 끝난 직후 열린다(나중 요청이 앞 요청을 대체).
 *   "메뉴 항목 -> 닫기 -> 확인창 열기"를 호출 순서대로 써도 확인창이 사라지지 않는다. 그 외에는 바로 쌓는다.
 * - 닫기는 항상 가장 위 overlay 하나만 닫는다(확인창이 시트 위에 있으면 확인창만).
 * - `dismissAll`: 쌓인 overlay를 위에서부터 차례로 모두 닫는다. 가장 위가 이미 닫히는 중이어도 받는다(줄 세운 닫기).
 *   확인창의 `onConfirm`(창이 닫히기 시작한 뒤 불린다) 안에서 불러 "확인 -> 아래 시트까지 닫기"를 쓴다.
 *   그 전에 줄 세운 `show*`는 버린다(그 뒤의 `show*`는 모두 닫힌 뒤 열린다).
 */
class OverlayHostState {
    internal val entries = mutableStateListOf<OverlayEntry>()
    private var nextId = 0L
    // The one overlay waiting for the closing one; a dialog's onDropped runs when it is discarded.
    private var pending: Pending? = null

    private class Pending(val add: () -> Unit, val dialog: WLDialogSpec?, val accountScoped: Boolean = false)
    private var dismissingAll = false

    val isAnimating: Boolean get() = entries.any { it.phase != OverlayPhase.Open }

    /** overlay가 하나라도 있는지(닫히는 중 포함). 뒤 화면을 접근성에서 숨기고 라우터의 뒤로를 끈다. */
    val isShowing: Boolean get() = entries.isNotEmpty()

    /**
     * [dismissGuard] is asked on every user dismiss of this sheet (scrim, back, drag); [dismiss] from
     * code (the sheet's own close button after its own checks) is not guarded.
     */
    fun showSheet(
        draggable: Boolean = true,
        title: String? = null,
        dismissGuard: () -> SheetDismiss = { SheetDismiss.Allow },
        onConfirmDismiss: () -> Unit = {},
        selfLaidOut: Boolean = false,
        accountScoped: Boolean = false,
        content: @Composable () -> Unit,
    ): Boolean = push(accountScoped = accountScoped) { SheetEntry(it, draggable, title, dismissGuard, onConfirmDismiss, selfLaidOut, accountScoped, content) }

    /**
     * Leaving the account (C5 spec §3): when an account-scoped sheet is open or waiting to open, closes
     * every overlay top-down (dialogs above it too), without asking its guard. An overlay still opening
     * closes as soon as it is open. True when something was (or will be) closed.
     */
    fun dismissAccountScoped(): Boolean {
        if (pending?.accountScoped == true) dropPending()
        if (entries.none { it is SheetEntry && it.accountScoped }) return false
        dismissingAll = true
        dropPending()
        val top = entries.last()
        when (top.phase) {
            OverlayPhase.Open -> top.phase = OverlayPhase.Closing
            OverlayPhase.Opening -> top.closeWhenOpened = true
            OverlayPhase.Closing -> Unit
        }
        return true
    }

    /**
     * A user dismiss (scrim tap, system back, drag): the top sheet's guard decides; other overlays close
     * as with [dismiss]. True when closing started.
     */
    fun userDismiss(): Boolean {
        val top = entries.lastOrNull() ?: return false
        if (top is DialogEntry && top.spec.dismissBlocked()) return false
        if (top !is SheetEntry) return requestDismiss(top.id)
        if (top.phase != OverlayPhase.Open || isAnimating) return false
        return when (top.dismissGuard()) {
            SheetDismiss.Allow -> requestDismiss(top.id)
            SheetDismiss.Block -> false
            SheetDismiss.Confirm -> { top.onConfirmDismiss(); false }
        }
    }

    fun showDialog(spec: WLDialogSpec): Boolean = push(spec) { DialogEntry(it, spec) }

    /** `anchor`는 눌린 버튼의 창 기준 사각형(`Modifier.wlAnchor`). */
    fun showMenu(anchor: Rect, items: List<WLMenuItem>): Boolean = push { MenuEntry(it, anchor, items) }

    /** 가장 위 overlay를 닫는다. 시스템 뒤로·막 누르기가 쓴다. 닫기를 시작했으면 true. */
    fun dismiss(): Boolean {
        val top = entries.lastOrNull() ?: return false
        return requestDismiss(top.id)
    }

    /**
     * [spec]로 연 확인창이 가장 위에 열려 있으면 닫는다(`onDismissed`가 불린다). 아직 열리는 중이면 다 열리자마자 닫고,
     * 열리길 기다리는 중이면 버린다(`onDropped`). 그 확인창을 띄운 화면이 사라질 때 쓴다.
     * 다른 overlay가 위에 있거나 이미 닫히는 중이면 false.
     */
    fun dismissDialog(spec: WLDialogSpec): Boolean {
        if (pending?.dialog === spec) {
            dropPending()
            return true
        }
        val top = entries.lastOrNull() as? DialogEntry ?: return false
        if (top.spec !== spec) return false
        if (top.phase == OverlayPhase.Opening) {
            top.closeWhenOpened = true
            return true
        }
        return requestDismiss(top.id)
    }

    internal fun requestDismiss(id: Long): Boolean {
        if (isAnimating) return false
        val top = entries.lastOrNull() ?: return false
        if (top.id != id) return false
        top.phase = OverlayPhase.Closing
        return true
    }

    /**
     * 모든 overlay를 위에서부터 차례로 닫는다. 열리는 중인 overlay가 있으면 무시(false).
     * 가장 위가 `Open`이면 바로 닫기 시작하고, 이미 `Closing`이면 그 닫기가 끝난 뒤 이어서 닫는다.
     */
    fun dismissAll(): Boolean {
        if (entries.isEmpty() || entries.any { it.phase == OverlayPhase.Opening }) return false
        dismissingAll = true
        dropPending()
        val top = entries.last()
        if (top.phase == OverlayPhase.Open) top.phase = OverlayPhase.Closing
        return true
    }

    /** 확인창의 확인 버튼. 닫기를 시작할 수 있을 때만(=한 번만) `onConfirm`을 부른다. */
    internal fun confirm(id: Long): Boolean {
        val entry = entries.firstOrNull { it.id == id } as? DialogEntry ?: return false
        if (entry.spec.keepOpenOnConfirm) {
            if (isAnimating || entries.lastOrNull()?.id != id) return false
            entry.spec.onConfirm()
            return true
        }
        if (!requestDismiss(id)) return false
        entry.spec.onConfirm()
        return true
    }

    internal fun onOpened(id: Long) {
        val entry = entries.firstOrNull { it.id == id && it.phase == OverlayPhase.Opening } ?: return
        entry.phase = if (entry.closeWhenOpened) OverlayPhase.Closing else OverlayPhase.Open
    }

    internal fun onClosed(id: Long) {
        val closed = entries.filter { it.id == id }
        entries.removeAll { it.id == id }
        closed.forEach { (it as? DialogEntry)?.spec?.onDismissed?.invoke() }
        if (entries.none { it.phase == OverlayPhase.Closing }) {
            if (dismissingAll) {
                val top = entries.lastOrNull()
                if (top != null) {
                    top.phase = OverlayPhase.Closing
                    return
                }
                dismissingAll = false
            }
            val next = pending
            pending = null
            next?.add?.invoke()
        }
    }

    private fun push(dialog: WLDialogSpec? = null, accountScoped: Boolean = false, make: (Long) -> OverlayEntry): Boolean {
        if (entries.any { it.phase == OverlayPhase.Opening }) return false
        val add = { entries.add(make(nextId++)); Unit }
        if (entries.any { it.phase == OverlayPhase.Closing }) {
            dropPending()
            pending = Pending(add, dialog, accountScoped)
        } else {
            add()
        }
        return true
    }

    private fun dropPending() {
        val dropped = pending ?: return
        pending = null
        dropped.dialog?.onDropped?.invoke()
    }
}

@Composable
fun rememberOverlayHostState(): OverlayHostState = remember { OverlayHostState() }

/** 시트·메뉴·확인창 안쪽에서 `dismiss()`를 부르기 위한 접근. */
val LocalOverlayHostState = compositionLocalOf<OverlayHostState> { error("OverlayHost is required") }

/** 메뉴를 띄우는 버튼에 붙여 `showMenu`의 anchor를 얻는다. */
class WLMenuAnchor {
    internal var coordinates: LayoutCoordinates? = null
    fun boundsInWindow(): Rect? = coordinates?.takeIf { it.isAttached }?.boundsInWindow()
}

@Composable
fun rememberWLMenuAnchor(): WLMenuAnchor = remember { WLMenuAnchor() }

fun Modifier.wlAnchor(anchor: WLMenuAnchor): Modifier =
    onGloballyPositioned { anchor.coordinates = it }

/**
 * 화면 루트에 한 번 둔다. 시스템 Dialog·ModalBottomSheet·Popup을 쓰지 않고 같은 창 안에서 직접 그린다.
 * 시트·확인창이 떠 있는 동안 뒤 콘텐츠에만 블러 12(API 31+)와 어두운 막이 걸린다.
 */
@Composable
fun OverlayHost(state: OverlayHostState, content: @Composable () -> Unit) {
    val colors = LocalWLColors.current
    val scrimWanted = state.entries.any { it.needsScrim && it.phase != OverlayPhase.Closing }
    val scrim = remember { Animatable(0f) }
    LaunchedEffect(scrimWanted) {
        if (scrimWanted) {
            scrim.animateTo(1f, tween(WishlistTokens.Motion.scrimIn, easing = WishlistTokens.Curve.easeOut))
        } else {
            scrim.animateTo(0f, tween(WishlistTokens.Motion.scrimOut, easing = WishlistTokens.Curve.easeIn))
        }
    }
    val scrimActive by remember { derivedStateOf { scrim.value > 0f || state.entries.any { it.needsScrim } } }

    CompositionLocalProvider(LocalOverlayHostState provides state) {
        Box(Modifier.fillMaxSize()) {
            // overlay가 있으면(닫히는 중 포함) 뒤 화면을 접근성 트리에서 뺀다. TalkBack 클릭은 막·InputBlocker(포인터만)를
            // 거치지 않으므로 숨기지 않으면 시트 아래 목록·탭 바를 누를 수 있다. 수식자만 바꿔 content의 상태는 유지된다.
            Box(Modifier.fillMaxSize().wlBackdropBlur { scrim.value }.wlAccessibilityCovered(state.isShowing)) { content() }
            if (scrimActive) {
                WLScrim(
                    progress = { scrim.value },
                    color = colors.scrimDim,
                    onTap = {
                        // 막 누르기는 시트만 닫는다. 확인창은 취소·확인 버튼으로만 닫힌다. 전환 중에는 dismiss가 무시한다.
                        if (state.entries.lastOrNull() is SheetEntry) state.userDismiss()
                    },
                )
            }
            val last = state.entries.lastIndex
            state.entries.forEachIndexed { index, entry ->
                key(entry.id) {
                    // 가장 위가 아닌 층(확인창 아래 시트)과 열고 닫는 중인 층은 접근성에서 뺀다. 전환 중 TalkBack 클릭이
                    // InputBlocker를 우회해 시트 안 버튼을 누르지 못하게 한다.
                    Box(Modifier.wlAccessibilityCovered(index != last || entry.phase != OverlayPhase.Open)) {
                        when (entry) {
                            is SheetEntry -> SheetLayer(entry, state)
                            is DialogEntry -> DialogLayer(entry, state, dimBelow = index > 0)
                            is MenuEntry -> MenuLayer(entry, state)
                        }
                    }
                }
            }
            // 전환 중에는 overlay 안쪽(시트 내용·메뉴 항목·확인창 버튼)도 입력을 받지 않는다(motion.md 구현 기본값).
            if (state.isAnimating) InputBlocker()
        }
        // 뒤로 우선순위: 라우터(WLNavHost)의 뒤로 처리는 overlay가 있는 동안 꺼진다(`LocalOverlayHostState.isShowing`).
        // 등록 순서에 기대지 않으므로 overlay 아래에서 새 탭 스택이 그려져 나중에 등록되어도 뒤로가 그 아래로 새지 않는다.
        if (state.isShowing) BackHandler { state.userDismiss() }
    }
}

/**
 * 가려진 층을 접근성 트리에서 뺀다(후손까지). 가려지지 않으면 아무것도 하지 않는다.
 * 같은 자리의 수식자만 바뀌므로 composition(상태)은 그대로다.
 */
internal fun Modifier.wlAccessibilityCovered(covered: Boolean): Modifier =
    if (covered) this.clearAndSetSemantics { } else this

@Composable
internal fun InputBlocker() {
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        },
    )
}
