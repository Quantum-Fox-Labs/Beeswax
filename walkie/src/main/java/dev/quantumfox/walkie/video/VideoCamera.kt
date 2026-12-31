package dev.quantumfox.walkie.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import dev.quantumfox.walkie.audio.MicEnd
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.sqrt

/**
 * The camera behind the Video switch: a picture of oneself while it is open, and a small MP4
 * for as long as the button is held. Opened for photos it has no recorder and never touches the
 * microphone, and gives a JPEG for a tap.
 *
 * The recorder is made ready before it is wanted, as it takes most of a second. There are two:
 * [FilmRecorder], which gives the video in pieces while it is being recorded, and Android's own,
 * which gives a file at the end. [live] is asked each time which it shall be. Where the first does
 * not work it is always the second.
 *
 * Everything happens on one thread of its own, and what is passed in is called there too, but for
 * what [FilmRecorder] calls on its own threads.
 */
internal class VideoCamera(context: Context, private val live: () -> Boolean, private val onChange: (Look?) -> Unit) {

    /** What the preview shows: its size as the camera gives it, and how that is turned. */
    class Look(val size: Size, val sensorTurn: Int)

    private val app = context.applicationContext
    private val cameras = app.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("walkie-camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    /** One of these two at most. */
    private var film: FilmRecorder? = null
    private var recorder: MediaRecorder? = null
    /** Lets go of the recorders that were there before, once the camera has the next. */
    private val replaced = ArrayList<() -> Unit>()
    private var file: RandomAccessFile? = null
    private var look: Look? = null
    private var fps: android.util.Range<Int>? = null
    private var turned = 0
    /** Goes up at every open and close, so that an answer to an earlier one is known for it. */
    private var turn = 0
    private var ready = false
    private var released = false

    private class Take(val onStarted: () -> Unit, val onLevel: (Float) -> Unit, val onPiece: (ByteArray) -> Unit, val onDone: (ByteArray?, Long, MicEnd) -> Unit) {
        var since = 0L
        @Volatile var end = MicEnd.LET_GO
    }
    private var take: Take? = null

    /** Whether what is being recorded comes in pieces. To be asked in onStarted. */
    val isLive get() = film != null

    /** Opened for photos: what they are taken with, and the one that is being taken. */
    private var forPhotos = false
    private var stills: ImageReader? = null
    private class Shot(val screenTurn: Int, val onDone: (ByteArray?) -> Unit)
    private var shot: Shot? = null
    private var sensor = 90
    private var mirrored = false

    fun has(front: Boolean) = idOf(front) != null

    private fun idOf(front: Boolean): String? = runCatching {
        val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        cameras.cameraIdList.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
    }.getOrNull()

    /** The caller has checked for the camera and microphone permissions. [screenTurn]: how the phone is held, see [turnTo]. */
    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, front: Boolean, screenTurn: Int, photos: Boolean) = post {
        if (released) return@post
        shut(MicEnd.LET_GO)
        val mine = turn
        attempt {
            val id = checkNotNull(idOf(front) ?: idOf(!front)) { "No camera" }
            val about = cameras.getCameraCharacteristics(id)
            val sizes = about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(MediaRecorder::class.java)
            val size = sizes.filter { it.width * 3 == it.height * 4 && it.width in 320..480 }.maxByOrNull { it.width }
                ?: sizes.filter { it.width >= 320 }.minBy { it.width * it.height }
            fps = about.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.filter { it.upper >= FPS }?.minWithOrNull(compareBy({ it.upper }, { -it.lower }))
            sensor = about.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            mirrored = about.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            turned = turnedBy(screenTurn)
            val focus = about.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val photoSize = if (photos) stillSize(about) else null
            forPhotos = photos
            look = Look(size, sensor)
            texture.setDefaultBufferSize(size.width, size.height)
            preview = Surface(texture)
            cameras.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (mine != turn) return camera.close()
                    device = camera
                    attempt { if (photoSize != null) prepareStills(photoSize, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE.takeIf { it in focus }) else prepare() }
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); if (mine == turn) failed("disconnected") }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); if (mine == turn) failed("error $error") }
            }, handler)
        }
    }

    fun close() = post { shut(MicEnd.LET_GO) }

    /**
     * The phone is held another way now: as a screen turned by [screenTurn] degrees. A video goes by how it is held as it
     * begins, for it has one turn for all of it.
     */
    fun turnTo(screenTurn: Int) = post {
        if (preview == null) return@post
        val now = turnedBy(screenTurn)
        if (now == turned) return@post
        turned = now
        // Android's own recorder has been told already, and can be told only once.
        if (recorder != null && take.let { it == null || it.since == 0L }) attempt { prepare(live = false) }
    }

    /** Not to be used after this. */
    fun release() = post {
        released = true
        shut(MicEnd.LET_GO)
        // A camera that was still opening is handed over only after this, by way of another thread
        // on newer phones. With nobody here to take it and close it, it would stay open for good.
        handler.postDelayed({ thread.quitSafely() }, HAND_OVER_MS)
    }

    /**
     * Begins once the camera is ready. [onDone] always comes, with null when there is nothing to
     * keep, or when it has all gone to [onPiece] already: that is called only if [isLive], and on
     * the same thread as [onDone] then.
     */
    fun record(onStarted: () -> Unit, onLevel: (Float) -> Unit, onPiece: (ByteArray) -> Unit, onDone: (ByteArray?, Long, MicEnd) -> Unit) {
        val wanted = Take(onStarted, onLevel, onPiece, onDone)
        val posted = post {
            if (take != null || preview == null || stills != null) wanted.onDone(null, 0, MicEnd.CAMERA_FAILED)
            else { take = wanted; if (ready) begin() }
        }
        if (!posted) onDone(null, 0, MicEnd.CAMERA_FAILED)
    }

    fun stop() { post { finish(MicEnd.LET_GO) } }

    /**
     * One photo, upright for a phone held as a screen turned by [screenTurn], as soon as the camera is ready. Null
     * if there is none, and one of the two always comes.
     */
    fun shoot(screenTurn: Int, onDone: (ByteArray?) -> Unit) {
        val posted = post {
            if (shot != null || preview == null || !forPhotos) return@post onDone(null)
            val now = Shot(screenTurn, onDone).also { shot = it }
            handler.postDelayed({ if (shot === now) developed(null) }, PHOTO_WITHIN_MS)
            if (ready) click()
        }
        if (!posted) onDone(null)
    }

    private fun post(what: () -> Unit) = handler.post(what)

    private inline fun attempt(what: () -> Unit) {
        try { what() } catch (e: Exception) { failed("${e.javaClass.simpleName}: ${e.message}") }
    }

    private fun failed(why: String) {
        Log.w(TAG, "Camera: $why")
        shut(MicEnd.CAMERA_FAILED)
        onChange(null)
    }

    private fun shut(end: MicEnd) {
        finish(end, more = false)
        developed(null)
        turn++
        ready = false
        runCatching { session?.close() }
        runCatching { device?.close() }
        letGo()
        preview?.release()
        session = null; device = null; preview = null; look = null
    }

    private fun letGo() {
        replace()
        replaced.forEach { letGo -> runCatching { letGo() } }
        replaced.clear()
        runCatching { file?.close() }
        runCatching { stills?.close() }
        file = null; stills = null; focusing = null
    }

    private fun turnedBy(screenTurn: Int) = if (mirrored) (sensor + screenTurn) % 360 else (sensor - screenTurn + 360) % 360

    // ---- photos ----

    private var focusing: Int? = null

    /** Not much more than is sent, or the phone would only be throwing most of it away. */
    private fun stillSize(about: CameraCharacteristics): Size {
        val sizes = about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.JPEG)
        val large = sizes.filter { maxOf(it.width, it.height) >= PHOTO_SIDE }
        return large.filter { it.width * 3 == it.height * 4 }.minByOrNull { it.width }
            ?: large.minByOrNull { it.width * it.height } ?: sizes.maxBy { it.width * it.height }
    }

    @Suppress("DEPRECATION")
    private fun prepareStills(size: Size, focus: Int?) {
        val camera = device ?: return
        val show = preview ?: return
        val mine = turn
        focusing = focus
        val made = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also { stills = it }
        made.setOnImageAvailableListener({ from ->
            val jpeg = runCatching { from.acquireLatestImage()?.use { image -> image.planes[0].buffer.let { ByteArray(it.remaining()).also(it::get) } } }.getOrNull()
            if (stills === from && jpeg != null) developed(jpeg)
        }, handler)
        camera.createCaptureSession(listOf(show, made.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(now: CameraCaptureSession) {
                if (mine != turn) return
                session = now
                attempt {
                    now.setRepeatingRequest(ask(now, CameraDevice.TEMPLATE_PREVIEW, show), object : CameraCaptureSession.CaptureCallback() {
                        private var since = 0L
                        // The first pictures of a camera are often black: it has yet to see how light it is.
                        override fun onCaptureCompleted(on: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                            if (ready || mine != turn) return
                            val at = SystemClock.elapsedRealtime()
                            if (since == 0L) since = at
                            val light = result.get(CaptureResult.CONTROL_AE_STATE)
                            val settling = light == CaptureResult.CONTROL_AE_STATE_INACTIVE || light == CaptureResult.CONTROL_AE_STATE_SEARCHING
                            if (settling && at - since < LIGHT_WITHIN_MS) return
                            ready = true
                            if (shot != null) click()
                        }
                    }, handler)
                    look?.let(onChange)
                }
            }
            override fun onConfigureFailed(now: CameraCaptureSession) { if (mine == turn) failed("not configured") }
        }, handler)
    }

    private fun ask(on: CameraCaptureSession, how: Int, onto: Surface) = on.device.createCaptureRequest(how).apply {
        addTarget(onto)
        focusing?.let { set(CaptureRequest.CONTROL_AF_MODE, it) }
    }.build()

    private fun click() = attempt {
        val now = shot ?: return
        session!!.capture(ask(session!!, CameraDevice.TEMPLATE_STILL_CAPTURE, stills!!.surface), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(on: CameraCaptureSession, request: CaptureRequest, why: CaptureFailure) { if (shot === now) developed(null) }
        }, handler)
    }

    /**
     * Turned upright, made small, and written anew, so that nothing the camera put into the file
     * goes with it: not the time, not the make of the phone, not a place.
     */
    private fun developed(jpeg: ByteArray?) {
        val now = shot ?: return
        shot = null
        val done = if (jpeg == null) null else runCatching {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, size)
            val side = maxOf(size.outWidth, size.outHeight)
            size.inJustDecodeBounds = false
            size.inSampleSize = generateSequence(1) { it * 2 }.first { side / (it * 2) < PHOTO_SIDE }
            val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, size)
            val by = minOf(1f, PHOTO_SIDE.toFloat() / maxOf(raw.width, raw.height))
            val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postScale(by, by); postRotate(turnedBy(now.screenTurn).toFloat()) }, true)
            photoOf(upright)
        }.onFailure { Log.w(TAG, "Photo: ${it.javaClass.simpleName}") }.getOrNull()
        now.onDone(done)
    }

    // ---- videos ----

    /**
     * The camera may still be putting pictures into the last recorder, and gives up altogether
     * if that goes before it has been given the next.
     */
    private fun replace() {
        film?.let { replaced.add(it::release) }
        recorder?.let { replaced.add(it::release) }
        film = null; recorder = null
    }

    private fun prepare(live: Boolean = !liveFails && live()) {
        ready = false
        val camera = device ?: return
        replace()
        runCatching { file?.close() }
        val show = preview ?: return
        val size = look?.size ?: return
        if (!live) return prepareFile(camera, show, size)
        try {
            lateinit var made: FilmRecorder
            made = FilmRecorder(size, fps?.upper ?: 30) { why -> post { broke(made, why) } }
            film = made
            connect(camera, show, made.surface, { film === made }, ::notLive)
        } catch (e: Exception) {
            // The camera itself has gone. That says nothing about recording live.
            if (e is CameraAccessException || e is IllegalStateException && film != null) throw e
            notLive("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Android's own recorder this time. Twice in a row, and it is that until the app is started again. */
    private fun notLive(why: String) {
        Log.w(TAG, "No live video here: $why")
        wentWrong()
        attempt { prepare(live = false) }
    }

    /** Once may be another app with the microphone. Used on [handler] only. */
    private fun wentWrong() { if (++wrong >= 2) liveFails = true }

    private fun broke(which: FilmRecorder, why: String) {
        if (film !== which) return
        wentWrong()
        // Let go in the meantime, it is finishing already.
        if (take.let { it != null && it.since != 0L }) failed(why)
    }

    @Suppress("DEPRECATION")
    private fun prepareFile(camera: CameraDevice, show: Surface, size: Size) {
        val made = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else MediaRecorder()).also { recorder = it }
        made.setAudioSource(MediaRecorder.AudioSource.MIC)
        if (Build.VERSION.SDK_INT >= 30) made.setPrivacySensitive(true) // See microphone().
        made.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        made.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        made.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        made.setVideoSize(size.width, size.height)
        made.setVideoFrameRate(fps?.upper ?: 30)
        made.setVideoEncodingBitRate(VIDEO_BITS)
        made.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        made.setAudioChannels(1)
        made.setAudioSamplingRate(16_000)
        made.setAudioEncodingBitRate(SOUND_BITS)
        made.setOrientationHint(turned)
        made.setMaxDuration(MOST_MS.toInt())
        made.setMaxFileSize(MOST_BYTES)
        made.setOutputFile(nameless().fd)
        made.setOnInfoListener { _, what, _ ->
            if (recorder === made) if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) finish(MicEnd.VIDEO_FULL)
        }
        // One that has been replaced may still complain, as it does after a press too short to hold a picture.
        made.setOnErrorListener { _, what, _ -> if (recorder === made) failed("recorder $what") }
        made.prepare()
        connect(camera, show, made.surface, { recorder === made }, ::failed)
    }

    /** [onNot]: the camera will not work with that recorder. [current]: it has not been replaced since. */
    @Suppress("DEPRECATION")
    private fun connect(camera: CameraDevice, show: Surface, onto: Surface, current: () -> Boolean, onNot: (String) -> Unit) {
        val mine = turn
        camera.createCaptureSession(listOf(show, onto), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(now: CameraCaptureSession) {
                if (mine != turn || !current()) return
                session = now
                replaced.forEach { letGo -> runCatching { letGo() } }
                replaced.clear()
                attempt {
                    run(now, listOf(show))
                    ready = true
                    look?.let(onChange)
                    if (take != null) begin()
                }
            }
            override fun onConfigureFailed(now: CameraCaptureSession) { if (mine == turn && current()) onNot("not configured") }
        }, handler)
    }

    private fun run(on: CameraCaptureSession, onto: List<Surface>) {
        val request = on.device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            onto.forEach(::addTarget)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            fps?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        on.setRepeatingRequest(request.build(), null, handler)
    }

    /**
     * Android's recorder can only write to a file. This one loses its name before anything is
     * in it, so that nothing can open it and it is gone when it is closed, or the app dies.
     */
    private fun nameless(): RandomAccessFile {
        val path = File(app.noBackupFilesDir, "walkie/recording").apply { parentFile?.mkdirs() }
        return RandomAccessFile(path, "rw").also { file = it; it.setLength(0); check(path.delete()) { "The recording kept its name" } }
    }

    private fun begin() = attempt {
        val now = take ?: return
        val made = film
        if (made != null) { beginLive(now, made); return }
        run(session!!, listOf(preview!!, recorder!!.surface))
        recorder!!.start()
        ready = false
        now.since = SystemClock.elapsedRealtime()
        now.onStarted()
        measure(now)
    }

    private fun beginLive(now: Take, made: FilmRecorder) {
        val mine = turn
        ready = false
        now.since = SystemClock.elapsedRealtime()
        // Before the camera, so that the microphone is on by the first picture.
        made.start(
            turn = turned,
            onLevel = now.onLevel,
            onPiece = now.onPiece,
            onFull = { post { if (take === now) finish(MicEnd.VIDEO_FULL) } },
            onDone = { lengthMs, well ->
                now.onDone(null, lengthMs, if (well == false && now.end == MicEnd.LET_GO) MicEnd.CAMERA_FAILED else now.end)
                post {
                    if (well == true) wrong = 0 else if (well == false) wentWrong()
                    if (mine == turn) attempt { prepare() }
                }
            },
        )
        run(session!!, listOf(preview!!, made.surface))
        now.onStarted()
    }

    private fun measure(now: Take) {
        if (take !== now) return
        // Not every phone keeps to the limit it was given.
        if (SystemClock.elapsedRealtime() - now.since >= MOST_MS + 300) return finish(MicEnd.VIDEO_FULL)
        now.onLevel(sqrt((runCatching { recorder?.maxAmplitude }.getOrNull() ?: 0) / 32_767f).coerceIn(0f, 1f))
        handler.postDelayed({ measure(now) }, 100)
    }

    private fun finish(end: MicEnd, more: Boolean = true) {
        val now = take ?: return
        take = null
        if (now.since == 0L) return now.onDone(null, 0, end)
        val lengthMs = (SystemClock.elapsedRealtime() - now.since).coerceAtMost(MOST_MS)
        // Fails when the camera has been taken away. What was recorded until then is still good.
        runCatching { run(session!!, listOf(preview!!)) }
        // It still has to finish. onDone and the next recorder follow when it has.
        film?.let { now.end = end; it.stop(); return }
        // It throws when there is not a single picture in it yet.
        val whole = runCatching {
            recorder!!.stop()
            file!!.run { seek(0); ByteArray(length().toInt()).also(::readFully) }
        }.onFailure { Log.w(TAG, "Nothing recorded: ${it.message}") }.getOrNull()
        now.onDone(whole?.takeIf { lengthMs >= LEAST_MS && it.isNotEmpty() }, lengthMs, end)
        if (more) attempt { prepare() }
    }

    companion object {
        private const val TAG = "QFWalkie"

        /** This phone cannot do it. Known until the app is started again. */
        @Volatile private var liveFails = false
        /** How often in a row it did not work. */
        @Volatile private var wrong = 0

        /** As a photo is sent: made anew, so that nothing of the file it came from goes with it. */
        fun photoOf(image: Bitmap): ByteArray? = PHOTO_QUALITIES.firstNotNullOfOrNull { quality ->
            ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray().takeIf { it.size <= PHOTO_BYTES }
        }

        const val MOST_MS = 20_000L
        /** Shorter than that was not meant. */
        private const val LEAST_MS = 500L
        private const val HAND_OVER_MS = 5_000L
        private const val FPS = 15
        private const val VIDEO_BITS = 200_000
        private const val SOUND_BITS = 24_000
        /** Well within what a note can hold, for a phone that takes no notice of the bitrate. */
        private const val MOST_BYTES = 1_500_000L
        /** Fills the screen of most phones, and through Tor still arrives in seconds. */
        const val PHOTO_SIDE = 1_280
        private const val PHOTO_BYTES = 400_000
        private val PHOTO_QUALITIES = listOf(80, 65, 50, 30)
        private const val PHOTO_WITHIN_MS = 8_000L
        private const val LIGHT_WITHIN_MS = 1_000L
    }
}
