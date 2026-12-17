// Ogg Opus (RFC 7845), mono or stereo (channel mapping family 0): a streaming muxer, which wraps the packets of libopus
// (OpusStream.kt), and a demuxer for uploads (OpusFile.kt), a subset of Ogg: one logical stream from granule 0, which
// is what any Opus encoder writes, ours included. The same format as public/ogg-opus.ts, which the page uses.

package indextranslator.audio

import kotlin.random.Random

/** One Opus packet and how long it plays, as the muxer needs to know it. */
class OpusPacket(
    val data: ByteArray,
    /** Samples per channel at 48 kHz that the packet decodes to. */
    val duration: Int,
    /** `duration` less the silence padded past the end of the stream; only the last packet differs. */
    val validDuration: Int,
)

private val CRC_TABLE = IntArray(256) { i ->
    var r = i shl 24
    repeat(8) { r = if (r and Int.MIN_VALUE != 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
    r
}

/** Ogg's CRC-32: polynomial 0x04c11db7, no reflection, initial value and final xor 0; `crc` continues one. */
internal fun oggCrc(data: ByteArray, from: Int = 0, to: Int = data.size, crc: Int = 0): Int {
    var c = crc
    for (i in from until to) c = (c shl 8) xor CRC_TABLE[(c ushr 24) xor (data[i].toInt() and 0xff)]
    return c
}

private fun ByteArray.put16(at: Int, v: Int) {
    this[at] = v.toByte()
    this[at + 1] = (v shr 8).toByte()
}

private fun ByteArray.put32(at: Int, v: Int) {
    put16(at, v)
    put16(at + 2, v ushr 16)
}

private fun ByteArray.putAscii(at: Int, s: String) = s.forEachIndexed { i, c -> this[at + i] = c.code.toByte() }

/**
 * `header()` once, `addPacket()` for each packet in order (it returns bytes whenever a page is complete), then
 * `finish()`. Everything returned, in order, is a valid `.opus` file.
 */
class OggOpusMuxer(
    private val channels: Int,
    /** The rate of the original audio; informational, stored in OpusHead. */
    private val sampleRate: Int,
    /** The encoder's delay in 48 kHz samples: the decoder drops this many from the start. */
    private val preSkip: Int,
    private val serial: Int = Random.nextInt(),
    private val vendor: String = "index-translator",
    /** Close a page once it holds this much audio (48 kHz samples); a second by default. */
    private val maxPageDuration: Int = 48_000,
) {
    private var sequence = 0
    /** 48 kHz samples, pre-skip included, through the last packet queued. */
    private var granule = 0L
    private var pending = ArrayList<OpusPacket>()
    private var pendingDuration = 0
    private var pendingSegments = 0
    private var started = false
    private var done = false

    /** The two mandatory pages, OpusHead and OpusTags; call first, once. */
    fun header(): ByteArray {
        check(!started) { "the header is already written" }
        started = true
        val head = ByteArray(19)
        head.putAscii(0, "OpusHead")
        head[8] = 1
        head[9] = channels.toByte()
        head.put16(10, preSkip)
        head.put32(12, sampleRate)
        head.put16(16, 0) // output gain
        head[18] = 0 // channel mapping family 0

        val name = vendor.encodeToByteArray()
        val tags = ByteArray(8 + 4 + name.size + 4)
        tags.putAscii(0, "OpusTags")
        tags.put32(8, name.size)
        name.copyInto(tags, 12)
        tags.put32(12 + name.size, 0) // no user comments
        return page(listOf(head), 0, 0x02) + page(listOf(tags), 0, 0)
    }

    /** Queues a packet; returns the bytes of the page that it completed, if it did. */
    fun addPacket(packet: OpusPacket): ByteArray {
        check(started) { "call header() first" }
        check(!done) { "the stream is finished" }
        val segments = packet.data.size / 255 + 1
        // A page holds at most 255 segments: close this one if the packet does not fit.
        var out = if (pendingSegments + segments > 255) flush(false) else ByteArray(0)
        pending.add(packet)
        pendingSegments += segments
        pendingDuration += packet.duration
        granule += packet.validDuration
        if (pendingDuration >= maxPageDuration) out += flush(false)
        return out
    }

    /** The last page, with the end-of-stream flag. */
    fun finish(): ByteArray {
        check(started) { "call header() first" }
        if (done) return ByteArray(0)
        done = true
        return flush(true)
    }

    private fun flush(eos: Boolean): ByteArray {
        val packets = pending
        pending = ArrayList()
        pendingDuration = 0
        pendingSegments = 0
        if (packets.isEmpty() && !eos) return ByteArray(0)
        // The granule position of a page is the end of its last packet.
        return page(packets.map { it.data }, granule, if (eos) 0x04 else 0)
    }

    private fun page(packets: List<ByteArray>, granule: Long, flags: Int): ByteArray {
        val lacing = ArrayList<Int>()
        var bodyLength = 0
        for (packet in packets) {
            var rest = packet.size
            while (rest >= 255) {
                lacing.add(255)
                rest -= 255
            }
            lacing.add(rest)
            bodyLength += packet.size
        }
        val page = ByteArray(27 + lacing.size + bodyLength)
        page.putAscii(0, "OggS")
        page[4] = 0 // version
        page[5] = flags.toByte()
        page.put32(6, granule.toInt())
        page.put32(10, (granule ushr 32).toInt())
        page.put32(14, serial)
        page.put32(18, sequence++)
        // The checksum (at 22) is zero while it is computed.
        page[26] = lacing.size.toByte()
        lacing.forEachIndexed { i, l -> page[27 + i] = l.toByte() }
        var at = 27 + lacing.size
        for (packet in packets) {
            packet.copyInto(page, at)
            at += packet.size
        }
        page.put32(22, oggCrc(page))
        return page
    }
}

/** Samples per frame at 48 kHz of each TOC configuration (RFC 6716, 3.1): SILK, hybrid, CELT. */
private val FRAME_SAMPLES = intArrayOf(
    480, 960, 1920, 2880, 480, 960, 1920, 2880, 480, 960, 1920, 2880,
    480, 960, 480, 960,
    120, 240, 480, 960, 120, 240, 480, 960, 120, 240, 480, 960, 120, 240, 480, 960,
)

/** The longest a packet can play: 120 ms at 48 kHz. */
private const val MAX_PACKET_SAMPLES = 5760

/**
 * Samples per channel at 48 kHz that an Opus packet decodes to, read from its TOC byte without decoding it
 * (RFC 6716, 3.1). Throws [UnusableAudio] when the packet cannot be one.
 */
fun opusPacketSamples(packet: ByteArray): Int {
    if (packet.isEmpty()) throw UnusableAudio("an Opus packet is empty")
    val toc = packet.u8(0)
    // Code 3 says how many frames in its second byte.
    val frames = when (toc and 3) {
        0 -> 1
        3 -> (if (packet.size > 1) packet.u8(1) else 0) and 0x3f
        else -> 2
    }
    val samples = frames * FRAME_SAMPLES[toc shr 3]
    if (samples == 0 || samples > MAX_PACKET_SAMPLES) throw UnusableAudio("an Opus packet is damaged")
    return samples
}

/** The identification header of an Ogg Opus stream, as far as a family-0 decoder needs it. */
class OpusHead(
    val channels: Int,
    /** 48 kHz samples the decoder drops from the start. */
    val preSkip: Int,
    /** The rate of the original audio; informational. */
    val inputSampleRate: Int,
    /** Gain to apply to the decoded audio, in dB x 256 (Q7.8). */
    val outputGain: Int,
)

/** What [demuxOggOpus] finds: the header and the audio packets in order. */
class OggOpus(
    val head: OpusHead,
    val packets: List<ByteArray>,
    /** Samples per channel at 48 kHz the stream plays: from its last granule position, pre-skip left out. */
    val frames: Int,
)

private fun ByteArray.ascii(from: Int, to: Int): String = CharArray(to - from) { Char(u8(from + it)) }.concatToString()

private fun parseHead(packet: ByteArray): OpusHead {
    if (packet.size < 19 || packet.ascii(0, 8) != "OpusHead") throw UnusableAudio("the Ogg file does not hold Opus")
    // Versions 0.x are compatible with one another; a new major version is not.
    if (packet.u8(8) shr 4 != 0) throw UnusableAudio("the Opus header version ${packet.u8(8)} is not supported")
    val channels = packet.u8(9)
    val family = packet.u8(18)
    if (family != 0 || (channels != 1 && channels != 2)) {
        throw UnusableAudio("only mono and stereo Opus is supported ($channels channels, mapping family $family)")
    }
    return OpusHead(channels, packet.u16le(10), packet.i32le(12), packet.i16le(16))
}

/**
 * Splits an Ogg Opus file into its header and packets, checking every page (capture pattern, checksum, sequence) and
 * that the last granule position fits the packets. A subset of Ogg: one logical stream (no chaining, no
 * multiplexing), with nothing before its first page or after its last, starting at granule 0 (no trim at the start).
 * Packets may span pages. Throws [UnusableAudio] saying what is wrong with the file.
 */
fun demuxOggOpus(bytes: ByteArray): OggOpus {
    fun cutOff() = UnusableAudio("the Ogg file is cut off")
    val all = ArrayList<ByteArray>()
    var partial = ArrayList<ByteArray>()
    var serial: Int? = null
    var sequence = 0
    var granule: Long? = null
    var at = 0
    while (at < bytes.size) {
        if (at + 27 > bytes.size || bytes.ascii(at, at + 4) != "OggS") {
            throw if (at == 0) UnusableAudio("not an Ogg file") else cutOff()
        }
        if (bytes[at + 4].toInt() != 0) throw UnusableAudio("the Ogg page version ${bytes[at + 4]} is not supported")
        val flags = bytes.u8(at + 5)
        val pageSerial = bytes.i32le(at + 14)
        if (serial == null) {
            if (flags and 0x02 == 0) throw UnusableAudio("the Ogg file does not start at the beginning of its stream")
            serial = pageSerial
        } else if (pageSerial != serial) {
            throw UnusableAudio("the Ogg file holds more than one stream")
        }
        if (bytes.i32le(at + 18) != sequence++) throw UnusableAudio("pages of the Ogg file are missing or out of order")
        val count = bytes.u8(at + 26)
        val body = at + 27 + count
        if (body > bytes.size) throw cutOff()
        var length = 0
        for (i in 0 until count) length += bytes.u8(at + 27 + i)
        val end = body + length
        if (end > bytes.size) throw cutOff()
        // The checksum is computed with its own field as zero.
        var crc = oggCrc(bytes, at, at + 22)
        crc = oggCrc(ByteArray(4), crc = crc)
        crc = oggCrc(bytes, at + 26, end, crc)
        if (crc != bytes.i32le(at + 22)) throw UnusableAudio("the Ogg file is damaged (a page's checksum does not match)")
        if ((flags and 0x01 != 0) != partial.isNotEmpty()) throw UnusableAudio("the Ogg file is damaged (a packet is cut off)")
        var from = body
        var size = 0
        var ended = false
        for (i in 0 until count) {
            val l = bytes.u8(at + 27 + i)
            size += l
            // A packet ends at a lacing value under 255; what came since `from` is its (last) part.
            if (l < 255) {
                partial.add(bytes.copyOfRange(from, from + size))
                all.add(if (partial.size == 1) partial[0] else partial.reduce { a, b -> a + b })
                partial = ArrayList()
                from += size
                size = 0
                ended = true
            }
        }
        // The rest goes on in the next page.
        if (from < end) partial.add(bytes.copyOfRange(from, end))
        val position = bytes.u32le(at + 6) or (bytes.u32le(at + 10) shl 32)
        if (ended && position != -1L) granule = position
        at = end
        if (flags and 0x04 != 0 && at < bytes.size) throw UnusableAudio("the Ogg file holds more than one stream")
    }
    if (partial.isNotEmpty()) throw cutOff()
    if (all.size < 2) {
        throw UnusableAudio(if (all.isEmpty()) "the file is empty" else "the Ogg Opus file has no comment header")
    }
    val head = parseHead(all[0])
    if (all[1].size < 8 || all[1].ascii(0, 8) != "OpusTags") throw UnusableAudio("the Ogg Opus file has no comment header")
    val packets = all.subList(2, all.size).toList()
    var total = 0L
    for (packet in packets) total += opusPacketSamples(packet)
    // The granule position is unsigned: 2^64 - 1 marks "no position", anything above the packets' length is wrong.
    val last = granule ?: 0L
    if (last < 0 || last > total) throw UnusableAudio("the Ogg granule positions do not match the audio")
    val frames = last - head.preSkip
    if (packets.isEmpty() || frames < 1) throw UnusableAudio("the Ogg Opus file has no audio")
    return OggOpus(head, packets, frames.toInt())
}
