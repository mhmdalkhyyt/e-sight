package se.esight.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * One frame handed to the pipeline. [captureNs] is when the frame was captured (camera) or
 * decoded (video), in the [SystemClock.elapsedRealtimeNanos] time base. For the trace log:
 * [clip] is the playlist index (-1 for the camera), [frameNo] counts decoded frames in the clip
 * (or camera frames since start, including ones dropped while busy), [ptsUs] is the video
 * presentation time (or the camera sensor timestamp).
 */
class FrameIn(
    val image: Image, val crop: Rect, val rotation: Int, val captureNs: Long,
    val clip: Int = -1, val frameNo: Long = 0, val ptsUs: Long = -1,
)

interface FrameSource {
    val name: String
    fun start()
    fun stop()
}

/** Back camera through CameraX, newest frame only (older frames are dropped while detection runs). */
class CameraSource(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val onFrame: (FrameIn) -> Unit,
    private val log: (String) -> Unit,
) : FrameSource {
    override val name = "camera"
    private var executor: ExecutorService? = null
    private var provider: ProcessCameraProvider? = null
    private var frameCount = 0L

    @SuppressLint("UnsafeOptInUsageError")
    override fun start() {
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "camera-analysis") }
        executor = exec
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val p = future.get()
            provider = p
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setTargetRotation(Surface.ROTATION_90) // the app runs in landscape
                .build()
            analysis.setAnalyzer(exec) { proxy ->
                try {
                    val img = proxy.image
                    if (img != null) {
                        val ts = proxy.imageInfo.timestamp
                        // Camera timestamps are usually elapsedRealtime-based; some sensors use uptime.
                        val nowReal = SystemClock.elapsedRealtimeNanos()
                        val captureNs = if (nowReal - ts in 0..5_000_000_000L) ts
                        else nowReal - (System.nanoTime() - ts)
                        onFrame(FrameIn(img, proxy.cropRect, proxy.imageInfo.rotationDegrees, captureNs, -1, frameCount++, ts / 1000))
                    }
                } catch (t: Throwable) {
                    log("Frame error: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    proxy.close()
                }
            }
            try {
                p.unbindAll()
                val cam = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                cam.cameraInfo.cameraState.observe(owner) { st ->
                    log("Camera state ${st.type}${st.error?.let { " error ${it.code}" } ?: ""}")
                }
                log("Camera bound, analysis ${analysis.resolutionInfo?.resolution}")
            } catch (t: Throwable) {
                log("Camera bind failed: ${t.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun stop() {
        ContextCompat.getMainExecutor(context).execute { provider?.unbindAll() }
        executor?.shutdown()
        executor = null
    }
}

/**
 * A video file decoded with MediaCodec into YUV images. Plays in real time like a camera: frames
 * that are already late when detection is free are decoded but skipped. With [maxSpeed] every
 * frame is processed as fast as possible (stress test). Plays the clips in order, loops the
 * playlist, and jumps to the next/previous clip on [ProbeState.videoSkip].
 */
class VideoSource(
    private val context: Context,
    private val uris: List<Uri>,
    private val maxSpeed: Boolean,
    private val onFrame: (FrameIn) -> Unit,
    private val log: (String) -> Unit,
    /** Called when a clip starts: index, playlist size, name, width, height. */
    private val onClip: (Int, Int, String, Int, Int) -> Unit = { _, _, _, _, _ -> },
) : FrameSource {
    override val name = "video"
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start() {
        running = true
        thread = Thread({ runLoop() }, "video-decode").also { it.start() }
    }

    override fun stop() {
        running = false
        thread?.join(2000)
        thread = null
    }

    private fun runLoop() {
        var index = 0
        ProbeState.videoSkip.set(0)
        while (running && uris.isNotEmpty()) {
            val uri = uris[index]
            val name = ProbeState.displayName(context, uri)
            ProbeState.clip = "${index + 1}/${uris.size} $name"
            log("CLIP ${index + 1}/${uris.size} $name")
            var step = 1
            try {
                step = playOnce(uri, index, name)
            } catch (t: Throwable) {
                log("Video error in $name: ${t.javaClass.simpleName}: ${t.message}")
                SystemClock.sleep(500)
            }
            index = Math.floorMod(index + step, uris.size)
        }
        ProbeState.clip = ""
    }

    /** Plays one clip; returns how many clips to move on (1 at the end, or the skip request). */
    private fun playOnce(uri: Uri, index: Int, name: String): Int {
        val ex = MediaExtractor()
        ex.setDataSource(context, uri, null)
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: run { log("No video track in file, skipping"); ex.release(); return 1 }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        val rotation = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val vw = fmt.getInteger(MediaFormat.KEY_WIDTH); val vh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
        log("Video ${vw}x$vh $mime rot $rotation")
        onClip(index, uris.size, name, vw, vh)
        var decoded = 0L

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var startWall = -1L
        var startPts = 0L
        var skipped = 0
        var result = 1
        try {
            while (running) {
                val skip = ProbeState.videoSkip.getAndSet(0)
                if (skip != 0) { result = skip; log("Skip ${if (skip > 0) "to next" else "to previous"} clip"); break }
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(5000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5000)
                if (oi >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        codec.releaseOutputBuffer(oi, false)
                        log("Clip done (skipped $skipped late frames)")
                        break
                    }
                    val frameNo = decoded++
                    val nowUs = SystemClock.elapsedRealtimeNanos() / 1000
                    if (startWall < 0) { startWall = nowUs; startPts = info.presentationTimeUs }
                    val dueUs = startWall + (info.presentationTimeUs - startPts)
                    var process = true
                    if (!maxSpeed) {
                        val wait = dueUs - nowUs
                        if (wait > 0) SystemClock.sleep(wait / 1000)
                        else if (wait < -40_000) process = false // late like a camera frame we missed
                    }
                    if (process) {
                        val img = codec.getOutputImage(oi)
                        if (img != null) {
                            onFrame(FrameIn(img, img.cropRect, rotation, SystemClock.elapsedRealtimeNanos(), index, frameNo, info.presentationTimeUs))
                            img.close()
                        }
                    } else skipped++
                    codec.releaseOutputBuffer(oi, false)
                }
            }
        } finally {
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
            ex.release()
        }
        return result
    }
}
