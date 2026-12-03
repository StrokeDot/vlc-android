/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.videolan.vlc.cast

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Re-encodes the picture to H.264 (at most 1080p, 8 bit) while the TV plays it, for TVs that refuse the
 * original picture. Everything stays on the video chip: decoder → GPU scaling → encoder.
 *
 * One call to [run] converts from segment [start] onwards on the calling thread. Each segment is a fresh
 * encoder run, so it always begins with a keyframe and any segment can be (re)made on its own.
 */
@RequiresApi(21)
internal class CastVideoReencoder(
    private val hls: CastMkvHls,
    private val reader: CastDemux,
    private val start: Int,
    private val bitrate: Int,
    private val listener: Listener
) {
    interface Listener {
        /** Throws InterruptedException when the work is no longer wanted. */
        fun check()
        /** Called before segment [index] is encoded; may block to stay near the TV's position. */
        fun beforeSegment(index: Int)
        fun config(config: CastFmp4.Video)
        fun segment(index: Int, samples: List<CastMkvHls.Encoded>)
    }

    private val track = hls.video
    private val size = outputSize(track.width, track.height)
    private val info = MediaCodec.BufferInfo()
    private val encodedInfo = MediaCodec.BufferInfo()
    private val samples = ArrayList<CastMkvHls.Encoded>()
    private var position = start
    private var decoderDone = false
    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var gl: Gl? = null

    fun run() {
        try {
            listener.check()
            startEncoder()
            val picture = Gl(size.first, size.second).also { gl = it }
            picture.attach(requireNotNull(encoderSurface))
            picture.createInput()
            val dec = MediaCodec.createDecoderByType(if (isHevc) "video/hevc" else "video/avc").also { decoder = it }
            dec.configure(decoderFormat(), picture.inputSurface, null, 0)
            dec.start()
            val lengthBytes = nalLengthBytes()
            val frameUs = (track.defaultDurationNs / 1000).coerceAtLeast(1)
            reader.blocks(hls.segments[start].cluster, setOf(track.number)) { b ->
                for ((i, frame) in b.frames.withIndex()) feed(dec, toAnnexB(frame, lengthBytes), b.timeNs / 1000 + i * frameUs, 0)
                true
            }
            feed(dec, ByteArray(0), 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val deadline = Deadline()
            while (!decoderDone) { listener.check(); if (pump(dec, 10_000)) deadline.reset() else deadline.verify("decoder") }
            finishSegment()
        } finally { release() }
    }

    private fun release() {
        runCatching { decoder?.stop() }; runCatching { decoder?.release() }; decoder = null
        runCatching { gl?.release() }; gl = null
        runCatching { encoder?.stop() }; runCatching { encoder?.release() }; encoder = null
        runCatching { encoderSurface?.release() }; encoderSurface = null
    }

    // ---- decoding --------------------------------------------------------------------------

    private val isHevc get() = track.codecId == "V_MPEGH/ISO/HEVC"

    private fun nalLengthBytes(): Int {
        val config = requireNotNull(track.codecPrivate)
        return (config[if (isHevc) 21 else 4].toInt() and 3) + 1
    }

    private fun decoderFormat() = MediaFormat.createVideoFormat(if (isHevc) "video/hevc" else "video/avc", track.width, track.height).apply {
        val config = requireNotNull(track.codecPrivate)
        if (isHevc) setByteBuffer("csd-0", ByteBuffer.wrap(hevcParameterSets(config)))
        else avcParameterSets(config).let { (sps, pps) ->
            setByteBuffer("csd-0", ByteBuffer.wrap(sps)); setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (track.width * track.height).coerceAtLeast(2 * 1024 * 1024))
    }

    private fun feed(dec: MediaCodec, data: ByteArray, timeUs: Long, flags: Int) {
        val deadline = Deadline()
        while (true) {
            listener.check()
            val index = dec.dequeueInputBuffer(0)
            if (index >= 0) {
                if (data.isNotEmpty()) {
                    val buffer = requireNotNull(dec.getInputBuffer(index)); buffer.clear()
                    require(data.size <= buffer.remaining()) { "Video frame too large" }
                    buffer.put(data)
                }
                dec.queueInputBuffer(index, 0, data.size, timeUs, flags)
                break
            }
            if (pump(dec, 5_000)) deadline.reset() else deadline.verify("decoder")
        }
        while (pump(dec, 0)) listener.check()
    }

    /** One decoder output step; true when it progressed. */
    private fun pump(dec: MediaCodec, timeoutUs: Long): Boolean {
        if (decoderDone) return false
        val index = dec.dequeueOutputBuffer(info, timeoutUs)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return true
        if (index < 0) return false
        val timeUs = info.presentationTimeUs
        val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        // Pictures shown before the first keyframe belong to the previous segment.
        val show = info.size > 0 && timeUs >= hls.segments[start].startNs / 1000 - SLACK_US
        dec.releaseOutputBuffer(index, show)
        if (show) frame(timeUs)
        if (last) decoderDone = true
        return true
    }

    private fun frame(timeUs: Long) {
        val picture = requireNotNull(gl)
        picture.awaitFrame()
        while (position + 1 < hls.segments.size && timeUs >= hls.segments[position + 1].startNs / 1000 - SLACK_US) {
            finishSegment()
            position++
            listener.beforeSegment(position)
            // A stopped encoder needs a new input surface.
            picture.detach()
            encoderSurface?.release(); encoderSurface = null
            startEncoder()
            picture.attach(requireNotNull(encoderSurface))
        }
        picture.draw(timeUs * 1000)
        drain(0)
    }

    // ---- encoding --------------------------------------------------------------------------

    private fun startEncoder() {
        try { configureEncoder(true) } catch (e: Exception) {
            // Some encoders refuse an explicit profile; their default one is fine too.
            if (e is InterruptedException) throw e
            runCatching { encoder?.release() }; encoder = null
            runCatching { encoderSurface?.release() }; encoderSurface = null
            configureEncoder(false)
        }
    }

    private fun configureEncoder(profile: Boolean) {
        val fps = track.defaultDurationNs.takeIf { it in 1_000_000L..200_000_000L }?.let { (1e9 / it).roundToInt() } ?: 30
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.first, size.second).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
            if (Build.VERSION.SDK_INT >= 24) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (profile && Build.VERSION.SDK_INT >= 23) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_LEVEL, if (fps > 30) MediaCodecInfo.CodecProfileLevel.AVCLevel42 else MediaCodecInfo.CodecProfileLevel.AVCLevel41)
            }
        }
        val enc = encoder ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { encoder = it }
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderSurface = enc.createInputSurface()
        enc.start()
    }

    private fun finishSegment() {
        val enc = requireNotNull(encoder)
        enc.signalEndOfInputStream()
        val deadline = Deadline()
        while (true) {
            listener.check()
            val before = samples.size
            if (drain(10_000)) break
            if (samples.size > before) deadline.reset() else deadline.verify("encoder")
        }
        enc.stop()
        listener.segment(position, ArrayList(samples))
        samples.clear()
    }

    /** Collects finished pictures; true at the end of the encoder run. */
    private fun drain(timeoutUs: Long): Boolean {
        val enc = requireNotNull(encoder)
        while (true) {
            val index = enc.dequeueOutputBuffer(encodedInfo, timeoutUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val sps = enc.outputFormat.getByteBuffer("csd-0")
                val pps = enc.outputFormat.getByteBuffer("csd-1")
                if (sps != null) listener.config(videoConfig(bytes(sps) + (pps?.let { bytes(it) } ?: ByteArray(0))))
                continue
            }
            if (index < 0) return false
            val last = encodedInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (encodedInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && encodedInfo.size > 0) {
                val out = requireNotNull(enc.getOutputBuffer(index))
                out.position(encodedInfo.offset); out.limit(encodedInfo.offset + encodedInfo.size)
                val data = ByteArray(encodedInfo.size); out.get(data)
                samples += CastMkvHls.Encoded(encodedInfo.presentationTimeUs * 1000, lengthPrefixed(data),
                    encodedInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
            }
            enc.releaseOutputBuffer(index, false)
            if (last) return true
        }
    }

    private fun bytes(buffer: ByteBuffer) = buffer.duplicate().let { b -> b.rewind(); ByteArray(b.remaining()).also { b.get(it) } }

    private fun videoConfig(annexB: ByteArray): CastFmp4.Video {
        val units = units(annexB)
        val sps = requireNotNull(units.firstOrNull { it[0].toInt() and 0x1f == 7 }) { "The encoder sent no SPS" }
        val pps = requireNotNull(units.firstOrNull { it[0].toInt() and 0x1f == 8 }) { "The encoder sent no PPS" }
        return CastFmp4.Video("avc1", "avcC", avcC(sps, pps), size.first, size.second)
    }

    private inner class Deadline {
        private var since = SystemClock.elapsedRealtime()
        fun reset() { since = SystemClock.elapsedRealtime() }
        fun verify(what: String) = require(SystemClock.elapsedRealtime() - since < 10_000) { "The video $what stopped responding" }
    }

    /** Draws decoder pictures, scaled, into the encoder's input surface. */
    private class Gl(private val width: Int, private val height: Int) {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val config: EGLConfig
        private val context: EGLContext
        private var window: EGLSurface = EGL14.EGL_NO_SURFACE
        private var program = 0
        private var textureId = 0
        private var texture: SurfaceTexture? = null
        var inputSurface: Surface? = null; private set
        private val matrix = FloatArray(16)
        private val callbacks = HandlerThread("VLCPlus-HLS-frames").apply { start() }
        private val lock = Object()
        private var available = false
        private val corners = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val textureCorners = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        init {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "Graphics are unavailable" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE), 0, configs, 0, 1, count, 0)
            config = requireNotNull(configs[0]) { "No graphics mode for video encoding" }
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "Graphics are unavailable" }
        }

        fun attach(surface: Surface) {
            window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context)) { "The video encoder has no drawing surface" }
        }

        fun detach() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
        }

        fun createInput() {
            program = GLES20.glCreateProgram()
            for ((type, code) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to FRAGMENT)) {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, code); GLES20.glCompileShader(shader)
                GLES20.glAttachShader(program, shader)
            }
            GLES20.glLinkProgram(program)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            check(linked[0] == GLES20.GL_TRUE) { "The video scaler could not start" }
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0); textureId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            texture = SurfaceTexture(textureId).also {
                it.setOnFrameAvailableListener({ synchronized(lock) { available = true; lock.notifyAll() } }, Handler(callbacks.looper))
                inputSurface = Surface(it)
            }
        }

        fun awaitFrame() {
            synchronized(lock) {
                val end = SystemClock.elapsedRealtime() + 3_000
                while (!available) {
                    val left = end - SystemClock.elapsedRealtime()
                    check(left > 0) { "The decoded picture did not arrive" }
                    lock.wait(left)
                }
                available = false
            }
            requireNotNull(texture).let { it.updateTexImage(); it.getTransformMatrix(matrix) }
        }

        fun draw(timeNs: Long) {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, matrix, 0)
            val p = GLES20.glGetAttribLocation(program, "p")
            val t = GLES20.glGetAttribLocation(program, "t")
            GLES20.glEnableVertexAttribArray(p); GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 0, corners)
            GLES20.glEnableVertexAttribArray(t); GLES20.glVertexAttribPointer(t, 2, GLES20.GL_FLOAT, false, 0, textureCorners)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(display, window, timeNs)
            check(EGL14.eglSwapBuffers(display, window)) { "The video encoder stopped taking pictures" }
        }

        fun release() {
            runCatching { inputSurface?.release() }
            runCatching { texture?.release() }
            runCatching { detach() }
            // The default display is shared with the app's own drawing, so it is not terminated here.
            runCatching { EGL14.eglDestroyContext(display, context) }
            runCatching { EGL14.eglReleaseThread() }
            callbacks.quitSafely()
        }

        private fun floats(vararg v: Float) = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
    }

    companion object {
        private const val SLACK_US = 1_000L
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val VERTEX = "uniform mat4 m; attribute vec4 p; attribute vec4 t; varying vec2 c; void main() { gl_Position = p; c = (m * t).xy; }"
        private const val FRAGMENT = "#extension GL_OES_EGL_image_external : require\nprecision highp float; varying vec2 c; uniform samplerExternalOES s; void main() { gl_FragColor = texture2D(s, c); }"
        private val START_CODE = byteArrayOf(0, 0, 0, 1)

        /** Fits in 1920x1080 with the same shape, never enlarged, even numbers only. */
        fun outputSize(width: Int, height: Int): Pair<Int, Int> {
            require(width > 0 && height > 0) { "The video size is unknown" }
            val scale = minOf(1.0, 1920.0 / width, 1080.0 / height)
            fun even(v: Double) = ((v / 2).roundToInt() * 2).coerceAtLeast(2)
            return even(width * scale) to even(height * scale)
        }

        /** MP4/Matroska samples (length before each unit) → start codes, which Android's decoders expect. */
        fun toAnnexB(sample: ByteArray, lengthBytes: Int): ByteArray {
            val out = ByteArrayOutputStream(sample.size + 64)
            var p = 0
            while (p + lengthBytes <= sample.size) {
                var n = 0
                repeat(lengthBytes) { n = (n shl 8) or (sample[p++].toInt() and 0xff) }
                require(n >= 0 && n <= sample.size - p) { "Damaged video frame" }
                if (n > 0) { out.write(START_CODE, 0, 4); out.write(sample, p, n) }
                p += n
            }
            return out.toByteArray()
        }

        /** Units between start codes, without the zero padding that may follow them. */
        fun units(annexB: ByteArray): List<ByteArray> {
            val result = ArrayList<ByteArray>()
            var begin = -1
            var i = 0
            fun add(end: Int) {
                var e = end
                while (e > begin && annexB[e - 1].toInt() == 0) e--
                if (begin in 0 until e) result += annexB.copyOfRange(begin, e)
            }
            while (i + 2 < annexB.size) {
                if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                    if (begin >= 0) add(i)
                    begin = i + 3; i += 3
                } else i++
            }
            if (begin >= 0) add(annexB.size)
            return result
        }

        /** Encoder output → MP4 sample; parameter sets and delimiters live in the init segment instead. */
        fun lengthPrefixed(annexB: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(annexB.size + 16)
            for (u in units(annexB)) {
                if (u[0].toInt() and 0x1f in 7..9) continue
                out.write(u.size ushr 24); out.write(u.size ushr 16); out.write(u.size ushr 8); out.write(u.size)
                out.write(u, 0, u.size)
            }
            return out.toByteArray()
        }

        fun avcC(sps: ByteArray, pps: ByteArray): ByteArray {
            require(sps.size >= 4) { "Invalid SPS" }
            val out = ByteArrayOutputStream()
            out.write(1); out.write(sps, 1, 3); out.write(0xff); out.write(0xe1)
            out.write(sps.size ushr 8); out.write(sps.size); out.write(sps, 0, sps.size)
            out.write(1); out.write(pps.size ushr 8); out.write(pps.size); out.write(pps, 0, pps.size)
            // High profile also states 4:2:0 and 8 bit.
            if (sps[1].toInt() and 0xff == 100) { out.write(0xfd); out.write(0xf8); out.write(0xf8); out.write(0) }
            return out.toByteArray()
        }

        private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)

        fun hevcParameterSets(hvcC: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var p = 23
            repeat(hvcC[22].toInt() and 0xff) {
                val type = hvcC[p].toInt() and 0x3f
                val count = u16(hvcC, p + 1); p += 3
                repeat(count) {
                    val n = u16(hvcC, p); p += 2
                    if (type in 32..34) { out.write(START_CODE, 0, 4); out.write(hvcC, p, n) }
                    p += n
                }
            }
            return out.toByteArray()
        }

        fun avcParameterSets(avcC: ByteArray): Pair<ByteArray, ByteArray> {
            var p = 5
            fun sets(mask: Int): ByteArray {
                val out = ByteArrayOutputStream()
                repeat(avcC[p++].toInt() and mask) {
                    val n = u16(avcC, p); p += 2
                    out.write(START_CODE, 0, 4); out.write(avcC, p, n); p += n
                }
                return out.toByteArray()
            }
            val sps = sets(0x1f)
            return sps to sets(0xff)
        }
    }
}
