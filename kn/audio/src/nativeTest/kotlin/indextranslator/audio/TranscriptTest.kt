package indextranslator.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val RATE = 100

class TranscriptTest {
    @Test
    fun a_recording_that_is_mostly_speech_or_has_none_found_is_transcribed_whole() {
        // 30% silence is not more than TRIM_SILENCE_SHARE.
        assertNull(cutPlan(listOf(0L until 700L), 1000, RATE))
        assertNull(cutPlan(emptyList(), 1000, RATE))
    }

    @Test
    fun long_silences_are_cut_out_with_speech_padded_by_0_2_s_and_joined_by_0_5_s() {
        assertEquals(
            listOf(Piece(80, 220, 0), Piece(980, 1120, 190)),
            cutPlan(listOf(100L until 200L, 1000L until 1100L), 2000, RATE),
        )
    }

    @Test
    fun stretches_closer_than_the_joining_silence_stay_one_piece() {
        assertEquals(
            listOf(Piece(80, 320, 0), Piece(1780, 1920, 290)),
            cutPlan(listOf(100L until 200L, 250L until 300L, 1800L until 1900L), 2000, RATE),
        )
    }

    private val plan = listOf(Piece(80, 220, 0), Piece(980, 1120, 190))

    @Test
    fun the_pieces_are_laid_out_with_silence_between_them() {
        val cut = cutAudio(FloatArray(2000) { it.toFloat() }, plan)
        assertEquals(330, cut.size)
        assertEquals(
            listOf(80f, 219f, 0f, 0f, 980f, 1119f),
            listOf(cut[0], cut[139], cut[140], cut[189], cut[190], cut[329]),
        )
    }

    @Test
    fun times_inside_a_piece_map_back_and_times_in_a_joining_silence_go_to_the_nearer_edge() {
        assertEquals(0.8, toOriginal(0.0, plan, RATE))
        assertEquals(1.8, toOriginal(1.0, plan, RATE))
        assertEquals(2.2, toOriginal(1.45, plan, RATE))
        assertEquals(9.8, toOriginal(1.85, plan, RATE))
        assertEquals(9.9, toOriginal(2.0, plan, RATE), 1e-9)
        assertEquals(11.2, toOriginal(5.0, plan, RATE))
        assertEquals(3.0, toOriginal(3.0, emptyList(), RATE))
    }

    @Test
    fun a_segment_is_answered_once_the_next_one_begins_or_at_the_end() {
        val reader = SegmentReader()
        val text = "[0.00][S01]Hello there.[1.52][1.60][S02]こんにちは[3.00]"
        // A piece at a time, cut wherever: here every UTF-16 unit, as MOSS's pieces are cut anywhere.
        val got = text.map { reader.push(it.toString()) }.flatten()
        assertEquals(listOf(Segment(0.0, 1.52, "S01", "Hello there.")), got)
        assertEquals(listOf(Segment(1.6, 3.0, "S02", "こんにちは")), reader.end())
        assertEquals(emptyList(), reader.end())
    }

    @Test
    fun an_empty_or_backwards_segment_is_dropped() {
        val reader = SegmentReader()
        reader.push("[1.0][S01] [2.0][3.0][S01]x[2.5][4][S02]ok[5]")
        assertEquals(listOf(Segment(4.0, 5.0, "S02", "ok")), reader.end())
    }

    @Test
    fun a_segment_still_open_after_1000_characters_never_ends() {
        val reader = SegmentReader()
        reader.push("[0.00][S01]${"x".repeat(50)}[3.00][3.10][S02]ひ")
        assertFalse(reader.runaway)
        reader.push("ー".repeat(1000))
        assertTrue(reader.runaway)
        // and the matching stays cheap on a long open segment
        assertEquals(emptyList(), reader.push("ー".repeat(50_000)))
    }

    private fun seg(start: Double, text: String = "la") = Segment(start, start + 1, "S01", text)

    @Test
    fun the_same_text_six_times_in_a_row_is_a_loop() {
        val guard = LoopGuard(100.0)
        assertEquals(List(5) { false }, (1..5).map { guard.looping(seg(it.toDouble())) })
        assertTrue(guard.looping(seg(6.0)))
    }

    @Test
    fun a_different_text_in_between_starts_the_count_again_and_a_segment_far_past_the_end_is_made_up() {
        val guard = LoopGuard(100.0)
        repeat(5) { assertFalse(guard.looping(seg(it.toDouble()))) }
        assertFalse(guard.looping(seg(5.0, "ah")))
        assertFalse(guard.looping(seg(6.0)))
        val short = LoopGuard(10.0)
        assertFalse(short.looping(seg(11.5, "a")))
        assertTrue(short.looping(seg(12.5, "b")))
    }

    @Test
    fun the_token_budget_grows_with_the_recording() {
        assertEquals(512, maxTokens(0.0))
        assertEquals(20_312, maxTokens(1800.0))
    }

    @Test
    fun music_windows_are_10_s_every_5_s_the_last_one_ending_with_the_recording() {
        assertEquals(
            listOf(0 until 1000, 500 until 1500, 1000 until 2000, 1300 until 2300),
            musicWindows(23 * RATE, RATE),
        )
        assertEquals(listOf(0 until 1000, 500 until 1500, 1000 until 2000), musicWindows(20 * RATE, RATE))
        assertEquals(359, musicWindows(1800 * RATE, RATE).size)
        assertEquals(listOf(0 until 400), musicWindows(4 * RATE, RATE))
        assertEquals(emptyList(), musicWindows(RATE - 1, RATE))
    }

    private val total = 600 * RATE
    private val windows = musicWindows(total, RATE)
    private fun scored(vararg starts: Int) = windows.map { if (it.first / RATE in starts) 0.6 else 0.05 }

    @Test
    fun music_regions_are_padded_joined_and_extended_to_the_edges() {
        assertEquals(emptyList(), musicRegions(windows, scored(), total, RATE))
        assertEquals(emptyList(), musicRegions(windows, windows.map { 0.29 }, total, RATE))
        assertEquals(listOf(98 * RATE until 117 * RATE), musicRegions(windows, scored(100, 105), total, RATE))
        assertEquals(listOf(98 * RATE until 132 * RATE), musicRegions(windows, scored(100, 120), total, RATE))
        assertEquals(
            listOf(98 * RATE until 112 * RATE, 198 * RATE until 212 * RATE),
            musicRegions(windows, scored(100, 200), total, RATE),
        )
        assertEquals(
            listOf(0 until 17 * RATE, 588 * RATE until total),
            musicRegions(windows, scored(5, 590), total, RATE),
        )
        assertEquals(listOf(0 until total), musicRegions(windows, windows.map { 0.7 }, total, RATE))
    }

    @Test
    fun splice_fades_over_half_a_second_inside_the_stretch_and_not_at_the_recordings_edges() {
        val samples = FloatArray(1000) { 1f }
        splice(samples, 200, FloatArray(300), 0, RATE)
        assertEquals(1f, samples[199])
        assertEquals(0.99f, samples[200], 1e-4f)
        assertEquals(0.51f, samples[224], 1e-4f)
        assertTrue((250 until 450).all { samples[it] == 0f })
        assertEquals(0.99f, samples[499], 1e-4f)
        assertEquals(1f, samples[500])
        val edge = FloatArray(100) { 1f }
        splice(edge, 0, FloatArray(40), 0, RATE)
        assertEquals(0f, edge[0])
        splice(edge, 60, FloatArray(80), 0, RATE)
        assertEquals(0f, edge[99])
        assertEquals(0.98f, edge[60], 0.01f)
    }
}
