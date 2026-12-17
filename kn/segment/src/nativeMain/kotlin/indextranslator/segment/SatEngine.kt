// SaT (sat-3l-sm) on libsat, the forward pass of the pinned model in Zig (src/sat-engine.zig), called through cinterop
// (sat.def). The library runs its own pool of threads. Only the pinned `model.onnx` runs: the weights are read from
// fixed offsets (SatTensors.kt), not by parsing the file, so the file's size and a hash of its graph are checked first.
// `run` blocks its thread: it is called from the segmentation thread only.
//
// Each row runs on its own, cut at its last unmasked token (masked keys get -65504 before the softmax, which comes
// out as exactly 0, so the cut changes nothing for the tokens kept); the logits of the padding are left 0.

package indextranslator.segment

import cnames.structs.sat_engine
import indextranslator.segment.sat.sat_config
import indextranslator.segment.sat.sat_create
import indextranslator.segment.sat.sat_destroy
import indextranslator.segment.sat.sat_prepare
import indextranslator.segment.sat.sat_run
import indextranslator.segment.sat.sat_slot
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.fstat
import platform.posix.open
import platform.posix.pread
import platform.posix.stat

/** The longest sequence the engine's buffers hold. */
internal const val SAT_MAX_SEQUENCE = 512

/** FNV-1a, 64 bits. */
private fun fnv1a(bytes: ByteArray): Long {
    var hash = -3750763034362895579L // 0xcbf29ce484222325
    for (b in bytes) {
        hash = (hash xor (b.toLong() and 0xFF)) * 0x100000001b3L
    }
    return hash
}

internal class SatEngine private constructor(private var handle: CPointer<sat_engine>?) :
    RunModel,
    AutoCloseable {
    override fun run(ids: LongArray, mask: FloatArray, rows: Int, width: Int): FloatArray {
        val engine = checkNotNull(handle) { "the segmentation engine is closed" }
        require(width <= SAT_MAX_SEQUENCE) { "sequences are at most $SAT_MAX_SEQUENCE tokens, got $width" }
        val out = FloatArray(rows * width)
        if (out.isEmpty()) return out
        val status = ids.usePinned { i ->
            mask.usePinned { m ->
                out.usePinned { o ->
                    sat_run(engine, i.addressOf(0), m.addressOf(0), rows.convert(), width.convert(), o.addressOf(0))
                }
            }
        }
        check(status == 0) { "libsat: sat_run failed" }
        return out
    }

    override fun close() {
        handle?.let(::sat_destroy)
        handle = null
    }

    companion object {
        /** The tunables libsat was built with, for a log line. */
        fun config(): String = sat_config()?.toKString().orEmpty()

        /**
         * Reads the model into memory the library allocated and starts `threads - 1` threads beside the caller's.
         * Synchronous; throws when the file is not the pinned export.
         */
        fun load(modelPath: String, threads: Int): SatEngine {
            val engine = sat_create(maxOf(1, threads).convert()) ?: error("libsat: out of memory")
            val fd = open(modelPath, O_RDONLY)
            try {
                check(fd >= 0) { "cannot open $modelPath" }
                val size = memScoped {
                    val info = alloc<stat>()
                    check(fstat(fd, info.ptr) == 0) { "cannot read $modelPath" }
                    info.st_size
                }
                check(size == SAT_MODEL_SIZE) {
                    "$modelPath: $size bytes, expected the pinned sat-3l-sm export ($SAT_MODEL_SIZE)"
                }
                val header = ByteArray(SAT_HEADER_BYTES)
                header.usePinned { readFully(fd, it.addressOf(0), SAT_HEADER_BYTES.toLong(), 0) }
                check(fnv1a(header) == SAT_HEADER_HASH) {
                    "$modelPath: not the pinned sat-3l-sm export (its graph differs)"
                }
                SAT_TENSORS.forEachIndexed { i, tensor ->
                    val at = sat_slot(engine, i.convert(), tensor.bytes.convert()) ?: error("libsat: out of memory")
                    readFully(fd, at.reinterpret(), tensor.bytes, tensor.offset)
                }
                // Rewrites the weights into the layout the kernels read and starts the threads.
                val status = sat_prepare(engine)
                check(status == 0) { "libsat: sat_prepare failed ($status)" }
                return SatEngine(engine)
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                // Destroys the engine, then rethrows
                sat_destroy(engine)
                throw e
            } finally {
                if (fd >= 0) close(fd)
            }
        }

        private fun readFully(fd: Int, into: CPointer<ByteVar>, bytes: Long, position: Long) {
            var done = 0L
            while (done < bytes) {
                val n = pread(fd, into + done, (bytes - done).convert(), position + done)
                if (n < 0L && errno == EINTR) continue
                check(n > 0) { "the model file ended early" }
                done += n
            }
        }
    }
}
