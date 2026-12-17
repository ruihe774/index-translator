package indextranslator.audio

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Ogg's CRC-32 the slow way, apart from the module's table. */
private fun slowCrc(bytes: ByteArray): Int {
    var c = 0
    for (b in bytes) {
        c = c xor ((b.toInt() and 0xff) shl 24)
        repeat(8) { c = if (c < 0) (c shl 1) xor 0x04c11db7 else c shl 1 }
    }
    return c
}

private fun ByteArray.put(at: Int, v: Long, n: Int) = repeat(n) { this[at + it] = (v shr (8 * it)).toByte() }

/** One Ogg page holding `body`, cut by `lacing` (which must add up to its length). */
private fun page(
    body: ByteArray,
    lacing: List<Int>,
    sequence: Int,
    flags: Int = 0,
    granule: Long = 0,
    serial: Int = 1,
): ByteArray {
    val out = ByteArray(27 + lacing.size + body.size)
    "OggS".forEachIndexed { i, c -> out[i] = c.code.toByte() }
    out[5] = flags.toByte()
    out.put(6, granule, 8)
    out.put(14, serial.toLong(), 4)
    out.put(18, sequence.toLong(), 4)
    out[26] = lacing.size.toByte()
    lacing.forEachIndexed { i, l -> out[27 + i] = l.toByte() }
    body.copyInto(out, 27 + lacing.size)
    out.put(22, slowCrc(out).toLong(), 4)
    return out
}

/** The two header pages, with OpusHead changed by `edit`. */
private fun headers(edit: (ByteArray) -> Unit = {}): ByteArray {
    val head = ByteArray(19)
    "OpusHead".forEachIndexed { i, c -> head[i] = c.code.toByte() }
    head[8] = 1
    head[9] = 1
    head.put(10, 312, 2)
    edit(head)
    val tags = ByteArray(16)
    "OpusTags".forEachIndexed { i, c -> tags[i] = c.code.toByte() }
    return page(head, listOf(19), 0, flags = 0x02) + page(tags, listOf(16), 1)
}

/** A CELT packet of 20 ms (TOC configuration 31, one frame), `size` bytes long. */
private fun celt(size: Int = 40) = ByteArray(size) { if (it == 0) (31 shl 3).toByte() else 7 }

private fun muxed(packets: List<ByteArray>, preSkip: Int = 312, end: Int? = null, channels: Int = 1): ByteArray {
    val mux = OggOpusMuxer(channels, 48_000, preSkip, serial = 1, maxPageDuration = 4800)
    val total = packets.sumOf { opusPacketSamples(it) }
    var out = mux.header()
    packets.forEachIndexed { i, data ->
        val duration = opusPacketSamples(data)
        val padding = if (i == packets.size - 1) total - (end ?: total) else 0
        out += mux.addPacket(OpusPacket(data, duration, duration - padding))
    }
    return out + mux.finish()
}

private class ParsedPage(
    val flags: Int,
    val granule: Long,
    val serial: Int,
    val sequence: Int,
    val packets: List<ByteArray>,
    val crcOk: Boolean,
)

private fun pagesOf(bytes: ByteArray): List<ParsedPage> {
    val out = mutableListOf<ParsedPage>()
    var at = 0
    while (at < bytes.size) {
        assertEquals("OggS", bytes.decodeToString(at, at + 4))
        val count = bytes.u8(at + 26)
        val lacing = (0 until count).map { bytes.u8(at + 27 + it) }
        val length = 27 + count + lacing.sum()
        val whole = bytes.copyOfRange(at, at + length)
        val stored = whole.i32le(22)
        whole.put(22, 0, 4)
        val packets = mutableListOf<ByteArray>()
        var from = at + 27 + count
        var size = 0
        for (l in lacing) {
            size += l
            if (l < 255) {
                packets += bytes.copyOfRange(from, from + size)
                from += size
                size = 0
            }
        }
        val granule = bytes.u32le(at + 6) or (bytes.u32le(at + 10) shl 32)
        out +=
            ParsedPage(
                bytes.u8(at + 5),
                granule,
                bytes.i32le(at + 14),
                bytes.i32le(at + 18),
                packets,
                slowCrc(whole) == stored,
            )
        at += length
    }
    return out
}

class OggOpusTest {
    private fun packet(size: Int, validDuration: Int = 960) =
        OpusPacket(ByteArray(size) { (size and 0xff).toByte() }, 960, validDuration)

    @Test
    fun packet_durations_come_from_the_toc_byte() {
        assertEquals(120, opusPacketSamples(byteArrayOf((16 shl 3).toByte())))
        assertEquals(960, opusPacketSamples(byteArrayOf((31 shl 3).toByte())))
        assertEquals(2880, opusPacketSamples(byteArrayOf((3 shl 3).toByte())))
        assertEquals(960, opusPacketSamples(byteArrayOf(((12 shl 3) or 1).toByte())))
        assertEquals(5760, opusPacketSamples(byteArrayOf(((31 shl 3) or 3).toByte(), 6)))
        for ((bytes, message) in listOf(
            byteArrayOf() to "empty",
            byteArrayOf(((31 shl 3) or 3).toByte()) to "damaged",
            byteArrayOf(((31 shl 3) or 3).toByte(), 0) to "damaged",
            byteArrayOf(((31 shl 3) or 3).toByte(), 7) to "damaged",
        )) {
            assertTrue(message in assertFailsWith<UnusableAudio> { opusPacketSamples(bytes) }.message!!)
        }
    }

    @Test
    fun the_muxer_writes_headers_then_pages_that_end_where_their_audio_ends() {
        val mux = OggOpusMuxer(1, 22_050, 312, serial = 7, maxPageDuration = 2880)
        var bytes = mux.header()
        for (i in 0 until 7) bytes += mux.addPacket(packet(40 + i, if (i == 6) 500 else 960))
        bytes += mux.finish() + mux.finish()
        val all = pagesOf(bytes)
        assertTrue(all.all { it.crcOk && it.serial == 7 })
        assertEquals(all.indices.toList(), all.map { it.sequence })
        assertEquals(listOf(0x02, 0, 0, 0, 0x04), all.map { it.flags })
        val head = all[0].packets[0]
        assertEquals("OpusHead", head.decodeToString(0, 8))
        assertEquals(312, head.u16le(10))
        assertEquals(22_050L, head.u32le(12))
        assertEquals("OpusTags", all[1].packets[0].decodeToString(0, 8))
        assertEquals(listOf(3, 3, 1), all.drop(2).map { it.packets.size })
        assertEquals(listOf(2880L, 5760L, 6260L), all.drop(2).map { it.granule })
    }

    @Test
    fun long_packets_are_split_over_segments_and_a_page_closes_before_255_of_them() {
        val mux = OggOpusMuxer(1, 16_000, 0, maxPageDuration = Int.MAX_VALUE)
        val sizes = listOf(600, 254, 255, 256, 1000, 100, 100, 100)
        var bytes = mux.header()
        for (i in 0 until 200) bytes += mux.addPacket(packet(sizes[i % sizes.size]))
        bytes += mux.finish()
        val all = pagesOf(bytes).drop(2)
        assertTrue(all.size > 1)
        assertTrue(all.all { it.crcOk })
        assertEquals(List(200) { sizes[it % sizes.size] }, all.flatMap { p -> p.packets.map { it.size } })
    }

    @Test
    fun refuses_packets_before_the_header_and_after_the_end() {
        val mux = OggOpusMuxer(1, 16_000, 0)
        assertTrue("header" in assertFailsWith<IllegalStateException> { mux.addPacket(packet(10)) }.message!!)
        mux.header()
        assertTrue("already" in assertFailsWith<IllegalStateException> { mux.header() }.message!!)
        mux.finish()
        assertTrue("finished" in assertFailsWith<IllegalStateException> { mux.addPacket(packet(10)) }.message!!)
    }

    @Test
    fun reads_our_muxers_file_back() {
        val packets = List(25) { celt(30 + it) }
        // 25 packets of 960 = 24,000 samples; the audio ends 500 into the last one.
        val end = 24 * 960 + 500
        val ogg = demuxOggOpus(muxed(packets, 312, end))
        assertEquals(1, ogg.head.channels)
        assertEquals(312, ogg.head.preSkip)
        assertEquals(48_000, ogg.head.inputSampleRate)
        assertEquals(0, ogg.head.outputGain)
        assertEquals(packets.size, ogg.packets.size)
        packets.forEachIndexed { i, p -> assertContentEquals(p, ogg.packets[i]) }
        assertEquals(end - 312, ogg.frames)
    }

    @Test
    fun joins_a_packet_that_spans_pages_and_takes_stereo() {
        val long = celt(600)
        val short = celt(20)
        val file = headers() +
            page(long.copyOfRange(0, 510), listOf(255, 255), 2, granule = -1L) +
            page(long.copyOfRange(510, 600) + short, listOf(90, 20), 3, flags = 0x01 or 0x04, granule = 1920)
        val ogg = demuxOggOpus(file)
        assertContentEquals(long, ogg.packets[0])
        assertContentEquals(short, ogg.packets[1])
        assertEquals(1920 - 312, ogg.frames)
        assertEquals(2, demuxOggOpus(muxed(listOf(celt(), celt()), 312, null, 2)).head.channels)
    }

    @Test
    fun refuses_files_that_are_not_what_it_reads() {
        val good = muxed(listOf(celt(), celt(), celt()))
        val cases = listOf(
            "the file is empty" to ByteArray(0),
            "not an Ogg file" to writeWav(Pcm(FloatArray(100), 8000, 1)),
            "cut off" to good.copyOf(good.size - 5),
            "checksum" to good.copyOf().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 1).toByte() },
            "missing or out of order" to headers() + page(celt(), listOf(40), 3, flags = 0x04, granule = 960),
            "more than one stream" to headers() + page(celt(), listOf(40), 2, serial = 2, granule = 960),
            "more than one stream" to good + good,
            "does not hold Opus" to
                page(byteArrayOf(1) + "vorbis-------------------".encodeToByteArray(), listOf(26), 0, flags = 0x02) +
                page(ByteArray(8), listOf(8), 1),
            "mapping family 1" to headers { it[18] = 1 },
            "version 16" to headers { it[8] = 0x10 },
            "granule positions" to headers() + page(celt(), listOf(40), 2, flags = 0x04, granule = 961),
            "no audio" to headers(),
            "cut off" to headers() + page(celt(255), listOf(255), 2, granule = -1L),
            "a packet is cut off" to headers() + page(celt(), listOf(40), 2, flags = 0x01, granule = 960),
        )
        for ((message, file) in cases) {
            val e = assertFailsWith<UnusableAudio>(message) { demuxOggOpus(file) }
            assertTrue(message in e.message!!, "\"${e.message}\" should contain \"$message\"")
        }
    }

    @Test
    fun accept_weights_only_count_a_range_that_names_the_type() {
        val cases = listOf(
            "audio/ogg" to 1.0, "audio/ogg, audio/wav;q=0.5" to 1.0, "audio/wav, Audio/OGG ; q=0.2" to 0.2,
            "audio/ogg;codecs=opus" to 1.0, "audio/ogg;q=0" to 0.0, "audio/wav" to 0.0, "*/*" to 0.0,
            "audio/*" to 0.0, "audio/oggx" to 0.0, "" to 0.0, null to 0.0,
        )
        for ((accept, weight) in cases) assertEquals(weight, acceptWeight(accept, "audio/ogg"), "$accept")
    }

    @Test
    fun a_length_past_an_int_is_refused_not_wrapped() {
        // 120 ms packets of two bytes (configuration 31, code 3, six frames): a megabyte claims over 12 hours
        val packet = byteArrayOf(((31 shl 3) or 3).toByte(), 6)
        val count = 372_829
        val granule = Int.MAX_VALUE.toLong() + 312 + 1_000
        var out = headers()
        var sequence = 2
        var left = count
        while (left > 0) {
            val n = minOf(255, left)
            out += page(ByteArray(2 * n) { packet[it % 2] }, List(n) { 2 }, sequence++, granule = granule)
            left -= n
        }
        val e = assertFailsWith<UnusableAudio> { readOggOpusInfo(out) }
        assertTrue("too long" in e.message!!, e.message)
    }
}
