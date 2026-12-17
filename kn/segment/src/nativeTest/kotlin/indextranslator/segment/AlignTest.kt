package indextranslator.segment

import indextranslator.api.AlignUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class AlignTest {
    private fun unit(paragraphs: Boolean) = if (paragraphs) AlignUnit.Paragraphs else AlignUnit.Sentences

    @Test
    fun searchMatchesTheBunServer() {
        for (case in ALIGN_CASES) {
            val pairs = alignSentences(
                Sentences(case.source, case.sourceLengths),
                Sentences(case.target, case.targetLengths),
                unit(case.paragraphs),
            )
            assertEquals(case.pairs, pairs.map { Triple(it.source, it.target, it.similarity) }, case.name)
        }
    }

    @Test
    fun everyItemIsInExactlyOnePair() {
        for (case in ALIGN_CASES) {
            val pairs = alignSentences(
                Sentences(case.source, case.sourceLengths),
                Sentences(case.target, case.targetLengths),
                unit(case.paragraphs),
            )
            assertEquals(case.source.indices.toList(), pairs.flatMap { it.source }, case.name)
            assertEquals(case.target.indices.toList(), pairs.flatMap { it.target }, case.name)
        }
    }

    @Test
    fun paragraphsAreReadByTheirOpening() {
        val read = openings(PARAGRAPH_SOURCE, PARAGRAPH_TARGET)
        assertEquals(OPENINGS_SOURCE, read.source)
        assertEquals(OPENINGS_TARGET, read.target)
    }

    @Test
    fun paragraphsAreWeighedByWhatTheyTranslate() {
        val lengths = translatedLengths(PARAGRAPH_SOURCE, PARAGRAPH_TARGET)
        assertEquals(TRANSLATED_LENGTHS_SOURCE, lengths.source)
        assertEquals(TRANSLATED_LENGTHS_TARGET, lengths.target)
        assertEquals(LENGTHS_OF_SOURCE, PARAGRAPH_SOURCE.map(::lengthOf))
    }
}
