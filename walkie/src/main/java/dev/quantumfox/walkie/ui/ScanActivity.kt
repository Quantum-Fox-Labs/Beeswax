package dev.quantumfox.walkie.ui

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.R
import java.text.NumberFormat

/** The stock scanner in our own frame, which also lets it follow the way the phone is held. */
class ScanActivity : CaptureActivity() {
    private lateinit var camera: ScanView

    override fun attachBaseContext(base: Context) = super.attachBaseContext(Choices.sized(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.keepFromAutofill()
        savedInstanceState?.let { camera.startAt(it.getFloat(ZOOM, 1f)) }
    }

    override fun initializeContent(): DecoratedBarcodeView {
        setContentView(R.layout.wk_scan)
        val scanner = findViewById<DecoratedBarcodeView>(R.id.wkScanner)
        camera = scanner.barcodeView as ScanView
        val ring = scanner.findViewById<View>(R.id.wkScanTap)
        camera.onFocus = { x, y -> ring.showAt(x, y) }
        val button = scanner.findViewById<TextView>(R.id.wkScanZoom)
        // The phone's own buttons may lie over the picture.
        ViewCompat.setOnApplyWindowInsetsListener(button) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.translationY = -bars.bottom.toFloat()
            v.translationX = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) bars.left.toFloat() else -bars.right.toFloat()
            insets
        }
        val number = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
        camera.onZoom = { now, most ->
            button.isVisible = Sight.next(1f, most) > 1f
            button.text = getString(R.string.wk_scan_zoom, number.format(now))
            button.contentDescription = getString(R.string.wk_scan_zoom_cd, number.format(now))
            button.setOnClickListener { camera.zoomTo(Sight.next(now, most)) }
        }
        return scanner
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putFloat(ZOOM, camera.zoom)
    }

    /** Drawn in on the place that was tapped, and gone again. */
    private fun View.showAt(x: Float, y: Float) {
        animate().cancel()
        translationX = x - width / 2f
        translationY = y - height / 2f
        alpha = 1f; scaleX = 1.4f; scaleY = 1.4f
        animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(220).withEndAction { animate().alpha(0f).setStartDelay(500).setDuration(300) }
    }

    private companion object { const val ZOOM = "zoom" }
}
