package app.wishlist.android.feature.flow

import app.wishlist.android.feature.edit.PickerSheets

/**
 * The card a flow's category / purpose sheet was opened for (final review I-2). The KMP intents edit the card in
 * front when they run, so a result is applied only while that card is still in front: a card that came back after a
 * failed ITEM-08, or a rebuilt fill card, is not changed (same rule as iOS `ReviewFlowScreen`). Main thread only.
 */
internal class SheetCardGate {
    private var openedFor: String? = null

    fun open(cardId: String) {
        openedFor = cardId
    }

    /** A sheet result: [apply] runs only when [frontId] is the card the sheet was opened for. */
    fun deliver(frontId: String?, apply: () -> Unit) {
        if (openedFor != null && openedFor == frontId) apply()
    }
}

/** The flow's sheets, opened for one card ([SheetCardGate] remembers which). */
internal class FlowSheets(private val pickers: PickerSheets, private val gate: SheetCardGate) {
    fun openCategory(cardId: String, selectedId: String?) {
        gate.open(cardId)
        pickers.openCategory(selectedId)
    }

    fun openPurpose(cardId: String, selectedId: String?) {
        gate.open(cardId)
        pickers.openPurpose(selectedId)
    }
}
