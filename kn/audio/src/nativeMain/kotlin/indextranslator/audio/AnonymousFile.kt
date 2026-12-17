// Uploads kept in anonymous files: created in a temporary directory and unlinked at once, so only the open descriptor
// reaches the data, and the system frees it when the descriptor is closed or the process ends, a crash included (an
// engine can take the process down). A descriptor belongs to the process, so the speech thread reads what a request
// wrote.

package indextranslator.audio

import kotlinx.atomicfu.atomic
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_RDWR
import platform.posix.close
import platform.posix.errno
import platform.posix.fstat
import platform.posix.getenv
import platform.posix.open
import platform.posix.pread
import platform.posix.stat
import platform.posix.strerror
import platform.posix.unlink
import platform.posix.write
import kotlin.uuid.Uuid

private val openFiles = atomic(0)

/** How many anonymous files are open; tests count them. */
fun openAnonymousFiles(): Int = openFiles.value

/**
 * Where the files go, in order of preference: `TMPDIR` when it is set, /var/tmp, which is on disk where /tmp is often a
 * tmpfs in RAM (Fedora, Arch) that a queue of large uploads would fill, and /tmp. The files have no name, so that
 * /var/tmp outlives a reboot does not matter.
 */
private fun directories(): List<String> =
    listOfNotNull(getenv("TMPDIR")?.toKString()?.takeIf { it.isNotEmpty() }, "/var/tmp", "/tmp").distinct()

private fun reason(): String = strerror(errno)?.toKString() ?: "error $errno"

/** A file with no name; [fd] is what [readAll] reads, on any thread, until [close]. */
class AnonymousFile private constructor(val fd: Int) : AutoCloseable {
    private val closed = atomic(false)

    /** The whole content, read from its start whatever its position. Blocks. */
    fun readAll(): ByteArray {
        val size = memScoped {
            val info = alloc<stat>()
            if (fstat(fd, info.ptr) != 0) throw fail("fstat failed: ${reason()}")
            info.st_size
        }
        val bytes = ByteArray(size.toInt())
        var at = 0
        bytes.usePinned { pinned ->
            while (at < bytes.size) {
                val n = pread(fd, pinned.addressOf(at), (bytes.size - at).convert(), at.convert()).toInt()
                if (n < 0 && errno == EINTR) continue
                if (n < 0) throw fail("reading the file failed: ${reason()}")
                if (n == 0) throw fail("the file ended before its size")
                at += n
            }
        }
        return bytes
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            close(fd)
            openFiles.decrementAndGet()
        }
    }

    companion object {
        private fun fail(message: String) = IllegalStateException(message)

        /** A new file in `dir` holding `bytes`; throws when it cannot be made or written there. */
        private fun writeIn(dir: String, bytes: ByteArray): AnonymousFile {
            val path = "$dir/index-translator-${Uuid.random()}"
            val fd = open(path, O_RDWR or O_CREAT or O_EXCL or O_CLOEXEC, 0b110_000_000)
            if (fd < 0) throw fail("cannot create $path: ${reason()}")
            try {
                unlink(path)
                var at = 0
                bytes.usePinned { pinned ->
                    while (at < bytes.size) {
                        val n = write(fd, pinned.addressOf(at), (bytes.size - at).convert()).toInt()
                        if (n < 0 && errno == EINTR) continue
                        if (n < 0) throw fail("cannot write $path: ${reason()}")
                        at += n
                    }
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                // Closes the descriptor, then rethrows
                close(fd)
                throw e
            }
            openFiles.incrementAndGet()
            return AnonymousFile(fd)
        }

        /**
         * Writes `bytes` to a new anonymous file, in the first of the temporary directories where that works: one that
         * is missing, read-only, not ours to write or full is passed over. When none works, throws the first error.
         */
        fun create(bytes: ByteArray): AnonymousFile {
            var first: Throwable? = null
            for (dir in directories()) {
                try {
                    return writeIn(dir, bytes)
                } catch (e: IllegalStateException) {
                    first = first ?: e
                }
            }
            throw first ?: IllegalStateException("no temporary directory")
        }
    }
}
