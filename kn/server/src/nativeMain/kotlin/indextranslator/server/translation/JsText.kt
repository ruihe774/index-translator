// JavaScript's notion of whitespace, which the Bun server's prompts and output cleaning are written with: Kotlin's
// `isWhitespace` differs at the edges (U+FEFF is white space here, U+001C to U+001F are not), and prompts and token
// counts must be identical.

package indextranslator.server.translation

/** Characters of ECMAScript's WhiteSpace and LineTerminator. */
internal fun Char.isJsSpace(): Boolean = when (this) {
    '\t', '\n', '\u000B', '\u000C', '\r', ' ', '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F',
    '\u3000', '\uFEFF',
    -> true

    else -> this in '\u2000'..'\u200A'
}

/** `String.prototype.trim`. */
internal fun String.jsTrim(): String = trim { it.isJsSpace() }

/** `String.prototype.trimStart`. */
internal fun String.jsTrimStart(): String = trimStart { it.isJsSpace() }

/** `String.prototype.trimEnd`. */
internal fun String.jsTrimEnd(): String = trimEnd { it.isJsSpace() }
