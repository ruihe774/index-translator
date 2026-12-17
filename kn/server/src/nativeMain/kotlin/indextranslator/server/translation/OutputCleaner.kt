package indextranslator.server.translation

private const val THINK_OPEN = "<think>"
private const val THINK_CLOSE = "</think>"

/**
 * Cleans the model output while streaming: drops a leading (normally empty) thinking block and the whitespace at
 * either end, neither of which is part of the translation.
 */
class OutputCleaner {
    private var head = ""
    private var inBody = false
    private var held = ""

    fun push(piece: String): String {
        var text = piece
        if (!inBody) {
            head = (head + text).jsTrimStart()
            if (head.startsWith(THINK_OPEN)) {
                val end = head.indexOf(THINK_CLOSE)
                if (end == -1) return ""
                head = head.substring(end + THINK_CLOSE.length).jsTrimStart()
            }
            if (head.isEmpty() || THINK_OPEN.startsWith(head)) return ""
            text = head
            inBody = true
        } else {
            text = held + text
        }
        val body = text.jsTrimEnd()
        held = text.substring(body.length)
        return body
    }

    /** Output held back because it could still have turned out to be a thinking tag. */
    fun flush(): String {
        if (inBody || head.startsWith(THINK_OPEN)) return ""
        inBody = true
        return head.jsTrimEnd()
    }
}
