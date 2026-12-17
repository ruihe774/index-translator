// The engines end to end: libsat on the SaT model and libllama on LaBSE, against what the Bun server answers
// (Vectors.kt, from tools/gen_vectors.ts). Skipped when the models are not installed.

package indextranslator.segment

import indextranslator.api.AlignUnit
import indextranslator.api.FeatureStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SegmenterTest {
    private val installed = listOf("sat-3l-sm" to "model.onnx", "labse" to "model.gguf").all { (dir, file) ->
        modelFile(dir, file) !=
            null
    }

    private fun withSegmenter(idleUnload: Int = 0, block: suspend (Segmenter) -> Unit) {
        if (!installed) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val segmenter = Segmenter(testConfig(idleUnload), scope)
        try {
            runBlocking { block(segmenter) }
        } finally {
            runBlocking { segmenter.stop() }
            scope.cancel()
        }
    }

    @Test
    fun loadsOnTheFirstRequest() = withSegmenter { segmenter ->
        assertEquals(FeatureStatus.Stopped, segmenter.sentences.state)
        segmenter.segment(listOf("One."))
        assertEquals(FeatureStatus.Ready, segmenter.sentences.state)
        // Alignment's model is a separate one
        assertEquals(FeatureStatus.Stopped, segmenter.aligner.state)
    }

    @Test
    fun boundariesMatchTheBunServer() = withSegmenter { segmenter ->
        val answers = segmenter.segment(SEGMENT_CASES.map { it.text })
        SEGMENT_CASES.zip(answers).forEach { (case, got) ->
            assertEquals(case.offsets, got.offsets, "offsets of ${case.text.take(40)}")
            // Three significant digits of a probability the engines computed alike up to rounding noise
            case.probabilities.zip(got.probabilities).forEach { (expected, actual) ->
                assertTrue(
                    abs(expected - actual) <= expected * 0.0021 + 1e-9,
                    "${case.text.take(40)}: $expected, got $actual",
                )
            }
        }
    }

    @Test
    fun alignmentMatchesTheBunServer() = withSegmenter { segmenter ->
        for (case in ENGINE_ALIGN_CASES) {
            val unit = if (case.paragraphs) AlignUnit.Paragraphs else AlignUnit.Sentences
            val pairs = segmenter.align(unit, case.source, case.target)
            assertEquals(
                case.pairs.map {
                    it.first to it.second
                },
                pairs.map { it.source to it.target },
                case.source.first(),
            )
            case.pairs.zip(pairs).forEach { (expected, got) ->
                assertTrue(
                    abs(expected.third - got.similarity) <= 0.0011,
                    "similarity $expected, got ${got.similarity}",
                )
            }
        }
    }

    @Test
    fun aCancelledRequestStopsAndTheNextOneRuns() = withSegmenter { segmenter ->
        val texts = List(200) { "Text $it. ".repeat(40) }
        val job = CoroutineScope(Dispatchers.Default).launch { segmenter.segment(texts) }
        delay(300)
        job.cancel()
        withTimeout(60_000) {
            val ends = segmenter.segment(listOf("After. That."))
            assertEquals(listOf(6, 12), ends.single().offsets.take(2))
        }
    }

    @Test
    fun aModelIsFreedWhenIdleAndLoadedAgain() = withSegmenter(idleUnload = 1) { segmenter ->
        segmenter.segment(listOf("One."))
        assertEquals(FeatureStatus.Ready, segmenter.sentences.state)
        delay(2_500)
        assertEquals(FeatureStatus.Stopped, segmenter.sentences.state)
        assertEquals(listOf(4), segmenter.segment(listOf("One.")).single().offsets)
        assertEquals(FeatureStatus.Ready, segmenter.sentences.state)
    }

    @Test
    fun missingFilesMakeTheFeatureUnavailable() {
        if (modelsDir == null) return
        val config = testConfig().copy(segmentModelDir = Path("/nonexistent/sat"), align = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val segmenter = Segmenter(config, scope)
        assertEquals(FeatureStatus.Unavailable, segmenter.sentences.state)
        assertTrue(segmenter.sentences.error!!.contains("--model sat-3l-sm"))
        assertEquals("sentence alignment is turned off (ALIGN=0)", segmenter.aligner.error)
        assertEquals(listOf("sat-3l-sm"), missingSegmentModels(config))
        assertFailsWith<SegmentException> { runBlocking { segmenter.segment(listOf("x")) } }
        scope.cancel()
    }
}
