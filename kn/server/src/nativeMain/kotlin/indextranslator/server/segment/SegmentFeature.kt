// POST /segment and POST /align, on the :segment module: one thread holds both models (SaT for sentence ends, LaBSE
// for matching a source with its translation), behind one waiting line.

package indextranslator.server.segment

import indextranslator.api.AlignUnit
import indextranslator.api.Alignment
import indextranslator.api.ErrorCode
import indextranslator.api.FeatureStatus
import indextranslator.api.SegmentHealth
import indextranslator.api.Segmentation
import indextranslator.core.Config
import indextranslator.core.LazyModel
import indextranslator.core.Line
import indextranslator.core.invalid
import indextranslator.core.optionalStringList
import indextranslator.core.present
import indextranslator.core.unavailable
import indextranslator.core.withTicket
import indextranslator.segment.MAX_ALIGN_CHARS
import indextranslator.segment.MAX_ALIGN_SENTENCES
import indextranslator.segment.MAX_SEGMENT_CHARS
import indextranslator.segment.MAX_SEGMENT_TEXTS
import indextranslator.segment.Segmenter
import indextranslator.segment.missingSegmentModels
import indextranslator.server.receiveJsonObject
import indextranslator.server.untilClientGone
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SegmentFeature(private val config: Config, private val line: Line, scope: CoroutineScope) {
    private val segmenter = Segmenter(config, scope)

    private fun health(slot: LazyModel, maxChars: Int) = SegmentHealth(slot.state, slot.error, maxChars)

    fun segmentHealth(): SegmentHealth = health(segmenter.sentences, MAX_SEGMENT_CHARS)

    fun alignHealth(): SegmentHealth = health(segmenter.aligner, MAX_ALIGN_CHARS)

    /** Models of turned-on features that are missing (`sat-3l-sm`, `labse`). */
    fun missingModels(): List<String> = missingSegmentModels(config)

    suspend fun segment(call: ApplicationCall) {
        val texts = parseSegmentRequest(call.receiveJsonObject())
        // The first request loads the model
        val segmented = call.untilClientGone { line.withTicket { segmenter.segment(texts) } }
        call.respond(Segmentation(segmented))
    }

    suspend fun align(call: ApplicationCall) {
        val request = parseAlignRequest(call.receiveJsonObject())
        val pairs = call.untilClientGone {
            line.withTicket { segmenter.align(request.unit, request.source, request.target) }
        }
        call.respond(Alignment(pairs))
    }

    suspend fun stop() = segmenter.stop()

    private fun parseSegmentRequest(body: JsonObject): List<String> {
        val texts = body.optionalStringList("texts")
        if (texts == null || texts.isEmpty() || texts.size > MAX_SEGMENT_TEXTS) {
            throw invalid("texts must be an array of 1 to $MAX_SEGMENT_TEXTS strings", "texts")
        }
        if (texts.sumOf { it.length } > MAX_SEGMENT_CHARS) {
            throw invalid("texts must hold at most $MAX_SEGMENT_CHARS UTF-16 code units in all", "texts")
        }
        if (segmenter.sentences.state == FeatureStatus.Unavailable) {
            throw unavailable(
                ErrorCode.SegmentUnavailable,
                segmenter.sentences.error ?: "sentence segmentation is not available",
            )
        }
        return texts
    }

    private class AlignRequest(val unit: AlignUnit, val source: List<String>, val target: List<String>)

    private fun parseAlignRequest(body: JsonObject): AlignRequest {
        val unit = when (val raw = body.present("unit")) {
            null -> AlignUnit.Sentences

            else -> when ((raw as? JsonPrimitive)?.takeIf { it.isString }?.content) {
                "sentences" -> AlignUnit.Sentences
                "paragraphs" -> AlignUnit.Paragraphs
                else -> throw invalid("unit must be sentences or paragraphs", "unit")
            }
        }
        fun side(field: String): List<String> {
            val items = body.optionalStringList(field)
            if (items == null || items.isEmpty() || items.size > MAX_ALIGN_SENTENCES) {
                throw invalid("$field must be an array of 1 to $MAX_ALIGN_SENTENCES strings", field)
            }
            return items
        }
        val source = side("source")
        val target = side("target")
        // Only paragraphs' openings are read, so their length is bounded by the body limit alone.
        if (unit == AlignUnit.Sentences && (source + target).sumOf { it.length } > MAX_ALIGN_CHARS) {
            throw invalid("source and target must hold at most $MAX_ALIGN_CHARS UTF-16 code units in all", "source")
        }
        if (segmenter.aligner.state == FeatureStatus.Unavailable) {
            throw unavailable(ErrorCode.AlignUnavailable, segmenter.aligner.error ?: "alignment is not available")
        }
        return AlignRequest(unit, source, target)
    }
}
