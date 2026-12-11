package org.anthezis.launcher

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.FileDescriptor

/**
 * Builds a time-lapse video from single frames: each frame handed to [add] becomes 1/[fps] of a second of the film, no matter how
 * long it took to come, so frames taken every few seconds play back fast. Call [add] and [finish] from one thread.
 */
class TimeLapse(fd: FileDescriptor, private val w: Int, private val h: Int, private val fps: Int = 30) {
    private val codec: MediaCodec
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var muxing = false
    var frames = 0L
        private set

    init {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    /** [bmp] must be w x h. */
    fun add(bmp: Bitmap) {
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val idx = codec.dequeueInputBuffer(1_000_000)
        if (idx < 0) return
        val img = codec.getInputImage(idx) ?: return
        val yp = img.planes[0]; val up = img.planes[1]; val vp = img.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = px[y * w + x]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                yb.put(y * yp.rowStride + x * yp.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                if ((y and 1) == 0 && (x and 1) == 0) {
                    val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    ub.put((y / 2) * up.rowStride + (x / 2) * up.pixelStride, u.toByte())
                    vb.put((y / 2) * vp.rowStride + (x / 2) * vp.pixelStride, v.toByte())
                }
            }
        }
        codec.queueInputBuffer(idx, 0, w * h * 3 / 2, frames * 1_000_000L / fps, 0)
        frames++
        drain(false)
    }

    private fun drain(end: Boolean) {
        var tries = 0
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!end || ++tries > 300) return; continue }
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start(); muxing = true; continue }
            if (o < 0) continue
            val buf = codec.getOutputBuffer(o)
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
            if (info.size > 0 && muxing && buf != null) {
                buf.position(info.offset); buf.limit(info.offset + info.size)
                muxer.writeSampleData(track, buf, info)
            }
            codec.releaseOutputBuffer(o, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
        }
    }

    fun finish() {
        try {
            val idx = codec.dequeueInputBuffer(1_000_000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, frames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } catch (_: Exception) { }
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
        try { if (muxing) muxer.stop() } catch (_: Exception) { }
        try { muxer.release() } catch (_: Exception) { }
    }
}
