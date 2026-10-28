package app.wishlist.android.feature.flow

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Final review I-2: a category / purpose sheet's result belongs to the card it was opened for. A card that came back
 * to the front meanwhile (a failed ITEM-08) or a rebuilt fill card is not changed (same rule as iOS ReviewFlowScreen).
 */
class SheetCardGateTest {
    private val applied = mutableListOf<String>()

    @Test fun aResultGoesToTheCardTheSheetWasOpenedFor() {
        val gate = SheetCardGate()
        gate.open("B")
        gate.deliver(frontId = "B") { applied += "B" }
        assertEquals(listOf("B"), applied)
    }

    @Test fun aResultIsDroppedWhenAnotherCardIsInFront() {
        val gate = SheetCardGate()
        gate.open("B")
        // Card A's save failed and A came back in front under the open sheet.
        gate.deliver(frontId = "A") { applied += "A" }
        gate.deliver(frontId = null) { applied += "none" }
        assertEquals(emptyList<String>(), applied)
    }

    @Test fun noResultWithoutAnOpenedSheet() {
        val gate = SheetCardGate()
        gate.deliver(frontId = "A") { applied += "A" }
        assertEquals(emptyList<String>(), applied)
    }

    @Test fun theLastOpenedCardWins() {
        val gate = SheetCardGate()
        gate.open("A")
        gate.open("B")
        gate.deliver(frontId = "A") { applied += "A" }
        gate.deliver(frontId = "B") { applied += "B" }
        assertEquals(listOf("B"), applied)
    }
}
