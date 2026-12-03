/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.videolan.vlc.cast

import java.io.Closeable

/**
 * What streaming conversion needs from a movie container: its tracks, a keyframe index and
 * the samples in decode order. Implemented by [CastMkvReader] (Matroska) and [CastMp4Reader] (MP4/MOV).
 *
 * "Cluster" values are opaque positions a reader hands out in cues and blocks and accepts back
 * as the `from` of [blocks]; Matroska uses byte offsets, MP4 uses decode times.
 */
internal interface CastDemux : Closeable {
    val tracks: List<CastMkvReader.Track>
    val durationNs: Long
    val firstCluster: Long
    fun cues(): List<CastMkvReader.CuePoint>
    fun blocks(from: Long, wanted: Set<Int>, payload: Boolean = true, visit: (CastMkvReader.Block) -> Boolean)

    /**
     * Where [blocks] should start to reach audio at [timeNs]. Matroska can only start at a cluster
     * ([fallback]); MP4 positions are times, so it starts exactly there instead of a whole segment early.
     */
    fun positionFor(timeNs: Long, fallback: Long): Long = fallback

    companion object {
        /** Opens [source] with the reader that matches its header; throws for other containers. */
        fun open(source: CastMkvReader.Source): CastDemux {
            val head = ByteArray(12)
            var n = 0
            while (n < head.size) { val r = source.read(n.toLong(), head, n, head.size - n); if (r <= 0) break; n += r }
            return try {
                when {
                    n >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() ->
                        CastMkvReader(source)
                    n >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) in MP4_FIRST_BOXES -> CastMp4Reader(source)
                    else -> throw IllegalArgumentException("Streaming supports MKV and MP4 movies")
                }
            } catch (e: Exception) { runCatching { source.close() }; throw e }
        }

        private val MP4_FIRST_BOXES = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "pnot")
    }
}
