// STUB, to be replaced: POST /segment and POST /align, on the :segment module.

package indextranslator.server.segment

import indextranslator.api.FeatureStatus
import indextranslator.api.SegmentHealth
import indextranslator.core.Config
import indextranslator.core.Line
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope

class SegmentFeature(private val config: Config, private val line: Line, private val scope: CoroutineScope) {
    fun segmentHealth(): SegmentHealth = SegmentHealth(FeatureStatus.Unavailable, "not implemented yet", maxChars = 20_000)

    fun alignHealth(): SegmentHealth = SegmentHealth(FeatureStatus.Unavailable, "not implemented yet", maxChars = 20_000)

    /** Models of turned-on features that are missing (`sat-3l-sm`, `labse`). */
    fun missingModels(): List<String> = emptyList()

    suspend fun segment(call: ApplicationCall): Unit = TODO()

    suspend fun align(call: ApplicationCall): Unit = TODO()

    suspend fun stop() {}
}
