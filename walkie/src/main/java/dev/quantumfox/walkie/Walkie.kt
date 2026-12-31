package dev.quantumfox.walkie

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import android.view.Surface
import android.webkit.MimeTypeMap
import dev.quantumfox.tor.Route
import dev.quantumfox.tor.Tor
import dev.quantumfox.tor.TorState
import dev.quantumfox.walkie.audio.FilmPlayer
import dev.quantumfox.walkie.audio.GroupPlayer
import dev.quantumfox.walkie.audio.MicEnd
import dev.quantumfox.walkie.audio.NotePlayer
import dev.quantumfox.walkie.video.VideoCamera
import dev.quantumfox.walkie.audio.VoicePlayer
import dev.quantumfox.walkie.audio.VoiceRecorder
import dev.quantumfox.walkie.audio.VoiceDecoder
import dev.quantumfox.walkie.audio.loudness
import dev.quantumfox.walkie.core.AskHere
import dev.quantumfox.walkie.core.Askable
import dev.quantumfox.walkie.core.Asked
import dev.quantumfox.walkie.core.Card
import dev.quantumfox.walkie.core.CardBook
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.Cut
import dev.quantumfox.walkie.core.Errands
import dev.quantumfox.walkie.core.GROUP_FILE_MOST
import dev.quantumfox.walkie.core.GroupBook
import dev.quantumfox.walkie.core.GroupDesk
import dev.quantumfox.walkie.core.GroupHall
import dev.quantumfox.walkie.core.GroupRecord
import dev.quantumfox.walkie.core.GroupRecords
import dev.quantumfox.walkie.core.GroupTalk
import dev.quantumfox.walkie.core.GroupVoices
import dev.quantumfox.walkie.core.HeardInGroup
import dev.quantumfox.walkie.core.InviteHere
import dev.quantumfox.walkie.core.Kept
import dev.quantumfox.walkie.core.Kind
import dev.quantumfox.walkie.core.Lookups
import dev.quantumfox.walkie.core.Moment
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.NoteBook
import dev.quantumfox.walkie.core.Notebooks
import dev.quantumfox.walkie.core.OnionNet
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.Quality
import dev.quantumfox.walkie.core.RingLimit
import dev.quantumfox.walkie.core.SendProblem
import dev.quantumfox.walkie.core.Vault
import dev.quantumfox.walkie.core.WalkieEngine
import dev.quantumfox.walkie.core.WalkieEvent
import dev.quantumfox.walkie.core.askable
import dev.quantumfox.walkie.core.asksHere
import dev.quantumfox.walkie.core.askedInto
import dev.quantumfox.walkie.core.barsOf
import dev.quantumfox.walkie.core.fileName
import dev.quantumfox.walkie.core.following
import dev.quantumfox.walkie.core.groupEngine
import dev.quantumfox.walkie.core.groupStates
import dev.quantumfox.walkie.core.groupTalk
import dev.quantumfox.walkie.core.heardAloud
import dev.quantumfox.walkie.core.hostsAway
import dev.quantumfox.walkie.core.invitesHere
import dev.quantumfox.walkie.core.joined
import dev.quantumfox.walkie.core.keepable
import dev.quantumfox.walkie.core.label
import dev.quantumfox.walkie.core.left
import dev.quantumfox.walkie.core.watchLive
import dev.quantumfox.walkie.core.written
import dev.quantumfox.walkie.ui.Guard
import dev.quantumfox.walkie.ui.Wave
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.Closeable
import java.io.FileNotFoundException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * The walkie-talkie on this phone: Tor, the channels, the microphone and the loudspeaker
 * put together. One per process. [WalkieService] keeps it alive; the screens only look.
 */
class Walkie private constructor(private val context: Context) {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            // Where it happened, and never what the exception says, for that could be about somebody.
            CoroutineExceptionHandler { _, t -> Log.e(TAG, "Unexpected: ${t.javaClass.simpleName} at ${t.stackTrace.take(12).joinToString(" < ")}") },
    )
    private val prefs = context.getSharedPreferences("walkie", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(AudioManager::class.java).also { Guard.protectSound(context) }
    private val tor = Tor.get(context)
    private val switching = Mutex()

    private val _on = MutableStateFlow(prefs.getBoolean(ON, false))
    /** What the person chose, which outlives restarts of the phone. */
    val on: StateFlow<Boolean> = _on.asStateFlow()

    val torState: StateFlow<TorState> get() = tor.state

    /** How this phone reaches Tor, as chosen. The other phone need not do the same. */
    val route: StateFlow<Route> get() = tor.route
    fun chooseRoute(route: Route) = tor.choose(route)

    private val _talking = MutableStateFlow<String?>(null)
    /** Who the microphone is open to. */
    val talking: StateFlow<String?> = _talking.asStateFlow()

    private val _cutOff = MutableSharedFlow<MicEnd>(extraBufferCapacity = 1)
    /** The microphone closed while the button was still down. */
    val cutOff: SharedFlow<MicEnd> = _cutOff.asSharedFlow()

    private val _level = MutableStateFlow(0f)
    /** How loud whoever is speaking is right now, 0 to 1. For the screen. */
    val level: StateFlow<Float> = _level.asStateFlow()

    /** When the button went down, on the clock that counts since the phone started. */
    @Volatile var talkingSince = 0L
        private set
    /** And how long it may stay down. */
    @Volatile var talkingMost = VoiceRecorder.MOST_MS
        private set

    private val _notice = MutableStateFlow<String?>(null)
    /** The name on a channel the other person ended, until it has been read. */
    val endedByOther: StateFlow<String?> = _notice.asStateFlow()

    /** True while one of the screens is showing. */
    @Volatile var visible = false
        private set

    /** Called as screens come and go. */
    fun showing(now: Boolean) {
        visible = now
        if (!now) return
        lookups.keen()
        // While this is off, nothing else looks whether a note's time is up.
        burnDue()
    }

    internal fun burnDue() {
        scope.launch { engine.burnDue() }
        scope.launch { groupLines.burnDue() }
    }

    /** Try everybody now, contacts and the hosts of groups, instead of waiting out the current pause. */
    internal fun hurry() { tor.hurry(); engine.hurry(); groupLines.hurry() }

    /** Returns once it is known who or what [id] is, if anything. Groups are waited for only if it is no contact, and not for ever. */
    internal suspend fun load(id: String) {
        engine.load()
        if (engine.contacts.value.none { it.contact.id == id }) groups.are.first { it != GroupDesk.Are.OPENING }
    }
    /** The same for a note. */
    internal suspend fun loadNote(id: String) {
        engine.load()
        if (notes.of(id) == null) groups.are.first { it != GroupDesk.Are.OPENING }
    }

    private val _quiet = MutableStateFlow(prefs.getBoolean(QUIET, false))
    /** The big mute: nobody is heard but whoever's talk window is on the screen. */
    val quiet: StateFlow<Boolean> = _quiet.asStateFlow()

    fun setQuiet(on: Boolean) {
        prefs.edit().putBoolean(QUIET, on).apply()
        _quiet.value = on
        val here = open
        if (on) { player.hushOthers(here).forEach(::hushed); voices.hush { it != here } }
    }

    // Only contacts are heard as they speak, so what comes of that is written down in their book, whatever id they have given it.
    private val player: VoicePlayer = VoicePlayer(context, ::shouldBeHeard, { _level.value = it }, { id, whole, audible -> engine.notes.run { if (!whole) unheard(id) else if (audible) finished(id) } }) {
        noSpeechNow() || voices.contactsWait(sounding = playingNow() != null)
    }
    private fun playingNow() = player.playing.value
    /** Never over a phone call, nor into our own microphone, nor over what somebody films. */
    private fun noSpeechNow() = _talking.value != null || _dictating.value != null || audio.mode != AudioManager.MODE_NORMAL || films.sounding.value != null

    /** Voices and videos from groups, which play by themselves, as they come or once they are here, see [voices]. What was held back by them goes on when they are over. */
    private val aside: GroupPlayer = GroupPlayer(
        context, { _level.value = it }, { id, whole, audible -> voices.over(id, whole, audible) }, ::noSpeechNow,
        shown = { id -> groups.group(id)?.let { watching(id, it.muted, otherSpeaking = playingNow() != null) } == true },
        filmMay = { playingNow() == null && recorder == null && _talking.value == null },
        contactWaits = { !player.idle },
        onFree = { player.wake() },
    )

    /** What is seen while it is still being filmed. It begins only once nobody is heard, and speech then waits for it. */
    private val films: FilmPlayer = FilmPlayer(
        context,
        claim = ::watched,
        voiceIdle = { player.idle && voices.quiet && recorder == null && _talking.value == null },
        onLevel = { _level.value = it },
        onShown = { engine.notes.heard(it) },
        onOver = ::filmOver,
    )
    /** The one that is seen at the top of the talk window, from a contact or a group. */
    internal val live: StateFlow<FilmPlayer.Live?> = joined(films.live, aside.film.live) { films.live.value ?: aside.film.live.value }
    /** Off the screen, and quiet: what one person or group sent, or all of it. */
    private fun stopFilms(id: String? = null) { films.stop(id); aside.film.stop(id) }

    /** Which contact is heard, speaking or in what they film. */
    private val speaking: StateFlow<String?> = combine(player.playing, films.sounding) { voice, film -> voice ?: film }.stateIn(scope, SharingStarted.Eagerly, null)
    /** Who is heard without anybody having pressed play: that contact, or the group from which a voice or a video is played. */
    val playing: StateFlow<String?> = joined(speaking, aside.group) { speaking.value ?: aside.group.value }

    private val notePlayer = NotePlayer(context)
    /** The kept note being played back because somebody wanted to hear it, if any. */
    internal val keptPlaying: StateFlow<NotePlayer.Playing?> get() = notePlayer.playing
    /** The same, or the voice from a group that plays by itself. Not while that is held back. */
    internal val notePlaying: StateFlow<NotePlayer.Playing?> = joined(notePlayer.playing, aside.playing) { notePlayer.playing.value ?: aside.playing.value }

    private val net = TorNet()

    // Groups: who is in which, and what goes on in them. Contacts are told of invites, and wait for nothing here.
    private val groupStore = EncryptedGroupStore(context)
    private val groupBook = GroupBook(groupStore, System::currentTimeMillis)
    // Not the clock it would take by itself: that one stands still on Android while the phone sleeps.
    private val hall = GroupHall(groupBook, elapsedMs = SystemClock::elapsedRealtime, log = { Log.i(TAG, it) }, voices = { voices }, voice = { note, ago -> voices.came(note, ago) })

    private val contactStore = EncryptedContactStore(context)
    /** The contacts, and the lines to them. Groups have one of their own: see [groups]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val engine: WalkieEngine = WalkieEngine(
        net, contactStore, EncryptedNoteStore(context), player, EncryptedPictureStore(context),
        elapsedMs = SystemClock::elapsedRealtime,
        startQuality = { Choices.startQuality(context) },
        burnAfterMs = { Choices.burnAfter(context).ms },
        inUse = ::inUse,
        log = { Log.i(TAG, it) },
        film = films,
        // Each contact holds a thread or two, and several while they are being called. Otherwise the vault, the photos and Tor itself would wait for one with many contacts.
        io = Dispatchers.IO.limitedParallelism(512),
        aside = hall,
        elsewhere = { groupLines.roundTrips() },
    ).also { hall.pairs = it }
    private fun inUse(noteId: String) =
        notePlayer.playing.value?.noteId == noteId || live.value?.noteId == noteId || photo.value == noteId || reading != null && notesOf(noteId) == reading

    // A second engine for the lines of groups, over the same Tor. Without one it has nothing to do.
    private val groupNotes = EncryptedNoteStore(context, "walkie/groups/notes", "walkie-group-notes", EncryptedNoteStore.LEAST_FREE_OF_GROUPS)
    private val groupLines: WalkieEngine = groupEngine(
        net, groupBook.links, groupNotes, EncryptedPictureStore(context, "walkie/groups/pictures", "walkie-group-pictures"), hall, System::currentTimeMillis, SystemClock::elapsedRealtime,
        burnAfterMs = { Choices.burnAfter(context).ms }, inUse = ::inUse,
        // Somebody is speaking to a contact, or a contact to us, and that is live.
        yieldTo = { player.playing.value != null || films.live.value != null || _talking.value?.let { !isGroup(it) } == true },
        log = { Log.i(TAG, it) },
        elsewhere = { engine.roundTrips() },
    ).also { hall.engine = it }

    /** Whatever is wanted of groups, but for what is said in them: that is asked for here, as with contacts, and the group's id stands for the person. */
    val groups = GroupDesk(
        groupBook, hall, groupLines, scope,
        network = { tor.state.first { it is TorState.Online || it is TorState.NoNetwork } is TorState.Online },
        log = { Log.i(TAG, it) },
    )
    fun isGroup(id: String): Boolean = groups.group(id) != null
    private fun linesOf(id: String) = if (isGroup(id)) groupLines else engine

    /** What has been said and sent, whoever it is with. */
    val notes = Notebooks(engine.notes, groupLines.notes, groupBook.records) { voices.announced(it) }

    /** Which voice or video from a group is played by itself, and when. */
    private val voices: GroupVoices = GroupVoices(
        groupLines.notes, groupBook.records, ::groupAloud,
        waits = {
            GroupVoices.Waits(
                inCall = audio.mode != AudioManager.MODE_NORMAL, micOpen = recorder != null || _talking.value != null || _dictating.value != null,
                keptPlaying = notePlayer.playing.value != null, contactSpeaking = !player.idle || !films.idle,
            )
        },
        out = aside, elapsedMs = SystemClock::elapsedRealtime, log = { Log.i(TAG, it) },
    )
    private val cut: StateFlow<Cut?> = joined(_on, tor.state) { if (!_on.value) Cut.OFF else if (tor.state.value is TorState.NoNetwork) Cut.NO_NETWORK else null }
    /** Everybody there can be a conversation with, contacts first and then groups; see [ContactState.group]. Rings and the lines themselves are about contacts alone: see [engine]. */
    val people: StateFlow<List<ContactState>> = joined(engine.contacts, groupBook.records, groupLines.contacts, hall.now, cut) {
        groupStates(groupBook.records.value, groupLines.contacts.value, hall.now.value, cut.value).let { if (it.isEmpty()) engine.contacts.value else engine.contacts.value + it }
    }

    /** Of contacts, this phone's own, and of groups. */
    internal val pictures: StateFlow<Map<String, Picture>> = joined(engine.pictures.pictures, groupLines.pictures.pictures) {
        groupLines.pictures.pictures.value.let { if (it.isEmpty()) engine.pictures.pictures.value else engine.pictures.pictures.value + it }
    }

    /** [notes], told also when something that would play by itself will not, or the other way round: see [counts]. */
    internal val counted: Flow<List<Note>> = combine(notes.notes, voices.byItself) { all, _ -> all }
    /** Whether the red number counts it. */
    internal fun counts(note: Note) = voices.counts(note)

    /** What contacts have asked this phone's owner into and is not a group here yet: each is a row in Messages. */
    internal val invites: StateFlow<List<InviteHere>> = joined(engine.contacts, groupBook.records) { invitesHere(groupBook.records.value, engine.contacts.value) }
    /** Who of a group asks this phone's owner to connect: each is a row in Messages as well. */
    internal val asks: StateFlow<List<AskHere>> = joined(groupBook.records) { asksHere(groupBook.records.value) }
    /** The red number: messages that wait, and invites and questions whose row nobody has seen, see [InviteHere.counts]. */
    internal val unheard: Flow<Int> = combine(counted, invites, asks) { all, asked, asking -> all.count(::counts) + asked.count { it.counts } + asking.count { it.counts } }
    /** For the host's page of a group: who has been asked and is not in it, and who can be. */
    internal fun asked(groupId: String): Flow<List<Asked>> = combine(groupBook.records, engine.contacts) { all, people -> askedInto(groupId, all, people) }.distinctUntilChanged()
    internal fun askable(groupId: String): Flow<List<Askable>> = combine(groupBook.records, engine.contacts) { all, people -> askable(groupId, all, people) }.distinctUntilChanged()

    /** By group: who is speaking there, and whether what is said here waits for them. A group that is not in it is quiet. */
    internal val groupTalk: StateFlow<Map<String, GroupTalk>> = groupTalk(people, notes.ofGroups, SystemClock::elapsedRealtime).stateIn(scope, SharingStarted.Eagerly, emptyMap())
    /** Whose voice or video from a group can be heard at this moment, by itself or because somebody pressed play. How far it is, is in [notePlaying]. */
    internal val heardInGroup: StateFlow<HeardInGroup?> = joined(notePlaying) {
        notePlaying.value?.let { now ->
            val note = byItself(now.noteId) ?: notes.of(now.noteId)?.takeIf { notes.inGroup(it.id) } ?: return@let null
            HeardInGroup(
                note.contactId, note.id, note.author, if (note.mine) "" else note.from, note.mine, byItself = notePlayer.playing.value == null,
                incognito = !note.mine && groups.group(note.contactId)?.isIncognito(note.author) == true,
            )
        }
    }

    /** What is played or seen by itself in a group at this moment, if it is this one. */
    internal fun byItself(noteId: String): Note? = voices.playing.value?.takeIf { it.id == noteId }

    /** The groups of others whose host has been away for so long that it is worth saying. */
    internal val hostsAway: StateFlow<Set<String>> = people.hostsAway(HOST_AWAY_MS, SystemClock::elapsedRealtime).stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** Whether it is being spoken or recorded on the other phone right now. */
    internal fun isReceiving(noteId: String) = engine.isReceiving(noteId) || groupLines.isReceiving(noteId)
    /** Whether what is being said to that group, or filmed for it, reaches somebody there at this moment, as far as it can be known here. */
    internal fun passedOn(groupId: String) = groupLines.passedOn(groupId) && groupTalk.value[groupId]?.held != true
    /** Whether what is being filmed for them is seen there at this moment. */
    internal fun goesLive(id: String) = if (isGroup(id)) passedOn(id) else engine.goesLive(id)

    /** How much of this phone what was said in a group takes, in bytes. Slow. */
    internal suspend fun roomOf(groupId: String): Long = withContext(Dispatchers.IO) {
        val records = groupBook.records.value
        // On the host's phone also what still waits for its turn.
        groupLines.notes.notes.value.filter { it.contactId == groupId || records.link(it.contactId)?.group == groupId }.sumOf { groupNotes.sizeOf(it.id) }
    }

    /** Once everything above and below exists: these run on other threads from the first line. */
    private fun begin() {
        scope.launch { engine.load(); engine.burnDue() }
        scope.launch { engine.load(); contactsOpen = true; openCards(CardBook.CONTACT) { contactIds().takeIf { contactStore.exists } } }
        // Apart from the contacts, who neither wait for this nor notice if it fails.
        scope.launch {
            groups.open()
            if (groups.are.value == GroupDesk.Are.OPEN) openCards(CardBook.GROUP) { groupIds().takeIf { groupStore.exists } }
            groupLines.burnDue()
            // As below: what is here by now is no news.
            if (notes.arrived()) announce()
        }
        scope.launch { recallNotice() }
        scope.launch { combine(tor.moves, tor.state.map { (it as? TorState.Online)?.run }.distinctUntilChanged(), ::Pair).collect { lookups.keen() } }
        // Somebody speaking now goes before something said earlier, and the microphone
        // must not pick a note up.
        scope.launch { combine(_talking, speaking) { t, p -> t ?: p }.collect { if (it != null) notePlayer.stop() } }
        scope.launch { voices.run() }
        // Whoever has waited for one from a group goes on at once.
        scope.launch { aside.group.collect { if (it == null) player.wake() } }
        scope.launch {
            engine.events.collect { event ->
                when (event) {
                    is WalkieEvent.BurnedByOther -> setNotice(event.name)
                    is WalkieEvent.Ring -> if (event.on) ringArrived(event.contactId) else ringOver(event.contactId, seen = false)
                    is WalkieEvent.RingAnswer -> ringAnswered(event.contactId, event.seen)
                    is WalkieEvent.Met -> Unit
                }
            }
        }
        scope.launch {
            // One whistle at a time: what comes meanwhile is announced by one more.
            engine.load()
            // Said even if there are none, for then nothing changes until the first one comes.
            notes.arrived()
            combine(notes.notes, voices.unplayed) { _, _ -> }.filter { notes.arrived() }.collect { announce() }
        }
        // An invite is a message like any other, and so is somebody who asks to connect.
        scope.launch { groups.invited.collect { announce() } }
        scope.launch { engine.load(); groups.follow(engine.contacts) }
        // Removed while ringing, or with a missed ring still on show.
        scope.launch {
            var before = emptySet<String>()
            engine.contacts.collect { now ->
                val ids = now.mapTo(HashSet()) { it.contact.id }
                (before - ids).forEach { forgetRings(it); drafts.remove(it) }
                forgetCards(CardBook.CONTACT, before - ids)
                before = ids
            }
        }
        // What is played or looked at closes when it goes, alone or with its group.
        scope.launch {
            var before = emptySet<String>()
            notes.ofGroups.collect { now ->
                val ids = now.mapTo(HashSet()) { it.id }
                val gone = before - ids
                before = ids
                if (notePlayer.playing.value?.noteId in gone) notePlayer.stop()
                if (photo.value in gone) closePhoto()
            }
        }
        // And nobody goes on speaking to a group that is over.
        scope.launch {
            var before = emptySet<String>()
            combine(groupBook.records, _talking, ::Pair).collect { (all, to) ->
                val ids = groupIds(all)
                (before - ids).forEach { drafts.remove(it) }
                if ((to in ids || to in before) && all.group(to!!)?.state != GroupRecord.State.IN) stopTalking()
                forgetCards(CardBook.GROUP, before - ids)
                before = ids
            }
        }
        // Burned, from either side, while it was being watched. Asked anew, as these two come apart.
        scope.launch {
            combine(films.live, notes.notes) { _, _ -> }.collect {
                val now = films.live.value ?: return@collect
                if (engine.notes.of(now.noteId)?.burned != false) films.stop(now.contactId)
            }
        }
    }

    // ---- messages coming in ----

    internal val chime = Chime(context)

    /** Not over somebody speaking or a note that plays, nor into the microphone: then right after it. Nor over a ring or a call. */
    private suspend fun announce() = telling.withLock { tell() }
    /** An invite and a message that come at the same moment sound one after the other. */
    private val telling = Mutex()
    private suspend fun tell() {
        val busy = joined(_talking, playing, notePlaying, ringIn) { _talking.value != null || playing.value != null || notePlaying.value != null || ringIn.value != null }
        val fromGroups = joined(aside.group, aside.playing) { aside.group.value != null || aside.playing.value != null }
        val moment = Moment(LATE_MS, busy, fromGroups, inCall = { audio.mode != AudioManager.MODE_NORMAL }, SystemClock::elapsedRealtime)
        while (true) {
            if (!moment.comes()) return
            // Whoever has Beeswax before them sees it come.
            if (!_on.value || visible || !Choices.missedSound(context)) return
            val over = coroutineScope {
                val sound = async { chime.play(); true }
                val stop = launch { combine(busy, _on) { now, on -> now || !on }.first { it }; sound.cancel() }
                sound.join()
                stop.cancel()
                !sound.isCancelled
            }
            // Broken off by somebody who spoke: once more when they have finished.
            if (over) return
        }
    }

    // ---- voice notes ----

    /** Play it from the start, or stop it if it is the one playing. [onwards]: and then what else of theirs has not been heard. */
    fun playOrStop(noteId: String, onwards: Boolean = false): PlayProblem? {
        if (notePlayer.playing.value?.noteId == noteId) { notePlayer.stop(); return null }
        // One that plays by itself: then nothing else that is in line from there is wanted either.
        if (aside.playing.value?.noteId == noteId) { val group = aside.group.value; voices.hush { it == group }; return null }
        if (audio.mode != AudioManager.MODE_NORMAL) return PlayProblem.IN_A_CALL
        if (_talking.value != null || speaking.value != null) return PlayProblem.SOMEBODY_SPEAKING
        notePlayer.play(noteId, notes::audio, { notes.of(it)?.video == true }, notes::heard, { id, played -> notes.finished(id, played) }) { if (onwards) after(it) else null }
        // Now that this plays, nothing else from there begins.
        voices.cut()
        return null
    }

    /** Why a note is not played now. */
    enum class PlayProblem { IN_A_CALL, SOMEBODY_SPEAKING }

    private fun after(noteId: String): String? {
        val contactId = notes.of(noteId)?.contactId ?: return null
        if (audio.mode != AudioManager.MODE_NORMAL) return null
        return notes.notes.value.filter { it.contactId == contactId }.left(::isReceiving).following(noteId)
            // A video would cover the photo that is being looked at. It waits.
            ?.takeIf { !it.video || photo.value == null }?.id
    }

    /** Where a video can be seen. */
    internal fun showVideoOn(noteId: String, surface: Surface) { notePlayer.picture = noteId to surface }
    internal fun videoGone() { notePlayer.picture = null }

    /** Only if it is a video that is playing. */
    internal fun stopVideo() { if (notePlayer.playing.value?.film != null) notePlayer.stop() }

    // ---- videos seen while they are filmed ----

    /** Whether it is shown at once. If so it goes before anything kept, as speech does. */
    private fun watched(contactId: String, noteId: String): Boolean {
        val muted = engine.contacts.value.firstOrNull { it.contact.id == contactId }?.contact?.muted ?: return false
        val now = watching(contactId, muted, otherSpeaking = playingNow().let { it != null && it != contactId })
        if (now) { notePlayer.stop(); voices.cut(); notes.hushed(noteId) }
        return now
    }
    private fun watching(id: String, muted: Boolean, otherSpeaking: Boolean) = watchLive(
        switchOn = Choices.liveVideo(context), personMuted = muted, theirTalkWindowShowing = open == id && openWide,
        photoOpen = photo.value != null, micOpen = recorder != null || _talking.value != null,
        inCall = audio.mode != AudioManager.MODE_NORMAL, otherSpeaking = otherSpeaking,
    )

    private fun filmOver(noteId: String, how: FilmPlayer.Over) {
        // Heard first, for one that was over before it could be said.
        if (how == FilmPlayer.Over.WATCHED && !volumeIsZero) { engine.notes.heard(noteId); return engine.notes.finished(noteId) }
        // Nobody here put an end to it, so the rest of it is news. Unless that is here already, before their eyes.
        if (how == FilmPlayer.Over.BROKEN && engine.notes.of(noteId)?.whole != true) notes.again(noteId)
        engine.notes.unheard(noteId)
    }

    /** Where it can be seen, and that this is gone. */
    internal fun showLiveOn(noteId: String, surface: Surface) { (if (films.live.value?.noteId == noteId) films else aside.film).picture = noteId to surface }
    internal fun liveGone(noteId: String) { for (one in listOf(films, aside.film)) if (one.picture?.first == noteId) one.picture = null }
    internal fun closeLive() = stopFilms()

    private val _photo = MutableStateFlow<String?>(null)
    /** The photo that is open, over whatever else is on the screen. It makes no sound, so nothing has to wait for it. */
    internal val photo: StateFlow<String?> = _photo.asStateFlow()

    internal fun openPhoto(noteId: String) { _photo.value = noteId; stopFilms() }
    internal fun closePhoto() {
        if (_photo.value == null) return
        _photo.value = null
        burnDue()
    }
    /** The file itself. Slow. */
    internal fun fileOf(noteId: String): ByteArray = whole(notes.audio(noteId))
    private fun whole(pieces: List<ByteArray>) =
        ByteArray(pieces.sumOf { it.size }).also { all -> pieces.fold(0) { at, piece -> piece.copyInto(all, at); at + piece.size } }
    /** It is on the screen, all of it at once. */
    internal fun seen(noteId: String) { notes.heard(noteId); notes.finished(noteId) }

    // ---- the conversation ----

    /** With whom the conversation on the screen is. Nothing in it burns by itself while it is being read. */
    @Volatile internal var reading: String? = null
        set(value) { if (field != value) { field = value; if (value == null) burnDue() } }
    private fun notesOf(noteId: String): String? = notes.of(noteId)?.contactId

    /** What has been typed and not sent, by person or group. In memory only. */
    internal val drafts = ConcurrentHashMap<String, String>()

    // ---- one's own notes about contacts and groups ----

    private val cards = CardBook(EncryptedCardStore(context))
    /** Until the contacts have opened, nobody being there does not mean that they are gone. */
    @Volatile private var contactsOpen = false
    private fun contactIds() = engine.contacts.value.mapTo(HashSet()) { it.contact.id }
    /** Those the host has not wiped: of one that was, nothing is to be left. */
    private fun groupIds(all: GroupRecords = groupBook.records.value) = all.groups.filter { it.state != GroupRecord.State.WIPED }.mapTo(HashSet()) { it.id }
    private fun hasCard(key: String): Boolean? = when {
        key.startsWith(CardBook.CONTACT) -> if (contactsOpen) key.removePrefix(CardBook.CONTACT) in contactIds() else null
        else -> if (groups.are.value == GroupDesk.Are.OPEN) key.removePrefix(CardBook.GROUP) in groupIds() else null
    }

    private val _cardsFailed = MutableStateFlow(false)
    /** Some of it is in memory only, most likely because the phone is full. It is tried again until it is kept. */
    internal val cardsFailed: StateFlow<Boolean> = _cardsFailed.asStateFlow()
    private val cardsAgain = Mutex()

    /** Null if it cannot be opened just now. */
    internal suspend fun cardOf(key: String): Card? = withContext(Dispatchers.IO) {
        try { cards.open(key) } catch (e: Exception) { Log.e(TAG, "A card not opened: ${e.javaClass.simpleName}"); null }
    }

    /** It is in [cardOf] at once, whatever the disk does. */
    internal fun keepCard(key: String, card: Card) { cards.hold(key, card); settleCards() }

    private fun settleCards() {
        scope.launch(Dispatchers.IO) {
            if (cardsKept() || !cardsAgain.tryLock()) return@launch
            try { do delay(CARDS_AGAIN_MS) while (!cardsKept()) } finally { cardsAgain.unlock() }
        }
    }
    private fun cardsKept(): Boolean = cards.settle(::hasCard).also { _cardsFailed.value = !it }

    private suspend fun forgetCards(kind: String, ids: Collection<String>) { if (ids.isNotEmpty()) withContext(Dispatchers.IO) { ids.forEach { cards.forget(kind + it) } } }

    /** Now it is known who there is. [ids] is null if there is no file that says so: it may have been set aside, and nothing about anybody in it is to go for that. */
    private suspend fun openCards(kind: String, ids: () -> Set<String>?) {
        withContext(Dispatchers.IO) { cards.sweep(kind) { ids()?.mapTo(HashSet()) { kind + it } } }
        settleCards()
    }

    /** The largest file they can be sent. */
    internal fun fileMost(id: String): Int = if (isGroup(id)) GROUP_FILE_MOST else NoteBook.FILE_MOST

    /** Also with nobody on the line: then it waits here. Answers with why it was not kept, or null. */
    internal suspend fun sendText(contactId: String, text: String) = send(contactId, Kind.TEXT, text.toByteArray())

    internal suspend fun sendPhoto(contactId: String, jpeg: ByteArray) = send(contactId, Kind.PHOTO, jpeg)

    internal suspend fun sendFile(contactId: String, name: String, bytes: ByteArray) = send(contactId, Kind.FILE, bytes, name)

    /** Not given up when the screen that asked for it goes away. */
    private suspend fun send(contactId: String, kind: Kind, bytes: ByteArray, name: String = ""): SendProblem? {
        val at = System.currentTimeMillis()
        return scope.async { load(contactId); keepFor(contactId, kind, bytes, 0, at, name) }.await()
    }

    private suspend fun keepFor(id: String, kind: Kind, file: ByteArray, lengthMs: Long, at: Long, name: String = ""): SendProblem? = when {
        isGroup(id) -> groups.send(id, kind, file, lengthMs, at, name)
        engine.sendFile(id, kind, file, lengthMs, at, name) -> null
        else -> SendProblem.NOT_SAVED
    }

    /** In a group from where [dev.quantumfox.walkie.core.burning] says. */
    fun burnNote(noteId: String) {
        if (notePlayer.playing.value?.noteId == noteId) notePlayer.stop()
        if (notes.inGroup(noteId)) voices.burned(noteId)
        scope.launch { (if (notes.inGroup(noteId)) groupLines else engine).burnNote(noteId) }
    }

    // ---- the vault ----

    /** Made when it is first wanted. Not for the main thread: see [inVault]. */
    private val vault by lazy { Vault(vaultStore, System::currentTimeMillis) }
    private val vaultStore by lazy { EncryptedVaultStore(context) }

    /** Null if it cannot be opened just now. Seen through even if the screen that asked goes away. */
    private suspend fun <T> inVault(what: (Vault) -> T): T? = scope.async(Dispatchers.IO) {
        runCatching { vault.open(); what(vault) }.onFailure { Log.e(TAG, "The vault: ${it.javaClass.simpleName}") }.getOrNull()
    }.await()

    /** What is in it, newest first, or null if it cannot be opened just now. */
    internal suspend fun openVault(): StateFlow<List<Kept>?>? = inVault { vault ->
        // What was cut off by the end of the app is told now, and first, as it still needs the rights to those files.
        errand { it }
        // Rights to files of the phone, left by a crash.
        val left = context.contentResolver.persistedUriPermissions.map { it.uri }
        synchronized(held) { left.filter { it !in held } }.forEach(::release)
        // Whatever another app was shown the last time is not to be had any more.
        Lending.end()
        // Spoken when it could not be saved.
        synchronized(unspoken) { unspoken.removeAll { it(vault) == Vault.Saved.SAVED } }
        vault.kept
    }
    private val unspoken = ArrayList<(Vault) -> Vault.Saved>()

    /** Asked before the microphone opens: ten minutes are not to be spoken for nothing. Only once the vault has been opened. */
    internal fun roomInVault() = vault.hasRoom()

    /** What became of something that was to be saved. SHUT: the vault could not be opened. NOT_KEPT: the copy could not be read again. GONE: it burned meanwhile, or cannot be read. COMING: not all of it is here yet. */
    internal enum class Keeping { SAVED, ALREADY, FULL, SHUT, NOT_KEPT, GONE, EMPTY, STOPPED, CUT_OFF, TOO_MANY, COMING }
    private fun Vault.Saved?.said() = when (this) {
        Vault.Saved.SAVED -> Keeping.SAVED
        Vault.Saved.ALREADY -> Keeping.ALREADY
        Vault.Saved.FULL -> Keeping.FULL
        Vault.Saved.NOT_KEPT -> Keeping.NOT_KEPT
        Vault.Saved.UNREADABLE -> Keeping.GONE
        Vault.Saved.EMPTY -> Keeping.EMPTY
        Vault.Saved.STOPPED -> Keeping.STOPPED
        null -> Keeping.SHUT
    }

    /** A copy of a message, for as long as this phone's owner wants. Nobody else is told. */
    internal suspend fun keep(noteId: String): Keeping =
        // What kind it was and what came of it, and nothing about whose it is or what is in it.
        copied(noteId).also { Log.i(TAG, "To the vault: ${notes.of(noteId)?.kind}, $it") }

    /** Each of them, one after the other. Seen through even if the screen that asked goes away. */
    internal suspend fun keep(noteIds: Collection<String>): Map<String, Keeping> = scope.async { noteIds.associateWith { keep(it) } }.await()

    private suspend fun copied(noteId: String): Keeping {
        val note = notes.of(noteId)?.takeIf { !it.burned } ?: return Keeping.GONE
        if (!note.whole) return Keeping.COMING
        if (!note.keepable) return Keeping.GONE
        val name = groups.group(note.contactId)?.label(note) ?: engine.contacts.value.firstOrNull { it.contact.id == note.contactId }?.contact?.name.orEmpty()
        val packets = withContext(Dispatchers.IO) { notes.audio(noteId) }
        // Not a part of it: that would count as saved.
        if (packets.size < note.count) return Keeping.GONE
        if (note.file) {
            val bytes = whole(packets)
            return scope.async {
                val how = inVault { it.bring(note.name, mimeOf(note.name), bytes.size.toLong(), bytes::inputStream, name, note.id, note.mine, note.at) }.said()
                // It is safe with its owner now, which is what the red number was waiting for, also if they have left that screen meanwhile.
                if (!note.mine && (how == Keeping.SAVED || how == Keeping.ALREADY)) seen(noteId)
                how
            }.await()
        }
        return inVault { vault ->
            val voice = VoiceDecoder()
            vault.keep(
                note, name, packets,
                text = if (note.text) String(whole(packets)) else "",
                wave = if (note.kind == Kind.VOICE) written(barsOf(packets.map { voice.decode(it)?.let(::loudness) ?: 0f }, Wave.BARS)) else "",
            )
        }.said()
    }

    /** Words that could not be saved, with the note they belong to, for the next time the vault is on the screen. In memory only. */
    internal class Unsaved(val id: String?, val text: String, val why: Keeping)
    internal val unsaved = MutableStateFlow(emptyList<Unsaved>())

    /** [id]: instead of what that note said. */
    internal fun writeNote(id: String?, text: String) {
        scope.launch {
            val how = inVault { it.write(id, text) }.said()
            if (how != Keeping.SAVED) unsaved.update { it + Unsaved(id, text, how) }
        }
    }

    internal fun deleteKept(id: String) {
        if (notePlayer.playing.value?.noteId == id) notePlayer.stop()
        scope.launch { inVault { it.delete(id) } }
    }

    /** The photo, the video or the file itself. Slow. */
    internal fun keptFile(id: String): ByteArray =
        if (vault.of(id)?.note?.file == true) vault.openFile(id).use { it.bytes() } else whole(vault.body(id))

    // ---- files, from the phone into the vault and out again ----

    /** Which one is being copied, in or [out], and how much of the work is done, from 0 to 1, or null if nobody knows how large it is. */
    internal class Bringing(val name: String, val part: Float?, val out: Boolean = false)
    private val _bringing = MutableStateFlow<Bringing?>(null)
    internal val bringing: StateFlow<Bringing?> = _bringing.asStateFlow()
    /** What came of the last files, until somebody has read it: see [read]. */
    internal val brought = MutableStateFlow<Errands?>(null)
    /** How many times somebody has asked for files to be copied, and it is not done. */
    internal val copies = MutableStateFlow(0)
    private val oneAtATime = Mutex()
    @Volatile private var enough = false
    /** What is being read from just now, so that a source that hangs can be shut. */
    @Volatile private var source: Closeable? = null
    private val book = Any()
    private var errands: Errands? = null

    /** Written down at once. Waits for the disk. */
    private fun errand(change: (Errands) -> Errands) = synchronized(book) {
        val now = change(errands ?: before())
        if (now != errands) vaultStore.saveErrands(if (now.none) null else now.toJson().toString())
        errands = now
        brought.value = now.takeIf { it.toTell }
    }

    /** What the app was at when it ended, the last time. Of what was going out no half is left lying about. */
    private fun before(): Errands {
        val was = runCatching { vaultStore.errands()?.let { Errands.fromJson(JSONObject(it)) } }
            .onFailure { Log.e(TAG, "The vault: ${it.javaClass.simpleName}") }.getOrNull() ?: return Errands()
        val (gone, left) = was.out.partition { (_, to) ->
            // What it was to be written over, if there was anything, is still as it was.
            if (to.startsWith(NOT_BEGUN)) Uri.parse(to.removePrefix(NOT_BEGUN)).let { if (isEmpty(it)) remove(it); true } else remove(Uri.parse(to))
        }
        if (gone.isNotEmpty()) takenOut.value = TakenOut.FAILED
        return was.cutOff(Keeping.CUT_OFF.name).copy(out = emptyList(), left = was.left + left.map { it.first })
    }

    /** Somebody has read what came of the files. */
    internal fun read(what: Errands) { scope.launch(Dispatchers.IO) { errand { it.after(what) } } }

    /** Goes on when the screen that asked is gone, and the app with it. [first] does not wait for others. */
    private fun copying(first: () -> Unit, then: () -> Unit) {
        copies.update { it + 1 }
        CopyService.start(context)
        scope.launch(Dispatchers.IO) {
            try {
                first()
                oneAtATime.withLock {
                    enough = false
                    try { then() } finally { _bringing.value = null }
                }
            } finally {
                copies.update { it - 1 }
            }
        }
    }

    /** What was chosen, for as long as it is needed. Without this the right to it ends with the screen that asked, and that closes as soon as somebody leaves it. */
    private val held = HashMap<Uri, Int>()
    private fun hold(file: Uri, how: Int) {
        synchronized(held) { held[file] = (held[file] ?: 0) + 1 }
        runCatching { context.contentResolver.takePersistableUriPermission(file, how) }
    }
    private fun giveBack(file: Uri) {
        synchronized(held) { val n = (held[file] ?: 1) - 1; if (n > 0) { held[file] = n; return }; held.remove(file) }
        release(file)
    }
    private fun release(file: Uri) {
        for (how in intArrayOf(Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) runCatching { context.contentResolver.releasePersistableUriPermission(file, how) }
    }

    /**
     * Copies files of the phone into the vault. The originals are only read, never changed or
     * deleted. The right to read them, which came with the choice, is given back afterwards.
     */
    internal fun bringIn(files: List<Uri>) {
        if (files.isEmpty()) return
        // Android lets an app hold on to so many, and takes the first ones away again without a word.
        val room = (if (Build.VERSION.SDK_INT >= 30) 500 else 100) - synchronized(held) { held.size }
        val some = files.take(room.coerceAtLeast(0))
        for (file in some) hold(file, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        var about = emptyList<Triple<Uri, String, Long?>>()
        copying({
            about = some.map { file -> aboutFile(file).let { Triple(file, it.first, it.second) } }
            val tooMany = files.drop(some.size).map { aboutFile(it).first to Keeping.TOO_MANY.name }
            errand { it.copy(ahead = it.ahead + about.map { one -> one.second }, not = it.not + tooMany) }
        }) {
            for ((file, name, size) in about) {
                val how = if (enough) Keeping.STOPPED else bringOne(file, name, size)
                errand {
                    val now = it.copy(ahead = it.ahead - name)
                    when {
                        how != Keeping.SAVED -> now.copy(not = now.not + (name to how.name))
                        size == null -> now.copy(unsure = now.unsure + name)
                        else -> now.copy(saved = now.saved + name)
                    }
                }
                giveBack(file)
            }
        }
    }

    private fun bringOne(file: Uri, name: String, size: Long?): Keeping {
        _bringing.value = Bringing(name, size?.let { 0f })
        var shown = 0f
        val how = runCatching {
            vault.open()
            vault.bring(name, mimeOf(name, file), size, { (context.contentResolver.openInputStream(file) ?: throw FileNotFoundException()).also { source = it } }) { done ->
                val part = size?.let { (done / 2f / it).coerceAtMost(1f) }
                // Not for each piece: the screen is drawn anew for it.
                if (part != null && part - shown >= .01f) { shown = part; _bringing.value = Bringing(name, part) }
                !enough
            }
        }.onFailure { Log.e(TAG, "The vault: ${it.javaClass.simpleName}") }.getOrNull().said()
        source = null
        return if (how == Keeping.GONE && enough) Keeping.STOPPED else how
    }

    /** The one being copied and those that were chosen with it. What is in the vault already stays. */
    internal fun stopBringing() {
        enough = true
        scope.launch(Dispatchers.IO) { runCatching { source?.close() } }
    }

    /** Its name, and how large it is if anybody knows. */
    private fun aboutFile(file: Uri): Pair<String, Long?> {
        val files = context.contentResolver
        val said = runCatching {
            files.query(file, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) null else it.getLong(1)) else null
            }
        }.getOrNull()
        val size = said?.second?.takeIf { it > 0 } ?: runCatching { files.openAssetFileDescriptor(file, "r")?.use { it.length } }.getOrNull()?.takeIf { it > 0 }
        return fileName(said?.first ?: file.lastPathSegment.orEmpty()) to size
    }

    /** What the phone says it is, or else what its name says. */
    private fun mimeOf(name: String, file: Uri): String =
        runCatching { context.contentResolver.getType(file) }.getOrNull()?.takeIf { it.isNotBlank() && it != ANY } ?: mimeOf(name)
    private fun mimeOf(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: ANY

    /** For one other app to read, until the vault is opened again. Nothing of it is written anywhere unsealed. */
    internal fun lend(kept: Kept): Uri = Lending.of(context, kept) { vault.openFile(kept.id) }.also {
        if (kept.mime.startsWith("video/")) { Lending.touch(); keepPlaying() }
    }

    /** Not while it is on: then it is awake anyway. */
    internal fun keepPlaying() { if (!on.value && Lending.inUse()) LendService.start(context) }

    internal enum class TakenOut { SAVED, STOPPED, FAILED }
    /** What became of the copy that was asked for, until the vault has shown it. A part that could not be removed is told with [brought]. */
    internal val takenOut = MutableStateFlow<TakenOut?>(null)

    /** An unsealed copy, where Android was told to put it. */
    internal fun takeOut(id: String, to: Uri) {
        hold(to, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        var mark = "" to to.toString()
        copying({
            mark = aboutFile(to).first to NOT_BEGUN + to
            errand { it.copy(out = it.out + mark) }
        }) {
            var begun = false
            val how = runCatching {
                vault.open()
                val kept = vault.of(id)!!
                _bringing.value = Bringing(kept.note.name, 0f, out = true)
                var shown = 0f
                vault.openFile(id).use { file ->
                    // Opening it empties it, so from here on it is not left alone.
                    val begins = mark.first to to.toString()
                    errand { it.copy(out = it.out - mark + begins) }
                    mark = begins
                    context.contentResolver.openOutputStream(to, "wt")!!.use { out ->
                        begun = true
                        check(file.copyTo(out) { done ->
                            val part = done.toFloat() / file.size
                            if (part - shown >= .01f) { shown = part; _bringing.value = Bringing(kept.note.name, part, out = true) }
                            !enough
                        })
                    }
                }
            }.onFailure { Log.e(TAG, "Out of the vault: ${it.javaClass.simpleName}") }.fold({ TakenOut.SAVED }) { if (enough) TakenOut.STOPPED else TakenOut.FAILED }
            // Half of it is no use, nor is the empty one Android has just made. One with something else in it, which was to be written over, was not touched yet.
            val clean = how == TakenOut.SAVED || !begun && aboutFile(to).second != null || remove(to)
            errand { it.copy(out = it.out - mark, left = if (clean) it.left else it.left + mark.first) }
            giveBack(to)
            if (clean) takenOut.value = how
        }
    }

    /** False also if nobody can say. */
    private fun isEmpty(file: Uri) = runCatching { context.contentResolver.openAssetFileDescriptor(file, "r")?.use { it.length } }.getOrNull() == 0L
    private fun remove(file: Uri) = runCatching { DocumentsContract.deleteDocument(context.contentResolver, file) }.getOrDefault(false)

    /** From the start, or stop it if it is the one playing. */
    internal fun playKept(kept: Kept): PlayProblem? {
        if (notePlayer.playing.value?.noteId == kept.id) { notePlayer.stop(); return null }
        if (audio.mode != AudioManager.MODE_NORMAL) return PlayProblem.IN_A_CALL
        if (_dictating.value != null) return null
        if (_talking.value != null || speaking.value != null) return PlayProblem.SOMEBODY_SPEAKING
        val film = kept.note.video
        notePlayer.play(kept.id, vault::body, { film }, heard = { if (film) runCatching { vault.opened(it) } }, finished = { _, _ -> }, next = { null })
        voices.cut()
        return null
    }

    internal fun stopKept() = notePlayer.stop()

    private val _dictating = MutableStateFlow<Long?>(null)
    /** Since when a note for the vault is being spoken, on the clock that counts since the phone started. Speech that comes in waits until it is over. */
    internal val dictating: StateFlow<Long?> = _dictating.asStateFlow()
    /** How the last one ended, until the vault has shown it. */
    internal val dictated = MutableStateFlow<Pair<Keeping, MicEnd>?>(null)
    internal val inCall get() = audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
    @Volatile private var thrownAway = false

    /** The microphone permission is already granted. It goes nowhere: only into the vault. */
    @Synchronized
    internal fun dictate(): PlayProblem? {
        if (audio.mode != AudioManager.MODE_NORMAL) return PlayProblem.IN_A_CALL
        if (speaking.value != null) return PlayProblem.SOMEBODY_SPEAKING
        // Still closing from the last time.
        if (recorder != null || _talking.value != null || _dictating.value != null) return null
        stopFilms()
        notePlayer.stop()
        thrownAway = false
        _level.value = 0f
        // One from a group holds back from here on, and goes on afterwards.
        _dictating.value = SystemClock.elapsedRealtime()
        val at = System.currentTimeMillis()
        val packets = ArrayList<ByteArray>()
        val loud = ArrayList<Float>()
        val mine = Recording()
        val microphone = VoiceRecorder(
            quality = Quality.HD,
            most = DICTATE_PACKETS,
            onLevel = { _level.value = it; loud += it },
            onPacket = { packets += it },
            onStopped = { end ->
                val keep = !thrownAway && packets.size >= DICTATE_LEAST
                dictationClosed(mine)
                scope.launch {
                    val save = { vault: Vault -> vault.speak(packets, Quality.HD, at, written(barsOf(loud, Wave.BARS))) }
                    val how = if (keep) inVault(save).said() else Keeping.GONE
                    // Tried again when the vault is next opened.
                    if (keep && how != Keeping.SAVED) synchronized(unspoken) { unspoken += save }
                    dictated.value = how to end
                }
            },
        )
        mine.stop = microphone::stop
        recorder = mine
        quietOthers(true)
        microphone.start()
        return null
    }

    @Synchronized
    private fun dictationClosed(which: Recording) {
        if (recorder === which) recorder = null
        quietOthers(false)
        _level.value = 0f
        _dictating.value = null
        player.wake()
    }

    /** [keep]: into the vault with it, or else nothing of it stays. */
    @Synchronized
    internal fun stopDictating(keep: Boolean = true) {
        if (_dictating.value == null) return
        // Once said, leaving the vault does not take it back.
        if (!keep) thrownAway = true
        recorder?.stop?.invoke()
    }

    // ---- on and off ----

    fun turnOn() {
        prefs.edit().putBoolean(ON, true).apply()
        _on.value = true
        WalkieService.start(context)
    }

    fun turnOff() {
        prefs.edit().putBoolean(ON, false).apply()
        _on.value = false
        stopTalking()
        ringOut.value?.let { stopRinging(it.contactId) }
        silenceRing()
        // Off is quiet at once. What was still waiting to be heard is marked as new.
        stopFilms()
        scope.launch { hush(null) }
        WalkieService.stop(context)
        keepPlaying()
        scope.launch { sync() }
    }

    /** Called by the service once it is standing. */
    internal fun serviceReady() { scope.launch { sync() } }

    /** Bring what is running in line with what was asked for, one change at a time. */
    private suspend fun sync() = switching.withLock {
        if (_on.value) {
            player.start()
            tor.start()
            // If the phone's keystore is failing this waits for it, and turning off must not.
            merge(flow { engine.load(); emit(Unit) }, _on.filter { !it }.map {}).first()
            if (_on.value) engine.start()
            // After them, and not before they are open; see [GroupDesk.start].
            if (_on.value) groups.start()
        } else {
            engine.stop()
            groups.stop()
            // Again, now that nothing more can come: it must not be played when next turned on.
            stopFilms()
            hush(null)
            tor.stop()
            player.stop()
        }
    }

    // ---- talking ----

    /** OVER: of a group, which has ended, or this phone's owner is out of it. There nobody has to be on the line. */
    enum class TalkProblem { NOT_CONNECTED, IN_A_CALL, OVER }
    private fun nobodyThere(id: String) = if (isGroup(id)) TalkProblem.OVER else TalkProblem.NOT_CONNECTED

    /**
     * Open the microphone to one person or group. The microphone permission is already granted. With a
     * [camera] it is a video instead, which goes to them as it is filmed or once the button is let go.
     */
    @Synchronized
    internal fun startTalking(contactId: String, camera: VideoCamera? = null): TalkProblem? {
        if (recorder != null) return null
        // At the press: neither the microphone nor the camera waits for the end of theirs.
        stopFilms()
        if (_talking.value != null) {
            // Let go a moment ago, and the microphone is still closing. Pressed again this
            // quickly, it opens again as soon as it has.
            again = { startTalking(contactId, camera) }
            return null
        }
        if (audio.mode != AudioManager.MODE_NORMAL) return TalkProblem.IN_A_CALL
        if (camera != null) return startVideo(contactId, camera)
        val talk = linesOf(contactId).talk(contactId) ?: return nobodyThere(contactId)
        // Speaking is what the ringing was for, whoever did it.
        ringOver(contactId, seen = true)
        stopRinging(contactId)
        talkingSince = SystemClock.elapsedRealtime()
        talkingMost = VoiceRecorder.MOST_MS
        _level.value = 0f
        _talking.value = contactId
        val mine = Recording()
        val microphone = VoiceRecorder(
            quality = talk.quality,
            onLevel = { _level.value = it },
            onPacket = talk::packet,
            onStopped = { talk.end(); micClosed(mine, it) },
        )
        mine.stop = microphone::stop
        recorder = mine
        quietOthers(true)
        microphone.start()
        return null
    }

    private fun startVideo(contactId: String, camera: VideoCamera): TalkProblem? {
        if (!linesOf(contactId).connected(contactId)) return nobodyThere(contactId)
        ringOver(contactId, seen = true)
        stopRinging(contactId)
        val mine = Recording().also { it.stop = camera::stop }
        recorder = mine
        quietOthers(true)
        val at = System.currentTimeMillis()
        var film: WalkieEngine.Film? = null
        camera.record(
            // Not before: the camera may still be getting ready.
            onStarted = {
                talkingSince = SystemClock.elapsedRealtime()
                talkingMost = VideoCamera.MOST_MS
                _level.value = 0f
                _talking.value = contactId
            },
            onLevel = { _level.value = it },
            onPiece = { piece -> (film ?: linesOf(contactId).film(contactId, at).also { film = it })?.add(piece) },
            onDone = { file, lengthMs, end ->
                val live = film
                if (live != null) {
                    // It must not push out why the recording ended.
                    if (!live.end(lengthMs)) scope.launch { _cutOff.emit(MicEnd.NOT_SAVED) }
                } else if (file != null) {
                    Log.i(TAG, "Video: ${file.size} bytes, $lengthMs ms")
                    scope.launch { if (keepFor(contactId, Kind.VIDEO, file, lengthMs, at) == SendProblem.NOT_SAVED) _cutOff.tryEmit(MicEnd.NOT_SAVED) }
                }
                micClosed(mine, end)
            },
        )
        return null
    }

    /** One photo, to them at once. [done] always comes if this gives null. [camera] was opened for photos. Not a word is said, so a call or somebody speaking is no hindrance. */
    internal fun takePhoto(contactId: String, camera: VideoCamera, screenTurn: Int, done: (Boolean) -> Unit): TalkProblem? {
        if (!linesOf(contactId).connected(contactId)) return nobodyThere(contactId)
        ringOver(contactId, seen = true)
        stopRinging(contactId)
        val at = System.currentTimeMillis()
        camera.shoot(screenTurn) { file ->
            done(file != null)
            if (file == null) _cutOff.tryEmit(MicEnd.NO_PHOTO)
            else {
                Log.i(TAG, "Photo: ${file.size} bytes")
                scope.launch { if (keepFor(contactId, Kind.PHOTO, file, 0, at) == SendProblem.NOT_SAVED) _cutOff.tryEmit(MicEnd.NOT_SAVED) }
            }
        }
        return null
    }

    @Synchronized
    fun stopTalking() {
        again = null
        recorder?.let { it.stop() }
        recorder = null
    }

    @Synchronized
    private fun micClosed(which: Recording, end: MicEnd) {
        // Pressed again before a camera had even begun, it is already on the next.
        if (recorder === which) recorder = null
        if (recorder == null) quietOthers(false)
        _level.value = 0f
        _talking.value = null
        player.wake()
        if (end != MicEnd.LET_GO) _cutOff.tryEmit(end)
        again?.let { again = null; it() }
    }

    /**
     * Not the exclusive kind, with which a ring that comes meanwhile would make no sound at all.
     * The listener does nothing, but without one Android takes this and the loudspeaker's own
     * request for the same, and the loudspeaker closing would bring the music back.
     */
    private val alone = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
        ).setOnAudioFocusChangeListener { }.build()

    /** Music from another app would go along with the voice. */
    private fun quietOthers(now: Boolean) {
        if (now) audio.requestAudioFocus(alone) else audio.abandonAudioFocusRequest(alone)
    }

    /** Open from the button going down until it comes up. */
    private class Recording { var stop: () -> Unit = {} }
    @Volatile private var recorder: Recording? = null
    private var again: (() -> Unit)? = null

    // ---- listening ----

    /**
     * See [heardAloud]. Silent, for the phone, is also vibrate, or its volume at zero.
     */
    private fun shouldBeHeard(contactId: String): Boolean {
        val contact = engine.contacts.value.firstOrNull { it.contact.id == contactId }?.contact ?: return false
        return aloud(contactId, contact.muted)
    }
    private fun groupAloud(groupId: String): Boolean = groups.group(groupId)?.let { aloud(groupId, it.muted) } == true
    private fun aloud(id: String, muted: Boolean) = heardAloud(
        personMuted = muted, allMuted = quiet.value, theirWindowShowing = open == id, appShowing = visible,
        phoneSilent = audio.ringerMode != AudioManager.RINGER_MODE_NORMAL || volumeIsZero,
    )

    val volumeIsZero: Boolean get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    /** Quiet now, in the middle of a word if need be: from one person or group, or from all. What was not heard waits as a voice note. */
    private fun hush(id: String?) { player.hush(id).forEach(::hushed); voices.hush { id == null || it == id } }
    private fun hushed(noteId: String) { notes.hushed(noteId); engine.notes.unheard(noteId) }

    /** Of a group see [GroupDesk.mute], which says whether it was done. */
    fun setMuted(contactId: String, muted: Boolean) {
        scope.launch {
            if (isGroup(contactId)) { if (groups.mute(contactId, muted) == null && muted) hush(contactId); return@launch }
            engine.setMuted(contactId, muted)
            if (muted) { films.stop(contactId); hush(contactId) }
        }
    }

    // ---- being rung ----

    internal val ringer = Ringer(context)
    private val limit = RingLimit()
    private var ringEnds: Job? = null
    /** When a ring that made no sound was last counted as missed, by contact. */
    private val missedAt = HashMap<String, Long>()
    private val _ringIn = MutableStateFlow<String?>(null)
    /** Who is ringing this phone. */
    val ringIn: StateFlow<String?> = _ringIn.asStateFlow()

    /** Whose talk window or conversation is on the screen. */
    @Volatile private var open: String? = null
    /** And that it is the talk window, which has the ring in large. */
    @Volatile private var openWide = false

    /** Coming to somebody's channel is the answer to their ring. [wide]: to the talk window, not the conversation. */
    fun channelOpen(contactId: String, wide: Boolean = true) {
        open = contactId
        openWide = wide
        if (!wide) stopFilms() else live.value?.contactId?.let { if (it != contactId) stopFilms(it) }
        ringOver(contactId, seen = true)
        ringer.clear(contactId)
        scope.launch { engine.clearMissed(contactId) }
    }

    fun channelLeft(contactId: String) {
        if (open == contactId) open = null
        stopFilms(contactId)
        // Not when it is back at once, as when the screen is made anew.
        if (quiet.value) scope.launch { delay(700); if (open != contactId && quiet.value) hush(contactId) }
    }

    /**
     * They are always told that it arrived, and never whether it made a sound: that would
     * give away that they ring too often, or that this phone is in a call.
     */
    @Synchronized
    private fun ringArrived(contactId: String) {
        if (_ringIn.value == contactId) return
        val name = engine.contacts.value.firstOrNull { it.contact.id == contactId }?.contact?.name ?: return
        engine.answerRing(contactId, seen = false)
        val aloud = _ringIn.value == null && audio.mode == AudioManager.MODE_NORMAL &&
            limit.allow(contactId, SystemClock.elapsedRealtime())
        if (!aloud) {
            // Nobody rings that often with the button there is, and each one counted is written down.
            val now = SystemClock.elapsedRealtime()
            if (now - (missedAt[contactId] ?: Long.MIN_VALUE / 2) < MISSED_APART_MS) return
            missedAt[contactId] = now
            return missedRing(contactId)
        }
        _ringIn.value = contactId
        ringer.ring(contactId, name)
        ringEnds = scope.launch { delay(RING_MS); ringOver(contactId, seen = false) }
    }

    @Synchronized
    private fun ringOver(contactId: String, seen: Boolean) {
        if (_ringIn.value != contactId) return
        _ringIn.value = null
        ringEnds?.cancel()
        if (seen) {
            ringer.clear(contactId)
            engine.answerRing(contactId, seen = true)
        } else {
            missedRing(contactId)
        }
    }

    private fun missedRing(contactId: String) {
        // It was on the screen, in front of them.
        if (open == contactId && openWide) return ringer.clear(contactId)
        val name = engine.contacts.value.firstOrNull { it.contact.id == contactId }?.contact?.name ?: return ringer.clear(contactId)
        ringer.missed(contactId, name)
        scope.launch { engine.noteMissed(contactId) }
    }

    fun silenceRing() { ringIn.value?.let { ringOver(it, seen = false) } }

    @Synchronized
    private fun forgetRings(contactId: String) {
        if (_ringIn.value == contactId) { _ringIn.value = null; ringEnds?.cancel() }
        missedAt -= contactId
        ringer.clear(contactId)
    }

    // ---- ringing them ----

    enum class RingState { CALLING, RINGING, SEEN, NO_ANSWER, NO_REPLY }
    class RingOut(val contactId: String, val state: RingState) {
        val going get() = state == RingState.CALLING || state == RingState.RINGING
    }
    enum class RingProblem { NOT_CONNECTED, TOO_SOON }

    private val _ringOut = MutableStateFlow<RingOut?>(null)
    /** Whom this phone is ringing, and for a moment afterwards how it went. */
    val ringOut: StateFlow<RingOut?> = _ringOut.asStateFlow()
    private var ringing: Job? = null
    private val rangAt = HashMap<String, Long>()

    @Synchronized
    fun ring(contactId: String): RingProblem? {
        val now = SystemClock.elapsedRealtime()
        rangAt[contactId]?.let { if (now - it < RING_AGAIN_MS) return RingProblem.TOO_SOON }
        _ringOut.value?.let { stopRinging(it.contactId) }
        if (!engine.ring(contactId, true)) return RingProblem.NOT_CONNECTED
        rangAt[contactId] = now
        _ringOut.value = RingOut(contactId, RingState.CALLING)
        ringing = scope.launch {
            val arrived = withTimeoutOrNull(NO_REPLY_MS) { ringOut.first { it?.state != RingState.CALLING } } != null
            if (arrived) delay(RING_MS)
            ringEnded(contactId, if (arrived) RingState.NO_ANSWER else RingState.NO_REPLY)
        }
        return null
    }

    @Synchronized
    fun stopRinging(contactId: String) {
        if (_ringOut.value?.contactId != contactId) return
        if (_ringOut.value?.going == true) engine.ring(contactId, false)
        ringing?.cancel()
        _ringOut.value = null
    }

    @Synchronized
    private fun ringAnswered(contactId: String, seen: Boolean) {
        if (_ringOut.value?.takeIf { it.going }?.contactId != contactId) return
        if (seen) ringEnded(contactId, RingState.SEEN) else _ringOut.value = RingOut(contactId, RingState.RINGING)
    }

    /** How it went stays on the button long enough to be read. */
    @Synchronized
    private fun ringEnded(contactId: String, how: RingState) {
        if (_ringOut.value?.takeIf { it.going }?.contactId != contactId) return
        if (how != RingState.SEEN) engine.ring(contactId, false)
        val said = RingOut(contactId, how)
        _ringOut.value = said
        ringing?.cancel()
        ringing = scope.launch { delay(6_000); _ringOut.compareAndSet(said, null) }
    }

    fun noticeRead() = setNotice(null)

    /** It is a name like any other, so it is kept sealed like the others. */
    private val noticeFile by lazy { SealedFiles(File(context.noBackupFilesDir, "walkie/notice").apply { mkdirs() }, "walkie-notice") }

    private fun setNotice(name: String?) {
        _notice.value = name
        scope.launch { keepNotice() }
    }

    /** With a lock of its own: a slow keystore must not keep the talk button waiting. */
    private fun keepNotice() = synchronized(noticeLock) {
        val name = _notice.value
        val kept = if (name != null) noticeFile.write(NOTICE, name.toByteArray())
        else { File(context.noBackupFilesDir, "walkie/notice/$NOTICE").delete(); true }
        // Where earlier versions had it, in plain text. Not before it is safe in its new place.
        if (kept && prefs.contains(NOTICE)) prefs.edit().remove(NOTICE).apply()
    }
    private val noticeLock = Any()

    private fun recallNotice() {
        val name = if (File(context.noBackupFilesDir, "walkie/notice/$NOTICE").exists()) {
            runCatching { String(noticeFile.read(NOTICE)) }.getOrNull()
        } else {
            prefs.getString(NOTICE, null)
        }
        if (name != null) _notice.compareAndSet(null, name)
        if (prefs.contains(NOTICE)) keepNotice()
    }

    /**
     * Whether the connection has any use for the processor just now. Somebody who is only
     * being called counts as well: the pauses between calls do not run while it sleeps.
     */
    internal val needed: Flow<Boolean> by lazy {
        combine(tor.state, engine.anybody, groupLines.anybody) { tor, contacts, hosts -> tor !is TorState.NoNetwork && (contacts || hosts) }.distinctUntilChanged()
    }

    private val lookups = Lookups(SystemClock::elapsedRealtime, { groupBook.records.value.calls(it) }, tor::forgetLookups)

    private inner class TorNet : OnionNet {
        override val online: StateFlow<Int?> = tor.state
            .map { (it as? TorState.Online)?.run }
            .stateIn(scope, SharingStarted.Eagerly, null)

        override val moves: StateFlow<Int> get() = tor.moves

        override suspend fun publish(key: String?, localPort: Int): OnionNet.Published =
            tor.publish(key, ONION_PORT, localPort).let { OnionNet.Published(it.address, it.privateKey) }

        override suspend fun unpublish(address: String) = tor.unpublish(address)

        override fun dial(address: String, isolation: String, where: OnionNet.Where, opened: (Socket) -> Unit): Socket {
            var answered = false
            lookups.begin(address, where)
            try {
                return tor.dial(address, ONION_PORT, isolation, opened = opened).also { answered = true }
            } finally {
                lookups.ended(address, answered)
            }
        }

        override fun lineTo(address: String) = lookups.lineTo(address)
    }

    companion object {
        private const val TAG = "QFWalkie"
        private const val ON = "on"
        private const val NOTICE = "ended-by-other"
        private const val QUIET = "quiet"
        /** The longest that a phone rings. */
        internal const val RING_MS = 20_000L
        /** From one ring to the next, to the same person. The other phone has its own limit: [RingLimit]. */
        private const val RING_AGAIN_MS = 60_000L
        /** Whoever could not be heard ringing may ring again a minute after they did, and is counted as missed 20 seconds after that. */
        private const val MISSED_APART_MS = 30_000L
        /** Before where a copy out of the vault goes, for as long as nothing there has been touched. */
        private const val NOT_BEGUN = "?"
        /** A version that cannot ring says nothing at all. */
        private const val NO_REPLY_MS = 15_000L
        /** A sound for a message that came longer ago than this says nothing any more. See [Moment]. */
        private const val LATE_MS = 60_000L
        /** Until what could not be written down about somebody is tried again. */
        private const val CARDS_AGAIN_MS = 60_000L
        private const val ONION_PORT = 7070
        /** After a start it can take this long to reach somebody who is there. */
        private const val HOST_AWAY_MS = 30_000L
        /** Ten minutes. */
        internal const val DICTATE_PACKETS = 10_000
        /** Shorter than this it was a slip of the finger. */
        private const val DICTATE_LEAST = 8
        /** Of a file nobody knows more about. */
        private const val ANY = "application/octet-stream"

        @Volatile private var instance: Walkie? = null

        fun get(context: Context): Walkie = instance ?: synchronized(this) {
            instance ?: Walkie(context.applicationContext).also { it.begin(); instance = it }
        }

        /** Whether it is on, without waking any of it up. */
        internal fun isOn(context: Context) =
            context.getSharedPreferences("walkie", Context.MODE_PRIVATE).getBoolean(ON, false)
    }
}
