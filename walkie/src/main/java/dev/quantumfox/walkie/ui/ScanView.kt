// The scanner's library works with Android's first camera interface.
@file:Suppress("DEPRECATION")

package dev.quantumfox.walkie.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import com.google.zxing.client.android.camera.open.OpenCameraInterface
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.camera.CameraInstance
import com.journeyapps.barcodescanner.camera.CameraSettings
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The library's scanner, whose camera focuses all the time instead of once in two seconds, looks sharp where it is
 * tapped, and comes closer when two fingers are spread. Coming closer helps a camera that sees nothing sharp from
 * near by: the phone can be held further away.
 */
class ScanView(context: Context, attrs: AttributeSet? = null) : BarcodeView(context, attrs) {

    /** A tap, where the picture is to be sharp. */
    var onFocus: (x: Float, y: Float) -> Unit = { _, _ -> }
    /** How close it is now, and the most this camera can. Also called once at each start of the camera. */
    var onZoom: (now: Float, most: Float) -> Unit = { _, _ -> }

    /** Kept when the camera is opened anew. */
    var zoom = 1f
        private set
    /** The most this camera can, and 0 until it has said so. */
    private var most = 0f

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean { focusAt(e.x, e.y); return true }
    })
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean { zoomTo(zoom * detector.scaleFactor); return true }
    }).apply { isQuickScaleEnabled = false }

    init { isClickable = true }

    override fun createCameraInstance(): CameraInstance {
        // Here and not earlier, as the library makes new settings when it reads what it was started with.
        cameraSettings.focusMode = CameraSettings.FocusMode.CONTINUOUS
        return ScanCamera(context).also { it.cameraSettings = cameraSettings }
    }

    override fun previewStarted() {
        super.previewStarted()
        val camera = cameraInstance as? ScanCamera ?: return
        camera.canZoom { can ->
            if (camera !== cameraInstance) return@canZoom
            most = can.coerceAtMost(CLOSEST)
            zoomTo(zoom)
        }
    }

    /** The first is before there is a camera, from what was kept when the screen was made anew. */
    fun startAt(zoom: Float) { this.zoom = zoom.coerceIn(1f, CLOSEST) }

    fun zoomTo(wanted: Float) {
        if (!isPreviewActive || most == 0f) return
        zoom = wanted.coerceIn(1f, most)
        (cameraInstance as? ScanCamera)?.zoomTo(zoom)
        onZoom(zoom, most)
    }

    @SuppressLint("ClickableViewAccessibility") // performClick does the same, on the middle.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        taps.onTouchEvent(event)
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        focusAt(width / 2f, height / 2f)
        return true
    }

    private fun focusAt(x: Float, y: Float) {
        val camera = cameraInstance as? ScanCamera ?: return
        val shown = previewSize ?: return
        if (!isPreviewActive || width == 0 || height == 0) return
        val at = Sight.onSensor(x, y, width, height, shown.width, shown.height, camera.cameraRotation)
        // Only where there is no other camera. Its picture is shown as in a mirror, and its sensor knows nothing of that.
        val about = Camera.CameraInfo().also { Camera.getCameraInfo(OpenCameraInterface.getCameraId(cameraSettings.requestedCameraId), it) }
        val across = if (about.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) -at.first else at.first
        camera.focusAt(Sight.around(across), Sight.around(at.second))
        onFocus(x, y)
    }

    private companion object { const val CLOSEST = 4f }
}

/** All that is done to the camera itself is done on the library's own thread for it. */
private class ScanCamera(context: Context) : CameraInstance(context) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var wanted = 1f
    @Volatile private var waiting = false

    // These two on the camera's thread only.
    private var steady: String? = null
    private var focusings = 0

    fun canZoom(answer: (Float) -> Unit) = changeCameraParameters { now ->
        val most = if (now.isZoomSupported) now.zoomRatios?.lastOrNull()?.div(100f) ?: 1f else 1f
        main.post { answer(most) }
        now
    }

    /** Fingers are quicker than the camera, so only the last wish counts. */
    fun zoomTo(ratio: Float) {
        wanted = ratio
        if (waiting) return
        waiting = true
        changeCameraParameters { now ->
            waiting = false
            if (now.isZoomSupported) now.zoom = Sight.step(now.zoomRatios.orEmpty(), wanted).coerceIn(0, now.maxZoom)
            now
        }
    }

    /** Sharp and well lit there for a while, and then all the time again as before, for the phone will have moved. */
    fun focusAt(across: IntRange, down: IntRange) = changeCameraParameters { now ->
        val there = listOf(Camera.Area(Rect(across.first, down.first, across.last, down.last), 1000))
        if (now.maxNumFocusAreas > 0) now.focusAreas = there
        if (now.maxNumMeteringAreas > 0) now.meteringAreas = there
        val mode = steady ?: now.focusMode.also { steady = it }
        val mine = ++focusings
        val thread = Handler(checkNotNull(Looper.myLooper()))
        // With any other the library asks the camera every two seconds, and it goes by the new place then.
        val steadily = mode == Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE || mode == Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
        if (steadily && Camera.Parameters.FOCUS_MODE_AUTO in now.supportedFocusModes.orEmpty()) {
            now.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
            // Only once the camera has been told all this, which happens after we return.
            thread.post { withCamera { it.autoFocus(null) } }
        }
        thread.postDelayed({
            if (mine == focusings) withCamera { camera ->
                if (steadily) camera.cancelAutoFocus()
                camera.parameters = camera.parameters.apply {
                    focusMode = mode
                    if (maxNumFocusAreas > 0) focusAreas = null
                    if (maxNumMeteringAreas > 0) meteringAreas = null
                }
            }
        }, HOLD_MS)
        now
    }

    /** Null once it has been closed, and it may refuse at any time. */
    private fun withCamera(what: (Camera) -> Unit) {
        try { cameraManager.camera?.let(what) } catch (e: RuntimeException) { Log.w("Walkie", "Scanner: ${e.javaClass.simpleName}") }
    }

    private companion object { const val HOLD_MS = 4_000L }
}

/** The sums, apart from the camera. */
internal object Sight {
    /** The camera counts from -1000 to 1000, across and down its own sensor. */
    private const val EDGE = 1000
    private const val HALF = 120

    /**
     * Which place of the sensor is seen at [x], [y] of a view of [width] by [height]. The picture, [shownWidth] by
     * [shownHeight] as it is seen, fills the view and is cut off where it is larger. [turned]: by how many degrees
     * the sensor's picture is turned clockwise to be upright.
     */
    fun onSensor(x: Float, y: Float, width: Int, height: Int, shownWidth: Int, shownHeight: Int, turned: Int): Pair<Int, Int> {
        val by = max(width / shownWidth.toFloat(), height / shownHeight.toFloat())
        val right = (x - width / 2f) / (shownWidth * by / 2)
        val down = (y - height / 2f) / (shownHeight * by / 2)
        val (across, along) = when (turned) {
            90 -> down to -right
            180 -> -right to -down
            270 -> -down to right
            else -> right to down
        }
        return onScale(across) to onScale(along)
    }

    private fun onScale(part: Float) = (part * EDGE).roundToInt().coerceIn(-EDGE, EDGE)

    /** A piece around [middle] that does not go over the edge. */
    fun around(middle: Int): IntRange = middle.coerceIn(-EDGE + HALF, EDGE - HALF).let { it - HALF..it + HALF }

    /** The last of the camera's [ratios], in hundredths and rising, that is not closer than [wanted]. */
    fun step(ratios: List<Int>, wanted: Float) = ratios.indexOfLast { it <= (wanted * 100).roundToInt() }.coerceAtLeast(0)

    /** What the button goes to: the next whole one, and from the closest back to the start. */
    fun next(now: Float, most: Float): Float = (1..BUTTON_MOST).map(Int::toFloat).firstOrNull { it > now + 0.05f && it <= most + 0.05f } ?: 1f

    private const val BUTTON_MOST = 3
}
