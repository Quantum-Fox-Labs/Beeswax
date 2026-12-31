package dev.quantumfox.walkie.audio

import android.content.Context
import android.media.AudioManager
import dev.quantumfox.walkie.core.GroupVoices
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.Quality
import dev.quantumfox.walkie.core.isLiveFilm
import dev.quantumfox.walkie.core.joined
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The loudspeaker for voices from groups that play by themselves, and what their videos are seen with. It is a [VoicePlayer] and a
 * [FilmPlayer] of its own, so what comes of them never gets among what contacts say, whatever id those have given it. [GroupVoices]
 * sees to it that only one of all these is heard.
 */
internal class GroupPlayer(
    context: Context,
    onLevel: (Float) -> Unit,
    onOver: (noteId: String, whole: Boolean, audible: Boolean) -> Unit,
    holdWhile: () -> Boolean,
    /** Whether a video from this group is to be seen now. */
    private val shown: (groupId: String) -> Boolean,
    /** No contact is heard and the microphone is closed. Not that none of them waits: they wait for this. */
    filmMay: () -> Boolean,
    contactWaits: () -> Boolean,
    private val onFree: () -> Unit,
) : GroupVoices.Loud {

    private val voice: VoicePlayer = VoicePlayer(context, { true }, { onLevel(it); goOn() }, onOver, sharp = true, othersWait = contactWaits, holdWhile = holdWhile)
    private val audio = context.getSystemService(AudioManager::class.java)
    val film: FilmPlayer = FilmPlayer(
        context,
        claim = { _, _ -> true },
        // The last voice, with the beep after it, has died away.
        voiceIdle = { voice.idle && filmMay() },
        onLevel = { onLevel(it); goOn() },
        // Only one seen to its end counts, see [GroupVoices.over].
        onShown = {},
        onOver = { id, how ->
            onOver(id, how != FilmPlayer.Over.BROKEN, how == FilmPlayer.Over.WATCHED && audio.getStreamVolume(AudioManager.STREAM_MUSIC) != 0)
            onFree()
        },
        // Before it has begun they wait for it only if none of them is heard.
        othersWait = { begun -> (begun || filmMay()) && contactWaits() },
        // It has come by way of the host's phone, and so less evenly.
        startWithMs = 2_500,
        soonMs = 1_500,
    )
    private val far = MutableStateFlow<NotePlayer.Playing?>(null)
    /** How many there are, or of a video how many would last as long. 0 as long as that is not known. */
    @Volatile private var packets = 0
    @Volatile private var filmed = false
    /** Which one it is, and how many of it there have been so far. */
    private var note: Note? = null
    private var given = 0

    /** The group whose voice or video is coming out of the loudspeaker. */
    val group: StateFlow<String?> = joined(voice.playing, film.sounding) { voice.playing.value ?: film.sounding.value }
    /** Which one that is, and how far along. */
    val playing: StateFlow<NotePlayer.Playing?> = joined(group, far) { far.value.takeIf { group.value != null } }

    override val idle get() = voice.idle && film.idle

    override fun begin(note: Note, packets: List<ByteArray>, open: Boolean): Boolean {
        // Android's own recorder makes them in another way. Of one that is still being filmed the beginning may not be here, and its host has said so.
        if (note.video && !(shown(note.contactId) && (open || isLiveFilm(packets)))) return false
        filmed = note.video
        this.note = note
        given = 0
        this.packets = 0
        if (note.video) {
            far.value = NotePlayer.Playing(note.id, 0f)
            film.started(note.contactId, note.id)
        } else {
            voice.start()
            voice.started(note.contactId, note.id)
        }
        more(packets)
        if (!open) end(whole = true)
        // Not before they are there, or it would seem to be at its end.
        if (!note.video) far.value = NotePlayer.Playing(note.id, 0f)
        return true
    }

    override fun more(packets: List<ByteArray>): Boolean {
        val note = note ?: return false
        given += packets.size
        if (note.video) { film.pieces(note.contactId, note.id, packets); return true }
        packets.forEach { voice.packet(note.contactId, it) }
        return voice.expects(note.contactId)
    }

    override fun end(whole: Boolean) {
        val note = note ?: return
        packets = if (note.video) (note.durationMs / Quality.PACKET_MS).toInt() else given
        if (note.video) film.ended(note.contactId, note.id, whole) else voice.ended(note.contactId)
    }

    /** With every packet, so only each fourth is worth telling, as when it is played by hand. */
    private fun goOn() {
        val now = far.value ?: return
        val packets = packets
        if (packets == 0) return
        val played = (if (!filmed) packets - voice.waiting else if (film.sounding.value == null) 0 else (film.heardMs / Quality.PACKET_MS).toInt()).coerceIn(0, packets)
        val part = (played - played % 4).toFloat() / packets
        // Another may have begun meanwhile.
        if (part > now.part) far.compareAndSet(now, NotePlayer.Playing(now.noteId, part))
    }

    override fun hush() { far.value = null; voice.hush(null); film.stop() }
    override fun rest() { voice.stop(); far.value = null }
    override fun free() = onFree()
}
