package indextranslator.server.translation

import indextranslator.core.CONTEXT_MARGIN
import kotlin.test.Test
import kotlin.test.assertEquals

class OutputBudgetTest {
    @Test
    fun theContextBudgetLeavesTheMarginAndNeverGoesNegative() {
        assertEquals(8192 - 1000 - CONTEXT_MARGIN, contextBudget(8192, 1000))
        assertEquals(0, contextBudget(8192, 8192 - CONTEXT_MARGIN))
        assertEquals(0, contextBudget(8192, 9000))
    }

    @Test
    fun theDefaultCapIsFourTimesThePromptPlusFiveHundredAndTwelve() {
        assertEquals(4 * 100 + 512, outputCap(100, null, 100_000))
    }

    @Test
    fun aRequestedCapReplacesTheDefault() {
        assertEquals(10, outputCap(100, 10, 100_000))
        assertEquals(50_000, outputCap(100, 50_000, 100_000))
    }

    @Test
    fun noCapExceedsWhatTheContextHasLeft() {
        assertEquals(300, outputCap(100, null, 300))
        assertEquals(300, outputCap(100, Long.MAX_VALUE, 300))
    }
}
