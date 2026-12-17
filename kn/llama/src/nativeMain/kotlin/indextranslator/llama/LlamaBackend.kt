// libllama's process-wide state: initialized once however many threads use it (the translation engine and the
// segmentation thread's LaBSE encoder), with llama.cpp's debug output dropped from the log.

package indextranslator.llama

import indextranslator.llama.capi.GGML_LOG_LEVEL_CONT
import indextranslator.llama.capi.GGML_LOG_LEVEL_DEBUG
import indextranslator.llama.capi.GGML_LOG_LEVEL_INFO
import indextranslator.llama.capi.ggml_log_level
import indextranslator.llama.capi.llama_backend_init
import indextranslator.llama.capi.llama_log_set
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr
import kotlin.concurrent.AtomicInt

object LlamaBackend {
    // An object is initialized once, on first use, whichever thread gets there first
    init {
        llama_log_set(staticCFunction(::logLine), null)
        llama_backend_init()
    }

    /** Initializes libllama once (this object's initializer); safe from any thread. */
    fun init() = Unit
}

/** The level of the last line, which a continuation (GGML_LOG_LEVEL_CONT) keeps. */
private val lastLevel = AtomicInt(GGML_LOG_LEVEL_INFO.toInt())

private fun logLine(
    level: ggml_log_level,
    text: CPointer<ByteVar>?,
    @Suppress("UNUSED_PARAMETER") user: COpaquePointer?,
) {
    val effective = if (level ==
        GGML_LOG_LEVEL_CONT
    ) {
        lastLevel.value.toUInt()
    } else {
        level.also { lastLevel.value = it.toInt() }
    }
    if (effective != GGML_LOG_LEVEL_DEBUG && text != null) {
        fputs(text.toKString(), stderr)
        fflush(stderr)
    }
}
