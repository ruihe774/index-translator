package indextranslator.segment

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UnicodeTest {
    private fun hex(s: String) = s.codePoints().joinToString(" ") { it.toString(16) }

    private fun nfkc(s: String) = Nfkc.normalize(s.codePoints()).fromCodePoints()

    @Test
    fun nfkcAgreesWithJavaScript() {
        for (case in TOKEN_CASES) {
            assertEquals(hex(case.nfkc), hex(nfkc(case.text)), "NFKC of ${hex(case.text)}")
        }
    }

    @Test
    fun composesAndReorders() {
        // e + acute composes; marks sort by combining class; Hangul jamo compose; ligatures are compatibility forms
        assertEquals("\u00e9", nfkc("e\u0301"))
        assertEquals("\u1e69", nfkc("\u1e9b\u0323"))
        assertEquals("\ud55c", nfkc("\u1112\u1161\u11ab"))
        assertEquals("fi", nfkc("\ufb01"))
    }

    @Test
    fun codePointsOfSurrogates() {
        assertEquals(listOf(0x1F600, 'a'.code, 0xD800), "\ud83d\ude00a\ud800".codePoints().toList())
        assertEquals("\ud83d\ude00", codePointString(0x1F600))
    }

    @Test
    fun propertySets() {
        assertTrue(0x301 in Unicode.mark)
        assertTrue('a'.code !in Unicode.mark)
        assertTrue('.'.code in Unicode.punctuation)
        assertTrue(0xFEFF in Unicode.space)
        assertTrue(0xA0 in Unicode.whiteSpace)
        assertTrue(0x41 in Unicode.latin && 0x4E2D !in Unicode.latin)
        assertTrue(0xBD in Unicode.number)
        assertEquals("a b", " \u00a0a b\u3000 ".trimJs())
    }
}
