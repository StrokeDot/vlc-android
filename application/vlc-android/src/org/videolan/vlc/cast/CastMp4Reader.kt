/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.videolan.vlc.cast

import java.io.IOException
import java.nio.ByteBuffer

/**
 * MP4/MOV reader for streaming conversion. MP4 keeps its whole sample index (sizes, offsets,
 * times, keyframes) in the `moov` box, so this only reads that box once and afterwards reads
 * exactly the sample bytes it is asked for. Nothing is copied or re-encoded.
 *
 * Tracks are presented with Matroska codec ids so [CastMkvHls] can treat both containers alike:
 * avc1/avc3 → V_MPEG4/ISO/AVC, hvc1/hev1 → V_MPEGH/ISO/HEVC, mp4a → A_AAC (or A_MPEG/L3),
 * ac-3 → A_AC3, ec-3 → A_EAC3. Cluster positions are decode times in nanoseconds.
 * Fragmented MP4 (moof) is not supported: [open][CastDemux.open] then fails and the caller uses
 * the full conversion. Android-independent.
 */
internal class CastMp4Reader(private val source: CastMkvReader.Source) : CastDemux {
    private class Table(
        val track: CastMkvReader.Track,
        val offsets: LongArray, val sizes: IntArray,
        val dtsNs: LongArray, val ptsNs: LongArray,
        val sync: BooleanArray?
    )

    override val tracks: List<CastMkvReader.Track>
    override val durationNs: Long
    override val firstCluster = Long.MIN_VALUE
    private val tables: Map<Int, Table>
    private var cueCache: List<CastMkvReader.CuePoint>? = null

    private class Parsed(val key: String, val tracks: List<CastMkvReader.Track>, val durationNs: Long, val tables: Map<Int, Table>)

    init {
        try {
            val (moovAt, moovSize) = findMoov()
            // Every audio restart (seek) opens a new reader: reuse the parsed index of the same movie.
            val key = "${source.length}:$moovAt:$moovSize"
            val parsed = lastParsed?.takeIf { it.key == key } ?: parse(read(moovAt, moovSize), key).also { lastParsed = it }
            tables = parsed.tables
            tracks = parsed.tracks
            durationNs = parsed.durationNs
        } catch (e: Exception) { runCatching { source.close() }; throw e }
    }

    private fun parse(moov: ByteArray, key: String): Parsed {
            val m = ByteBuffer.wrap(moov)
            var movieScale = 1000L
            var movieDuration = 0L
            val found = ArrayList<Table>()
            children(m, 0, moov.size) { type, start, end ->
                when (type) {
                    "mvhd" -> {
                        val v = m.get(start).toInt()
                        if (v == 1) { movieScale = u32(m, start + 20); movieDuration = m.getLong(start + 24) }
                        else { movieScale = u32(m, start + 12); movieDuration = u32(m, start + 16) }
                    }
                    "mvex" -> throw IOException("Fragmented MP4 needs full conversion")
                }
            }
            if (movieScale <= 0) movieScale = 1000
            children(m, 0, moov.size) { type, start, end ->
                if (type == "trak") runCatching { parseTrack(m, start, end, movieScale) }.getOrNull()?.let { found += it }
            }
            require(found.any { it.track.isVideo }) { "No video track in this MP4" }
            val fromTracks = found.maxOf { t -> if (t.dtsNs.isEmpty()) 0L else t.ptsNs.max() }
            val duration = if (movieDuration > 0) ticksToNs(movieDuration, movieScale) else fromTracks
            return Parsed(key, found.map { it.track }, duration, found.associateBy { it.track.number })
    }

    override fun positionFor(timeNs: Long, fallback: Long): Long = timeNs

    override fun close() = source.close()

    // ---- index -----------------------------------------------------------------------------

    override fun cues(): List<CastMkvReader.CuePoint> {
        cueCache?.let { return it }
        val list = ArrayList<CastMkvReader.CuePoint>()
        for (t in tables.values) {
            if (!t.track.isVideo) continue
            for (i in t.dtsNs.indices) if (t.sync == null || t.sync[i])
                list += CastMkvReader.CuePoint(t.ptsNs[i], t.track.number, t.dtsNs[i], null)
        }
        return list.also { cueCache = it }
    }

    override fun blocks(from: Long, wanted: Set<Int>, payload: Boolean, visit: (CastMkvReader.Block) -> Boolean) {
        val selected = wanted.mapNotNull { tables[it] }
        if (selected.isEmpty()) return
        val next = IntArray(selected.size) { firstAtOrAfter(selected[it].dtsNs, from) }
        while (true) {
            // Decode order across the wanted tracks (normally just one).
            var pick = -1
            for (k in selected.indices) {
                val i = next[k]
                if (i < selected[k].dtsNs.size && (pick < 0 || selected[k].dtsNs[i] < selected[pick].dtsNs[next[pick]])) pick = k
            }
            if (pick < 0) return
            val t = selected[pick]
            val i = next[pick]++
            val duration = if (i + 1 < t.dtsNs.size) t.dtsNs[i + 1] - t.dtsNs[i] else null
            val frames = if (payload) listOf(read(t.offsets[i], t.sizes[i])) else emptyList()
            val block = CastMkvReader.Block(t.track.number, t.ptsNs[i], duration, t.sync == null || t.sync[i], frames, t.offsets[i], t.dtsNs[i], t.dtsNs[i])
            if (!visit(block)) return
        }
    }

    private fun firstAtOrAfter(times: LongArray, from: Long): Int {
        var lo = 0
        var hi = times.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (times[mid] < from) lo = mid + 1 else hi = mid }
        return lo
    }

    private fun read(at: Long, size: Int): ByteArray {
        val out = ByteArray(size)
        var done = 0
        while (done < size) {
            val r = source.read(at + done, out, done, size - done)
            if (r <= 0) throw IOException("The movie ends inside a sample")
            done += r
        }
        return out
    }

    // ---- moov ------------------------------------------------------------------------------

    /** Position and size of the moov payload. */
    private fun findMoov(): Pair<Long, Int> {
        val length = source.length
        var pos = 0L
        val header = ByteArray(16)
        while (pos + 8 <= length) {
            val got = readSome(pos, header, 16)
            if (got < 8) break
            val b = ByteBuffer.wrap(header)
            var size = u32(b, 0)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            var headerSize = 8
            if (size == 1L) { require(got >= 16) { "Broken MP4 box" }; size = b.getLong(8); headerSize = 16 }
            else if (size == 0L) size = length - pos
            require(size >= headerSize) { "Broken MP4 box" }
            if (type == "moof") throw IOException("Fragmented MP4 needs full conversion")
            if (type == "moov") {
                require(size - headerSize in 1..MAX_MOOV) { "The MP4 index is too large" }
                return (pos + headerSize) to (size - headerSize).toInt()
            }
            pos += size
        }
        throw IOException("This MP4 has no index (moov)")
    }

    private fun readSome(at: Long, dst: ByteArray, len: Int): Int {
        var n = 0
        while (n < len) { val r = source.read(at + n, dst, n, len - n); if (r <= 0) break; n += r }
        return n
    }

    private fun parseTrack(m: ByteBuffer, start: Int, end: Int, movieScale: Long): Table? {
        var trackId = 0
        var enabled = true
        var mdia: IntArray? = null
        var editMediaTime = 0L
        var editDelayTicks = 0L // movie timescale
        children(m, start, end) { type, s, e ->
            when (type) {
                "tkhd" -> {
                    val v = m.get(s).toInt()
                    enabled = m.get(s + 3).toInt() and 1 != 0
                    trackId = m.getInt(s + if (v == 1) 20 else 12)
                }
                "mdia" -> mdia = intArrayOf(s, e)
                "edts" -> children(m, s, e) { t, es, _ ->
                    if (t != "elst") return@children
                    val v = m.get(es).toInt()
                    val count = u32(m, es + 4).toInt()
                    var at = es + 8
                    for (k in 0 until count) {
                        val segment = if (v == 1) m.getLong(at) else u32(m, at)
                        val mediaTime = if (v == 1) m.getLong(at + 8) else m.getInt(at + 4).toLong()
                        at += if (v == 1) 20 else 12
                        if (mediaTime == -1L) { editDelayTicks += segment; continue }
                        editMediaTime = mediaTime
                        break
                    }
                }
            }
        }
        val (ms, me) = mdia ?: return null
        var timescale = 0L
        var handler = ""
        var stbl: IntArray? = null
        children(m, ms, me) { type, s, e ->
            when (type) {
                "mdhd" -> timescale = u32(m, s + if (m.get(s).toInt() == 1) 20 else 12)
                "hdlr" -> handler = fourcc(m, s + 8)
                "minf" -> children(m, s, e) { t, ss, se -> if (t == "stbl") stbl = intArrayOf(ss, se) }
            }
        }
        val type = when (handler) { "vide" -> 1; "soun" -> 2; else -> return null }
        require(timescale > 0) { "Track without timescale" }
        val (ss, se) = stbl ?: return null

        var entry: Entry? = null
        val stts = ArrayList<LongArray>()
        val ctts = ArrayList<LongArray>()
        var stss: IntArray? = null
        var sizes: IntArray? = null
        val stsc = ArrayList<LongArray>()
        var chunks: LongArray? = null
        children(m, ss, se) { t, s, e ->
            when (t) {
                "stsd" -> entry = parseEntry(m, s, e, type)
                "stts" -> { val n = u32(m, s + 4).toInt(); for (k in 0 until n) stts += longArrayOf(u32(m, s + 8 + 8 * k), u32(m, s + 12 + 8 * k)) }
                "ctts" -> { val n = u32(m, s + 4).toInt(); for (k in 0 until n) ctts += longArrayOf(u32(m, s + 8 + 8 * k), m.getInt(s + 12 + 8 * k).toLong()) }
                "stss" -> { val n = u32(m, s + 4).toInt(); stss = IntArray(n) { m.getInt(s + 8 + 4 * it) } }
                "stsz" -> {
                    val fixed = m.getInt(s + 4); val n = u32(m, s + 8).toInt()
                    sizes = if (fixed != 0) IntArray(n) { fixed } else IntArray(n) { m.getInt(s + 12 + 4 * it) }
                }
                "stz2" -> {
                    val field = m.get(s + 7).toInt() and 0xff; val n = u32(m, s + 8).toInt()
                    sizes = IntArray(n) { k ->
                        when (field) {
                            4 -> (m.get(s + 12 + k / 2).toInt() ushr (if (k % 2 == 0) 4 else 0)) and 0xf
                            8 -> m.get(s + 12 + k).toInt() and 0xff
                            else -> m.getShort(s + 12 + 2 * k).toInt() and 0xffff
                        }
                    }
                }
                "stsc" -> { val n = u32(m, s + 4).toInt(); for (k in 0 until n) stsc += longArrayOf(u32(m, s + 8 + 12 * k), u32(m, s + 12 + 12 * k)) }
                "stco" -> { val n = u32(m, s + 4).toInt(); chunks = LongArray(n) { u32(m, s + 8 + 4 * it) } }
                "co64" -> { val n = u32(m, s + 4).toInt(); chunks = LongArray(n) { m.getLong(s + 8 + 8 * it) } }
            }
        }
        val info = entry ?: return null
        val sampleSizes = sizes ?: return null
        val chunkOffsets = chunks ?: return null
        val count = sampleSizes.size
        if (count == 0 || stsc.isEmpty()) return null

        // Offsets: walk chunks with the samples-per-chunk runs.
        val offsets = LongArray(count)
        var sample = 0
        for (r in stsc.indices) {
            val firstChunk = stsc[r][0].toInt() - 1
            val lastChunk = if (r + 1 < stsc.size) stsc[r + 1][0].toInt() - 1 else chunkOffsets.size
            val perChunk = stsc[r][1].toInt()
            for (c in firstChunk until minOf(lastChunk, chunkOffsets.size)) {
                var at = chunkOffsets[c]
                for (k in 0 until perChunk) {
                    if (sample >= count) break
                    offsets[sample] = at; at += sampleSizes[sample]; sample++
                }
            }
        }
        require(sample == count) { "Incomplete MP4 sample table" }

        // Times: decode times from stts, presentation = decode + ctts − edit list media time + edit delay.
        val dts = LongArray(count)
        val pts = LongArray(count)
        val delayNs = ticksToNs(editDelayTicks, movieScale)
        var ticks = 0L
        var i = 0
        var cttsRun = 0
        var cttsLeft = ctts.firstOrNull()?.get(0) ?: 0L
        for (run in stts) {
            for (k in 0 until run[0]) {
                if (i >= count) break
                var offset = 0L
                if (ctts.isNotEmpty() && cttsRun < ctts.size) {
                    while (cttsLeft == 0L && cttsRun + 1 < ctts.size) { cttsRun++; cttsLeft = ctts[cttsRun][0] }
                    offset = ctts[cttsRun][1]; cttsLeft--
                }
                dts[i] = ticksToNs(ticks - editMediaTime, timescale) + delayNs
                pts[i] = ticksToNs(ticks + offset - editMediaTime, timescale) + delayNs
                ticks += run[1]; i++
            }
        }
        require(i == count) { "MP4 timing table does not cover every sample" }
        val sync = stss?.let { list -> BooleanArray(count).also { s -> for (n in list) if (n in 1..count) s[n - 1] = true } }

        val defaultDuration = if (type == 1 && count > 1) {
            val deltas = LongArray(minOf(count - 1, 500)) { dts[it + 1] - dts[it] }.sorted()
            deltas[deltas.size / 2]
        } else 0L
        val encodings = if (info.encrypted) listOf(CastMkvReader.Encoding(0, 0, 1L, 0, null)) else emptyList()
        val track = CastMkvReader.Track(
            trackId, type, info.codecId, info.codecPrivate, "", "", enabled, false,
            defaultDuration, info.sampleRate.toDouble(), info.channels, 0, info.width, info.height, encodings
        )
        return Table(track, offsets, sampleSizes, dts, pts, sync)
    }

    private class Entry(val codecId: String, val codecPrivate: ByteArray?, val width: Int, val height: Int,
                        val sampleRate: Int, val channels: Int, val encrypted: Boolean)

    private fun parseEntry(m: ByteBuffer, s: Int, e: Int, type: Int): Entry? {
        if (u32(m, s + 4) < 1) return null
        val at = s + 8
        val size = u32(m, at).toInt()
        val end = minOf(at + size, e)
        var format = fourcc(m, at + 4)
        val data = at + 8
        val encrypted = format == "encv" || format == "enca"
        if (type == 1) {
            val width = m.getShort(data + 24).toInt() and 0xffff
            val height = m.getShort(data + 26).toInt() and 0xffff
            var config: ByteArray? = null
            var configType = ""
            children(m, data + 78, end) { t, cs, ce ->
                if (t == "avcC" || t == "hvcC") { config = bytes(m, cs, ce); configType = t }
                if (t == "sinf") children(m, cs, ce) { ft, fs, _ -> if (ft == "frma") format = fourcc(m, fs) }
            }
            val codecId = when {
                configType == "avcC" && format in setOf("avc1", "avc3", "encv") -> "V_MPEG4/ISO/AVC"
                configType == "hvcC" && format in setOf("hvc1", "hev1", "encv") -> "V_MPEGH/ISO/HEVC"
                else -> "V_MP4/$format"
            }
            return Entry(codecId, config, width, height, 0, 0, encrypted)
        }
        // SampleEntry (8) + AudioSampleEntry: version/reserved (8), channels, sample size, 4 reserved, rate 16.16.
        val version = m.getShort(data + 8).toInt() and 0xffff
        var channels = m.getShort(data + 16).toInt() and 0xffff
        var rate = (u32(m, data + 24) ushr 16).toInt()
        val childStart = data + when (version) { 1 -> 44; 2 -> 64; else -> 28 }
        var asc: ByteArray? = null
        var objectType = 0
        fun esds(es: Int, ee: Int) { parseEsds(m, es + 4, ee)?.let { (o, c) -> objectType = o; asc = c } }
        children(m, childStart, end) { t, cs, ce ->
            when (t) {
                "esds" -> esds(cs, ce)
                "wave" -> children(m, cs, ce) { wt, ws, we -> if (wt == "esds") esds(ws, we) }
            }
        }
        val codecId = when (format) {
            "mp4a" -> when (objectType) {
                0x40, 0x66, 0x67, 0x68 -> "A_AAC"
                0x69, 0x6B -> "A_MPEG/L3"
                0xA5 -> "A_AC3"
                0xA6 -> "A_EAC3"
                else -> "A_MP4/mp4a-$objectType"
            }
            "ac-3" -> "A_AC3"
            "ec-3" -> "A_EAC3"
            ".mp3" -> "A_MPEG/L3"
            else -> "A_MP4/$format"
        }
        val config = asc
        if (codecId == "A_AAC" && config != null) ascInfo(config)?.let { (r, c) -> rate = r; if (c > 0) channels = c }
        return Entry(codecId, if (codecId == "A_AAC") config else null, 0, 0, rate, channels, encrypted)
    }

    /** ES_Descriptor → (objectTypeIndication, DecoderSpecificInfo). */
    private fun parseEsds(m: ByteBuffer, start: Int, end: Int): Pair<Int, ByteArray?>? {
        var at = start
        fun tag(): Pair<Int, Int>? {
            if (at + 2 > end) return null
            val t = m.get(at++).toInt() and 0xff
            var len = 0
            for (k in 0 until 4) { val b = m.get(at++).toInt() and 0xff; len = (len shl 7) or (b and 0x7f); if (b and 0x80 == 0) break }
            return t to len
        }
        val (t3, _) = tag() ?: return null
        if (t3 != 0x03) return null
        at += 2
        val flags = m.get(at++).toInt() and 0xff
        if (flags and 0x80 != 0) at += 2
        if (flags and 0x40 != 0) at += 1 + (m.get(at).toInt() and 0xff)
        if (flags and 0x20 != 0) at += 2
        val (t4, len4) = tag() ?: return null
        if (t4 != 0x04) return null
        val configEnd = at + len4
        val objectType = m.get(at).toInt() and 0xff
        at += 13
        var asc: ByteArray? = null
        if (at < configEnd) {
            val (t5, len5) = tag() ?: return objectType to null
            if (t5 == 0x05 && at + len5 <= end) asc = bytes(m, at, at + len5)
        }
        return objectType to asc
    }

    /** AudioSpecificConfig → (output sample rate, channel count; 0 when given by a PCE). */
    private fun ascInfo(asc: ByteArray): Pair<Int, Int>? {
        var bit = 0
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = bit / 8
                if (byte >= asc.size) throw IOException("Short AudioSpecificConfig")
                v = (v shl 1) or ((asc[byte].toInt() ushr (7 - bit % 8)) and 1); bit++
            }
            return v
        }
        return runCatching {
            fun objectType(): Int { val o = bits(5); return if (o == 31) 32 + bits(6) else o }
            fun rate(): Int { val i = bits(4); return if (i == 15) bits(24) else RATES.getOrElse(i) { 0 } }
            val aot = objectType()
            var rate = rate()
            val channels = bits(4)
            if (aot == 5 || aot == 29) rate = rate() // SBR/PS: the decoder outputs the extension rate
            rate to channels
        }.getOrNull()
    }

    // ---- box helpers -----------------------------------------------------------------------

    /** Visits child boxes of [start, end): (type, payload start, box end). */
    private inline fun children(m: ByteBuffer, start: Int, end: Int, visit: (String, Int, Int) -> Unit) {
        var at = start
        while (at + 8 <= end) {
            var size = u32(m, at)
            val type = fourcc(m, at + 4)
            var header = 8
            if (size == 1L) { if (at + 16 > end) return; size = m.getLong(at + 8); header = 16 }
            else if (size == 0L) size = (end - at).toLong()
            if (size < header || at + size > end) return
            visit(type, at + header, (at + size).toInt())
            at += size.toInt()
        }
    }

    private fun u32(b: ByteBuffer, at: Int) = b.getInt(at).toLong() and 0xffffffffL
    private fun fourcc(b: ByteBuffer, at: Int) = String(ByteArray(4) { b.get(at + it) }, Charsets.ISO_8859_1)
    private fun bytes(b: ByteBuffer, start: Int, end: Int) = ByteArray(end - start) { b.get(start + it) }

    private fun ticksToNs(ticks: Long, scale: Long): Long =
        Math.floorDiv(ticks, scale) * 1_000_000_000L + Math.floorMod(ticks, scale) * 1_000_000_000L / scale

    companion object {
        private const val MAX_MOOV = 256L * 1024 * 1024
        /** One movie is cast at a time; tables are immutable after parsing. */
        @Volatile private var lastParsed: Parsed? = null
        private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}
