package cloud.trotter.log.gig.ui.bubble

import androidx.compose.runtime.mutableStateOf
import cloud.trotter.log.gig.feature.bubble.hud.cashtip.*
import org.junit.Assert.*
import org.junit.Test

class CashTipEntryStateTest {
    private fun entry() = CashTipEntryState(mutableStateOf(false), mutableStateOf(CashTipPage.COMPACT),
        mutableStateOf(null), mutableStateOf(0L), mutableStateOf(CashTipSign.PLUS), mutableStateOf(""))

    @Test fun `opening preselects latest and repeated dock taps preserve entry`() {
        val entry = entry()
        entry.show(9)
        entry.add(500)
        entry.show(8)
        assertEquals(9L, entry.selectedDeliveryId)
        assertEquals(500L, entry.totalCents)
    }
    @Test fun `back from each subpage returns compact then closes`() {
        for (page in listOf(CashTipPage.EXPANDED, CashTipPage.OTHER_AMOUNT)) {
            val entry = entry()
            entry.show(9)
            entry.page = page
            entry.back()
            assertTrue(entry.open)
            assertEquals(CashTipPage.COMPACT, entry.page)
            entry.back()
            assertFalse(entry.open)
        }
    }
    @Test fun `minus first then five dollars enters five dollars`() {
        val entry = entry()
        entry.show(9)
        entry.sign = CashTipSign.MINUS
        entry.add(500)
        assertEquals(500L, entry.totalCents)
        assertEquals(CashTipSign.MINUS, entry.sign)
    }
    @Test fun `every amount button adds under either sign`() {
        for (sign in CashTipSign.entries) for (cents in listOf(100L, 500L, 1000L, 2000L)) {
            val entry = entry()
            entry.show(9)
            entry.sign = sign
            entry.add(cents)
            assertEquals("$sign first tap of $cents", cents, entry.totalCents)
            entry.add(cents)
            assertEquals("$sign second tap of $cents", 2 * cents, entry.totalCents)
            assertEquals(sign, entry.sign)
        }
    }
    @Test fun `flipping the sign keeps the entered amount`() {
        val entry = entry()
        entry.show(9)
        entry.add(500); entry.add(100)
        entry.sign = CashTipSign.MINUS
        assertEquals(600L, entry.totalCents)
        entry.add(100)
        entry.sign = CashTipSign.PLUS
        assertEquals(700L, entry.totalCents)
    }
    @Test fun `Other enters its amount under either sign`() {
        for (sign in CashTipSign.entries) {
            val entry = entry()
            entry.show(9)
            entry.sign = sign
            entry.other(); entry.digit(3); entry.point(); entry.digit(5); entry.doneOther()
            assertEquals("$sign", 350L, entry.totalCents)
            assertEquals(sign, entry.sign)
            entry.add(100)
            assertEquals("$sign then a button", 450L, entry.totalCents)
        }
    }
    @Test fun `Other replaces fractional dollars exactly and limits cents to two digits`() {
        val entry = entry()
        entry.show(9); entry.add(100)
        entry.other(); entry.digit(2); entry.point(); entry.digit(3); entry.digit(5); entry.digit(9)
        assertEquals("2.35", entry.otherAmount)
        entry.doneOther()
        assertEquals(235L, entry.totalCents)
        assertEquals(CashTipPage.COMPACT, entry.page)
    }
    @Test fun `Other reopens empty and seventy cents replaces ten cents`() {
        val entry = entry()
        entry.show(9)
        entry.other(); entry.point(); entry.digit(1); entry.digit(0); entry.doneOther()
        entry.other()
        assertEquals("", entry.otherAmount)
        entry.point(); entry.digit(7); entry.digit(0); entry.doneOther()
        assertEquals(70L, entry.totalCents)
    }
    @Test fun `Other replaces in minus mode and empty Done keeps the amount`() {
        val entry = entry()
        entry.show(9); entry.add(500); entry.sign = CashTipSign.MINUS
        entry.other(); entry.digit(2); entry.doneOther()
        assertEquals(200L, entry.totalCents)
        assertEquals(CashTipSign.MINUS, entry.sign)
        entry.other(); entry.doneOther()
        assertEquals(200L, entry.totalCents)
        assertEquals(CashTipPage.COMPACT, entry.page)
        assertEquals(CashTipSign.MINUS, entry.sign)
    }
    @Test fun `empty Done keeps five dollars but an explicit zero replaces it`() {
        val entry = entry()
        entry.show(9); entry.add(500)
        entry.other(); entry.doneOther()
        assertEquals(500L, entry.totalCents)
        assertEquals(CashTipPage.COMPACT, entry.page)
        entry.other(); entry.digit(2); entry.backspace(); entry.doneOther()
        assertEquals(500L, entry.totalCents)
        entry.other(); entry.digit(0); entry.doneOther()
        assertEquals(0L, entry.totalCents)
    }
    @Test fun `Other replacement remains bounded at the money entry limit`() {
        val entry = entry()
        entry.show(9); entry.add(100)
        entry.other(); repeat(7) { entry.digit(9) }; entry.point(); repeat(3) { entry.digit(9) }
        entry.doneOther()
        assertEquals(CashTipEntryState.MAX_CENTS, entry.totalCents)
    }
    @Test fun `point first and backspace work without a system keyboard`() {
        val entry = entry()
        entry.show(null); entry.other(); entry.point(); entry.digit(7); entry.digit(5); entry.backspace(); entry.digit(0)
        assertEquals("0.70", entry.otherAmount)
        entry.doneOther()
        assertEquals(70L, entry.totalCents)
    }
    @Test fun `expanded selection returns to compact and preserves amount`() {
        val entry = entry()
        entry.show(9); entry.add(500); entry.page = CashTipPage.EXPANDED
        entry.select(4)
        assertEquals(4L, entry.selectedDeliveryId)
        assertEquals(CashTipPage.COMPACT, entry.page)
        assertEquals(500L, entry.totalCents)
    }
    @Test fun `a fresh open resets page total and sign`() {
        val entry = entry()
        entry.show(9); entry.add(500); entry.sign = CashTipSign.MINUS; entry.open = false
        entry.show(8)
        assertEquals(0L, entry.totalCents)
        assertEquals(CashTipSign.PLUS, entry.sign)
        assertEquals(8L, entry.selectedDeliveryId)
    }
    @Test fun `large entries remain bounded`() {
        val entry = entry()
        entry.show(9)
        repeat(11) { entry.add(10_000_000) }
        assertEquals(CashTipEntryState.MAX_CENTS, entry.totalCents)
    }
    @Test fun `a reopened entry has a new completion identity`() {
        val entry = entry()
        entry.show(9)
        val first = entry.entryId
        entry.show(9)
        assertEquals(first, entry.entryId)
        entry.back()
        entry.show(9)
        assertTrue(entry.entryId > first)
    }

}
