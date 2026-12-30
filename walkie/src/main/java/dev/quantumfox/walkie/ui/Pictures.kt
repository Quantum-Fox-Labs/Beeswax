package dev.quantumfox.walkie.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withMatrix
import dev.quantumfox.walkie.core.Picture
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** Pictures ready to be drawn. The ones that came from other phones are looked at before they are opened. */
internal object Faces {
    private const val SIDE = 256
    /** Bigger than anything this app sends. */
    private const val MOST_SIDE = 1_024
    /** By size: enough for more than a hundred of them. */
    private val ready = object : LruCache<String, Bitmap>(32 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun of(picture: Picture?): Bitmap? {
        if (picture == null) return null
        ready.get(picture.mark)?.let { return it }
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(picture.jpeg, 0, picture.jpeg.size, size)
        if (size.outWidth !in 1..MOST_SIDE || size.outHeight !in 1..MOST_SIDE) return null
        return BitmapFactory.decodeByteArray(picture.jpeg, 0, picture.jpeg.size)?.also { ready.put(picture.mark, it) }
    }

    /** Small, square, and made anew, so nothing the camera wrote into the file goes with it. */
    fun make(crop: CropView): Picture? {
        val image = crop.cut(SIDE)
        for (quality in listOf(88, 75, 60, 40)) {
            val out = ByteArrayOutputStream()
            image.compress(Bitmap.CompressFormat.JPEG, quality, out)
            Picture.of(out.toByteArray())?.let { return it }
        }
        return null
    }

    /** What the person picked, no larger than a screen has use for. Null if it is no picture. Slow. */
    fun open(context: Context, uri: Uri): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sample(info.size.width, info.size.height))
            }
        } else {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, size) }
            size.inSampleSize = sample(size.outWidth, size.outHeight)
            size.inJustDecodeBounds = false
            val flat = context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, size) }
            flat?.let { upright(it, runCatching { context.contentResolver.openInputStream(uri)!!.use(::ExifInterface) }.getOrNull()) }
        }
    }.getOrNull()

    /** The same from a picture in memory. */
    fun open(bytes: ByteArray): Bitmap? = open(bytes, ::sample)

    /** Its shorter side no smaller than [side], unless it is so long that it would take too much memory. */
    fun small(bytes: ByteArray, side: Int): Bitmap? = open(bytes) { width, height ->
        var by = 1
        while (min(width, height) / (by * 2) >= side) by *= 2
        while ((width / by).toLong() * (height / by) > 1_500_000) by *= 2
        by
    }

    private fun open(bytes: ByteArray, by: (Int, Int) -> Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(by(info.size.width, info.size.height))
            }
        } else {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            size.inSampleSize = by(size.outWidth, size.outHeight)
            size.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)?.let { upright(it, runCatching { ExifInterface(bytes.inputStream()) }.getOrNull()) }
        }
    }.getOrNull()

    /** Many cameras only write down how the phone was held. From Android 9 on this is seen to there. */
    private fun upright(image: Bitmap, exif: ExifInterface?): Bitmap {
        val way = exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) ?: return image
        val turn = Matrix()
        when (way) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> turn.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { turn.setRotate(90f); turn.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> turn.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { turn.setRotate(-90f); turn.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> turn.setRotate(-90f)
            else -> return image
        }
        return Bitmap.createBitmap(image, 0, 0, image.width, image.height, turn, true)
    }

    private fun sample(width: Int, height: Int): Int {
        var by = 1
        while (max(width, height) / by > 2_000) by *= 2
        return by
    }
}

/** A picture to move and pinch under a round window. Left alone, it takes the middle. */
@SuppressLint("ViewConstructor")
internal class CropView(context: Context, private val image: Bitmap) : View(context) {
    private val place = Matrix()
    private var least = 1f
    private var scale = 1f
    private var x = 0f
    private var y = 0f
    private var lastX = 0f
    private var lastY = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 7, 7, 7) }
    private val outside = Path()

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val now = (scale * detector.scaleFactor).coerceIn(least, least * 6)
            x = detector.focusX - (detector.focusX - x) * now / scale
            y = detector.focusY - (detector.focusY - y) * now / scale
            scale = now
            settle()
            return true
        }
    })

    override fun onMeasure(width: Int, height: Int) = super.onMeasure(width, width)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val side = w.toFloat()
        least = max(side / image.width, side / image.height)
        scale = least
        x = (side - image.width * scale) / 2
        y = (side - image.height * scale) / 2
        outside.reset()
        outside.fillType = Path.FillType.EVEN_ODD
        outside.addRect(0f, 0f, side, side, Path.Direction.CW)
        outside.addCircle(side / 2, side / 2, side / 2, Path.Direction.CW)
        settle()
    }

    /** The window is always full of picture. */
    private fun settle() {
        // Never above zero: where it fits exactly, rounding can leave a hair of a pixel.
        x = x.coerceIn(minOf(0f, width - image.width * scale), 0f)
        y = y.coerceIn(minOf(0f, width - image.height * scale), 0f)
        place.setScale(scale, scale)
        place.postTranslate(x, y)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(image, place, paint)
        canvas.drawPath(outside, shade)
    }

    @SuppressLint("ClickableViewAccessibility") // Nothing here is a click, and leaving it alone is a good answer.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        // The middle of the fingers that stay, so that lifting one does not make it jump.
        val lifted = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val fingers = (0 until event.pointerCount).filter { it != lifted }
        val nowX = fingers.map(event::getX).average().toFloat()
        val nowY = fingers.map(event::getY).average().toFloat()
        if (event.actionMasked == MotionEvent.ACTION_MOVE && !pinch.isInProgress) {
            x += nowX - lastX
            y += nowY - lastY
            settle()
        }
        lastX = nowX
        lastY = nowY
        return true
    }

    fun cut(side: Int): Bitmap = createBitmap(side, side).also { out ->
        val shrink = side / width.toFloat()
        // Halved until it is close, or a big photo comes out speckled.
        var from = image
        var by = scale * shrink
        while (by < .5f) {
            from = Bitmap.createScaledBitmap(from, max(1, from.width / 2), max(1, from.height / 2), true)
            by *= 2
        }
        val whole = Matrix().apply {
            setScale(image.width * scale * shrink / from.width, image.height * scale * shrink / from.height)
            postTranslate(x * shrink, y * shrink)
        }
        Canvas(out).apply { drawColor(Color.BLACK) }.withMatrix(whole) { drawBitmap(from, 0f, 0f, paint) }
    }
}
