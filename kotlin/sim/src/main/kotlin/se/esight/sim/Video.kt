package se.esight.sim

import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegLogCallback
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.File
import java.nio.ByteBuffer

/** One decoded frame: BGR pixels in a [BufferedImage]. */
class VideoFrame(val image: BufferedImage, val index: Int, val ptsMs: Long) {
    val pixels: ByteArray get() = (image.raster.dataBuffer as DataBufferByte).data
}

/** Reads a video file frame by frame with FFmpeg (bundled; nothing to install). */
class VideoReader(val file: File) : AutoCloseable {
    private val grabber = FFmpegFrameGrabber(file).apply {
        pixelFormat = avutil.AV_PIX_FMT_BGR24
        start()
    }
    val width: Int = grabber.imageWidth
    val height: Int = grabber.imageHeight
    val fps: Double = grabber.frameRate.takeIf { it > 0 && it < 1000 } ?: 30.0
    val frameCount: Int = grabber.lengthInVideoFrames
    private var next = 0

    private val pool = Array(1) { BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR) }

    /** The next frame, or null at the end. */
    fun read(): VideoFrame? {
        while (true) {
            val f = grabber.grabImage() ?: return null
            val buf = f.image?.getOrNull(0) as? ByteBuffer ?: continue
            val img = pool[next % pool.size]
            val dst = (img.raster.dataBuffer as DataBufferByte).data
            val row = width * 3
            val stride = f.imageStride
            if (stride == row) {
                buf.position(0); buf.get(dst, 0, row * height)
            } else {
                for (y in 0 until height) { buf.position(y * stride); buf.get(dst, y * row, row) }
            }
            val idx = next++
            val pts = if (f.timestamp > 0) f.timestamp / 1000 else (idx * 1000.0 / fps).toLong()
            return VideoFrame(img, idx, pts)
        }
    }

    override fun close() {
        try { grabber.stop() } catch (_: Throwable) {}
        grabber.release()
    }

    companion object {
        init {
            avutil.av_log_set_level(avutil.AV_LOG_ERROR)
            FFmpegLogCallback.setLevel(avutil.AV_LOG_ERROR)
        }
    }
}
