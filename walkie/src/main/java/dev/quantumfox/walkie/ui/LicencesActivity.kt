package dev.quantumfox.walkie.ui

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.walkie.databinding.WkLicenceBinding
import dev.quantumfox.walkie.databinding.WkLicencesBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What Beeswax is built with, and the terms that comes with. Behind the last row of the settings. */
class LicencesActivity : WalkieScreen() {
    private lateinit var views: WkLicencesBinding

    /** Where it was open, for when the page is made anew and the text is not there yet. */
    private var place = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = WkLicencesBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.padForSystemBars {}
        views.wkBack.setOnClickListener { finish() }
        place = savedInstanceState?.getInt(PLACE) ?: 0
        lifecycleScope.launch {
            val pieces = withContext(Dispatchers.IO) { piecesOf(assets.open("licences.txt").bufferedReader().use { it.readText() }) }
            views.wkLicences.adapter = Pages(pieces)
            views.wkLicences.setSelection(place)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(PLACE, if (views.wkLicences.adapter == null) place else views.wkLicences.firstVisiblePosition)
    }

    /** It is a long text, of which only what can be seen is laid out. */
    private inner class Pages(private val pieces: List<Piece>) : BaseAdapter() {
        override fun getCount() = pieces.size
        override fun getItem(at: Int) = pieces[at]
        override fun getItemId(at: Int) = at.toLong()
        override fun areAllItemsEnabled() = false
        // With a keyboard a list only goes to what can be chosen. For a finger there is nothing here to press.
        override fun isEnabled(position: Int) = !views.wkLicences.isInTouchMode

        override fun getView(at: Int, old: View?, parent: ViewGroup): View {
            val row = old?.tag as? WkLicenceBinding ?: WkLicenceBinding.inflate(layoutInflater, parent, false).also { it.root.tag = it }
            val piece = pieces[at]
            row.wkPart.fill(piece, Piece.Kind.PART)
            row.wkName.fill(piece, Piece.Kind.NAME)
            row.wkWords.fill(piece, Piece.Kind.TEXT)
            return row.root
        }

        private fun TextView.fill(piece: Piece, kind: Piece.Kind) {
            isVisible = piece.kind == kind
            text = if (isVisible) piece.text else null
        }
    }

    private companion object { const val PLACE = "place" }
}
