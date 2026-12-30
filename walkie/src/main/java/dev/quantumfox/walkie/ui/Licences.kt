package dev.quantumfox.walkie.ui

/** A part of the licences, small enough to be laid out at once. */
internal class Piece(val kind: Kind, val text: String) {
    /** [PART] and [NAME] are headings: of a part of the page, and of what stands under it. */
    enum class Kind { PART, NAME, TEXT }
}

/**
 * assets/licences.txt, for the screen. Its paragraphs have an empty line between them, "# " stands before the heading of
 * a part and "## " before a name. The licences are in there word for word, with lines broken for a page 80 letters wide.
 * On a phone those would break in the middle, so here the lines of a sentence are put together again.
 */
internal fun piecesOf(all: String): List<Piece> = all.split(BETWEEN).filter { it.isNotBlank() }.flatMap { part ->
    when {
        part.startsWith("## ") -> listOf(Piece(Piece.Kind.NAME, part.drop(3).trim()))
        part.startsWith("# ") -> listOf(Piece(Piece.Kind.PART, part.drop(2).trim()))
        else -> part.split(RULE).flatMap(::uncommented).map(::flowing).filter { it.isNotEmpty() }.map { Piece(Piece.Kind.TEXT, it) }
    }
}

/** Some were taken out of a program, with a star before every line. */
private fun uncommented(part: String): List<String> {
    val lines = part.trim().lines().map { it.trim() }
    if (lines.size < 2 || !lines.all { it.startsWith("*") }) return listOf(part)
    return lines.joinToString("\n") { it.drop(1).trim() }.split(BETWEEN)
}

/** The lines of a paragraph put together, each where a sentence or an entry of its own begins on a new one. */
private fun flowing(part: String) = buildString {
    var last = ""
    for (line in part.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
        if (last.isNotEmpty()) append(if (last.length < SHORT || BEGINS.containsMatchIn(line)) '\n' else ' ')
        append(line)
        last = line
    }
}

private val BETWEEN = Regex("\\n(?:[ \\t\\r]*\\n)+")
/** Drawn across the page. */
private val RULE = Regex("(?m)^[ \\t]*[-=]{5,}[ \\t\\r]*$")
/** A line this short was not broken for want of room. */
private const val SHORT = 50
/** What only the first line of something begins with. */
private val BEGINS = Regex("^(?:Copyright|\\([A-Za-z0-9]\\) |All rights reserved|[*-] |\\d+[.)] |https?:|github\\.com/|gitlab\\.torproject\\.org/|Files: )")
