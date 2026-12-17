package indextranslator.core

import platform.posix.fflush
import platform.posix.fprintf
import platform.posix.stderr

/** One line on stderr, `[tag] message`, as the Bun server writes its log. */
fun log(tag: String, message: String) {
    fprintf(stderr, "%s\n", "[$tag] $message")
    fflush(stderr)
}
