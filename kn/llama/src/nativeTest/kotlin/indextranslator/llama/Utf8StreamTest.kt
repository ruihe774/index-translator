package indextranslator.llama

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What `new TextDecoder("utf-8").decode(bytes, { stream: true })` yields for the same pieces. */
class Utf8StreamTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** One character of each length: a, e acute, euro sign, a CJK ideograph, a 4-byte emoji. */
    private val samples =
        listOf(
            bytes(0x61),
            bytes(0xC3, 0xA9),
            bytes(0xE2, 0x82, 0xAC),
            bytes(0xE4, 0xB8, 0xAD),
            bytes(0xF0, 0x9F, 0x98, 0x80),
        )

    private val replacement = bytes(0xEF, 0xBF, 0xBD).decodeToString()

    private fun decode(vararg pieces: ByteArray): List<String> = Utf8Stream().let { stream -> pieces.map(stream::push) }

    @Test
    fun aCharacterSplitAtEveryBytePositionComesOutWholeAndOnce() {
        for (sample in samples) {
            val whole = sample.decodeToString()
            for (cut in 0..sample.size) {
                val out = decode(sample.copyOfRange(0, cut), sample.copyOfRange(cut, sample.size))
                val label = "${sample.size} bytes cut at $cut"
                assertEquals(whole, out.joinToString(""), label)
                // Nothing is released before the last byte arrives, and no replacement character appears
                assertTrue(out[0].isEmpty() || cut == sample.size, label)
                assertTrue(replacement !in out.joinToString(""), label)
            }
        }
    }

    @Test
    fun aCharacterArrivingOneByteAtATimeIsHeldUntilComplete() {
        for (sample in samples) {
            val out = decode(*Array(sample.size) { byteArrayOf(sample[it]) })
            assertEquals(List(sample.size - 1) { "" } + sample.decodeToString(), out)
        }
    }

    @Test
    fun completeTextBeforeASplitCharacterIsNotHeldBack() {
        val euro = samples[2]
        val bytes = "ab".encodeToByteArray() + euro
        assertEquals(listOf("ab", euro.decodeToString()), decode(bytes.copyOfRange(0, 4), bytes.copyOfRange(4, 5)))
    }

    @Test
    fun emptyPiecesChangeNothing() {
        val euro = samples[2]
        assertEquals(
            listOf("", "", "", euro.decodeToString()),
            decode(byteArrayOf(), euro.copyOfRange(0, 2), byteArrayOf(), euro.copyOfRange(2, 3)),
        )
    }

    @Test
    fun malformedBytesBecomeReplacementCharacters() {
        // A lone continuation byte, and a lead whose continuation never comes
        assertEquals("a" + replacement + "b", decode(bytes(0x61, 0x80, 0x62)).single())
        assertEquals(replacement + "b", decode(bytes(0xE2, 0x82), bytes(0x62)).joinToString(""))
    }
}
