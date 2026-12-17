package indextranslator.llama

/**
 * Decodes UTF-8 that arrives in pieces (a token's bytes may end inside a character): what is complete comes out,
 * the rest is held until its last byte arrives. A malformed sequence becomes U+FFFD.
 */
class Utf8Stream {
    private var held = ByteArray(0)

    fun push(bytes: ByteArray): String {
        if (bytes.isEmpty() && held.isEmpty()) return ""
        val all = held + bytes
        val complete = all.size - incompleteTail(all)
        held = all.copyOfRange(complete, all.size)
        return all.decodeToString(0, complete)
    }

    /** How many bytes at the end are the start of a character that has not arrived whole. */
    private fun incompleteTail(bytes: ByteArray): Int {
        // A character has at most 4 bytes: look at the last 3 for its lead byte
        for (back in 1..minOf(3, bytes.size)) {
            val b = bytes[bytes.size - back].toInt() and 0xFF
            when {
                b and 0xC0 == 0x80 -> continue

                // a continuation byte: the lead is further back
                else -> {
                    val needed = when {
                        b and 0xE0 == 0xC0 -> 2
                        b and 0xF0 == 0xE0 -> 3
                        b and 0xF8 == 0xF0 -> 4
                        else -> 1
                    }
                    return if (needed > back) back else 0
                }
            }
        }
        return 0
    }
}
