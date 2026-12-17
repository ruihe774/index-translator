package indextranslator.segment

import indextranslator.core.Config
import indextranslator.core.exists
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString

/** The repository's models directory, found from the test's working directory; null when it is not there. */
internal val modelsDir: Path? = listOf("../../models", "../models", "models").map(::Path).firstOrNull { it.exists() }

internal fun modelFile(vararg parts: String): Path? =
    modelsDir?.let { dir -> parts.fold(dir) { path, part -> Path(path, part) } }?.takeIf { it.exists() }

internal fun readModelText(vararg parts: String): String? =
    modelFile(*parts)?.let { SystemFileSystem.source(it).buffered().use { source -> source.readString() } }

/** The settings of a test: the repository's models, nothing else changed. */
internal fun testConfig(idleUnload: Int = 0): Config =
    Config.load(emptyMap(), root = Path(checkNotNull(modelsDir) { "no models directory" }, ".."))
        .copy(segmentIdleUnload = idleUnload)
