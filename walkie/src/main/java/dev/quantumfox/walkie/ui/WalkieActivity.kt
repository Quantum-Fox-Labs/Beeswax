package dev.quantumfox.walkie.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.quantumfox.tor.TorState
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.Walkie
import dev.quantumfox.walkie.audio.MicEnd
import dev.quantumfox.walkie.core.Invite
import dev.quantumfox.walkie.core.Kind
import dev.quantumfox.walkie.core.NotSavedException
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.NoteBook
import dev.quantumfox.walkie.core.PhotoPile
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.Role
import dev.quantumfox.walkie.core.SendProblem
import dev.quantumfox.walkie.core.Shown
import dev.quantumfox.walkie.core.WalkieEngine.JoinProblem
import dev.quantumfox.walkie.core.fileName
import dev.quantumfox.walkie.core.joined
import dev.quantumfox.walkie.databinding.WkMainBinding
import dev.quantumfox.walkie.video.VideoCamera
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.hypot

/**
 * The main screen: three of the four tabs along the bottom, and over one of them the talk window of
 * whoever has been opened, or small, over a list, their [CardPage]. What the tabs show is in [HomePage], [ContactsPage] and
 * [MessagesPage]; here is what they share, and moving between them.
 */
class WalkieActivity : WalkieScreen() {

    private lateinit var views: WkMainBinding
    private lateinit var home: HomePage
    private lateinit var people: ContactsPage
    private lateinit var messages: MessagesPage
    private lateinit var tabs: Tabs
    private val film = Film(this)
    private val photo by lazy { Photo(this, read = { walkie.fileOf(it) }, close = { walkie.closePhoto() }, seen = { walkie.seen(it) }, keep = ::keep) }
    internal val texts by lazy { textsOf(lifecycleScope, walkie::fileOf) }
    internal val stills by lazy { stillsOf(lifecycleScope, walkie::fileOf) }
    internal val waves by lazy { wavesOf(walkie, lifecycleScope) }
    internal val asks = GroupAsks(this)

    private val scan = registerForActivityResult(ScanContract()) { result -> picking = false; result.contents?.let(::consider) }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> notificationsAnswered(granted) }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> microphoneAnswered(granted) }
    private val camera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) page?.videoAllowed() else toast(R.string.wk_need_camera)
    }
    private val toSend = registerForActivityResult(PickVisualMedia()) { uri -> picking = false; uri?.let(::picturePicked) }
    private val fileToSend = registerForActivityResult(ChooseFile) { uri -> picking = false; uri?.let(::filePicked) }
    private val saveTo = registerForActivityResult(ChoosePlace) { uri -> picking = false; saveInto(uri) }
    private val gallery = registerForActivityResult(PickVisualMedia()) { uri -> picking = false; uri?.let(::fitPicture) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = WkMainBinding.inflate(layoutInflater)
        setContentView(views.root)
        // Typing needs the room more than the tabs do.
        views.wkRoot.padForSystemBars { typing -> views.wkTabs.root.isVisible = !typing; chat?.typing(typing) }
        home = HomePage(this, views.wkHome)
        people = ContactsPage(this, views.wkContacts, savedInstanceState?.getBoolean(GROUPS_LISTED) ?: false)
        messages = MessagesPage(this, views.wkMessages, Shown.of(savedInstanceState?.getString(SHOWN)))
        tabs = Tabs(views.wkTabs, ::tapped)
        slide()
        onBackPressedDispatcher.addCallback(this, back)
        go(Tab.entries[savedInstanceState?.getInt(TAB) ?: 0])
        saving = savedInstanceState?.getString(SAVING)
        pictureFor = savedInstanceState?.getString(PICTURE_FOR)
        savedInstanceState?.getString(CHAT)?.let { chat = ChatPage(this, it, views.wkChat); go(tab) }
        groupFrom = Tab.entries[savedInstanceState?.getInt(GROUP_FROM, Tab.MESSAGES.ordinal) ?: Tab.MESSAGES.ordinal]
        savedInstanceState?.getString(GROUP)?.let { group = GroupPage(this, it, views.wkGroup, savedInstanceState.getInt(GROUP_LINK).takeIf { n -> n > 0 }, savedInstanceState.getStringArrayList(GROUP_ASKING)?.toSet()); go(tab) }
        savedInstanceState?.getString(WINDOW)?.let { put(it, Tab.entries[savedInstanceState.getInt(WINDOW_TAB)], PhotoPile(savedInstanceState.getStringArrayList(PHOTOS).orEmpty(), savedInstanceState.getInt(PHOTOS_GONE), System::currentTimeMillis)) }
        views.wkCard.setOnClickListener { closeCard() }
        savedInstanceState?.getString(CARD)?.let(::openCard)
        watch()
        // Not after a rotation: the question has been asked already.
        if (savedInstanceState?.getBoolean(UNREAD) != false) openedWith(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(TAB, tab.ordinal)
        outState.putString(WINDOW, page?.id)
        outState.putStringArrayList(PHOTOS, page?.pile?.ids?.let { ArrayList(it) })
        outState.putInt(PHOTOS_GONE, page?.pile?.gone ?: 0)
        outState.putString(CHAT, chat?.id)
        outState.putString(GROUP, group?.id)
        outState.putInt(GROUP_FROM, groupFrom.ordinal)
        outState.putInt(GROUP_LINK, group?.link ?: 0)
        outState.putStringArrayList(GROUP_ASKING, group?.asking?.let { ArrayList(it) })
        outState.putString(CARD, card?.id)
        outState.putString(SHOWN, messages.shown.name)
        outState.putBoolean(GROUPS_LISTED, people.groups)
        outState.putString(SAVING, saving)
        outState.putString(PICTURE_FOR, pictureFor)
        outState.putInt(WINDOW_TAB, pageTab.ordinal)
        outState.putBoolean(UNREAD, unread)
    }

    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); tabs.fit() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (remaking) { setIntent(intent); unread = true } else openedWith(intent)
    }

    /** The intent came too late for this screen, and is for the one that takes its place. */
    private var unread = false

    /** What was scanned or picked comes to this very screen, just after it has started again. */
    private var picking = false

    override val busy get() = super.busy || picking || walkie.talking.value != null || walkie.notePlaying.value?.film != null || walkie.photo.value != null || walkie.live.value != null

    override fun unlocked() = settle()
    override fun onStop() { started = false; card?.keep(); settle(); walkie.stopVideo(); walkie.closePhoto(); photo.show(null); super.onStop() }

    /** Up to Android 9 the half of a split screen that is not being used is seen, but never gets as far as [onResume]. */
    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT < 29 && isInMultiWindowMode) views.root.postDelayed({
            if (!started && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) { started = true; settle() }
        }, 500)
    }

    override fun onResume() {
        super.onResume()
        // Not before now: coming from the vault or a notification, only by this time is the right page in front. Whoever
        // lay open under it would be told that their ring was seen.
        started = true
        settle()
        walkie.hurry()
        // The service does not come back by itself on every phone; opening this does it.
        if (walkie.on.value) walkie.turnOn()
        home.showBattery()
        home.showNotify()
    }

    /** Whatever takes the screen away also lets go of the button. */
    override fun onPause() {
        walkie.stopTalking()
        super.onPause()
    }

    private fun watch() {
        val engine = walkie.engine
        val faces = walkie.pictures
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { combine(walkie.on, walkie.torState, ::Pair).collect { (on, tor) -> home.showTor(on, tor) } }
                launch { walkie.route.collect(home::showRoute) }
                launch { walkie.quiet.collect(home::showQuiet) }
                launch { engine.stuck.collect { home.showStuck(it); people.showStuck(it) } }
                launch { walkie.endedByOther.collect(home::showEnded) }
                launch { walkie.cutOff.collect(::wasCutOff) }
                launch { walkie.cardsFailed.collect { if (it) whenOpen { toast(R.string.wk_card_not_kept) } } }
                launch { walkie.notePlaying.collect(film::show) }
                launch { walkie.notePlaying.map { it?.film != null }.distinctUntilChanged().collect { settle() } }
                launch {
                    combine(told, walkie.talking, walkie.playing) { whose, t, p -> whose to (whose != null && (t == whose.first || p == whose.first)) }
                        .distinctUntilChanged().collectLatest { (whose, speaking) -> keepScreenOn(whose, speaking) }
                }
                launch {
                    combine(walkie.photo, walkie.notes.notes) { id, notes -> id to notes.any { it.id == id } }.distinctUntilChanged().collect { (id, here) ->
                        // Burned from the other phone while it was open.
                        if (id != null && !here) walkie.closePhoto() else photo.show(id)
                        settle()
                    }
                }
                // The phone may have gone light or dark while this could not follow.
                launch { combine(walkie.talking, walkie.notePlaying, walkie.photo, walkie.live) { _, _, _, _ -> busy }.distinctUntilChanged().collect { if (!it && hasWindowFocus()) keepUp() } }
                launch { combine(walkie.people, walkie.talking, walkie.playing, faces, walkie.groupTalk, home::show).collect {} }
                launch { combine(walkie.people, faces, walkie.hostsAway, people::show).collect {} }
                // As one: whoever has just joined by an invite is a group from the same moment on.
                val everybody = joined(walkie.people, walkie.invites, walkie.asks) { Triple(walkie.people.value, walkie.invites.value, walkie.asks.value) }
                launch { combine(everybody, walkie.counted, walkie.notePlaying, faces, walkie.groupTalk, messages::show).collect {} }
                launch { walkie.groups.are.collect { messages.showGroups(it); people.showGroups(it) } }
                launch { walkie.groups.records.collect { asks.settle() } }
                launch { walkie.counted.collect { notes -> texts.keepOnly(notes); stills.keepOnly(notes); waves.keepOnly(notes) } }
                launch { walkie.unheard.collect(tabs::showUnheard) }
            }
        }
    }

    // ---- tabs, and the talk window over one of them ----

    private var tab = Tab.BEESWAX
    private var page: ChannelPage? = null
    /** The tab that [page] lies over: talk windows over Beeswax, an open invite or somebody it still waits for over Contacts. */
    private var pageTab = Tab.BEESWAX
    /** Where going back from [page] leads. */
    private var cameFrom = Tab.BEESWAX
    private var started = false
    /** Whose talk window (true) or conversation [Walkie] has been told is on the screen. */
    private val told = MutableStateFlow<Pair<String, Boolean>?>(null)

    private val pageShows get() = page != null && pageTab == tab
    /** The conversation that is open over the list of Messages. */
    private var chat: ChatPage? = null
    private val chatShows get() = chat != null && tab == Tab.MESSAGES && !pageShows && group == null
    /** The page of a group, over the conversation there, or over the list if it was opened from the group's card. */
    private var group: GroupPage? = null
    /** Where going back from [group] leads. */
    private var groupFrom = Tab.MESSAGES
    private val groupShows get() = group != null && tab == Tab.MESSAGES && !pageShows
    /** The card of a contact or a group, over the list of the tab one is on. Whatever leads away from there closes it. */
    private var card: CardPage? = null

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val search = when (tab) {
                Tab.BEESWAX, Tab.VAULT -> null
                Tab.CONTACTS -> people.search
                Tab.MESSAGES -> messages.search
            }
            when {
                card != null -> closeCard()
                pageShows -> if (page?.back() == false) closeWindow()
                groupShows -> if (group?.back() == false) closeGroup()
                chatShows -> if (chat?.back() == false) closeChat()
                search?.open == true -> search.show(false)
                else -> go(Tab.BEESWAX)
            }
        }
    }

    /** The tab one is already on leads back to its first page. */
    private fun tapped(which: Tab) {
        if (which == Tab.VAULT) return openVault()
        if (which == tab && card != null) return closeCard()
        if (which == tab && pageShows) { cameFrom = tab; return closeWindow() }
        if (which == tab && groupShows && chat == null) { groupFrom = tab; return closeGroup() }
        if (which == tab && (chatShows || groupShows)) return closeChat()
        turnTo(which)
    }

    // ---- sliding from one page to the next ----

    /** What [go] would show for [which], if it is on this screen: its page, or what was left open over that. */
    private fun pageOf(which: Tab?): View? = when {
        which == null -> null
        page != null && pageTab == which -> views.wkWindow
        // One that was opened in Contacts is gone by the time one comes from another tab: see [turnTo].
        which == Tab.MESSAGES && group != null && (tab == which || groupFrom != Tab.CONTACTS) -> views.wkGroup
        which == Tab.MESSAGES && chat != null -> views.wkChat
        else -> when (which) {
            Tab.BEESWAX -> views.wkHome.root
            Tab.CONTACTS -> views.wkContacts.root
            Tab.MESSAGES -> views.wkMessages.root
            Tab.VAULT -> null
        }
    }

    /** Only to be seen beside the page one is on. Nobody is told that it is open: that is for [go]. */
    private fun bring(which: Tab) {
        when (val page = pageOf(which)) {
            views.wkContacts.root -> people.inView(true)
            views.wkMessages.root -> messages.inView(true)
            else -> page?.isVisible = true
        }
    }

    private fun beside(way: Int) = Tab.entries.getOrNull(tab.ordinal + way)

    /** What is in front. Should that change by itself under the finger, the slide is over: it was not meant for what is there now. */
    private val front get() = Triple(tab, pageOf(tab), if (pageShows) page?.id else chat?.id)
    private var slidFrom: Any? = null

    private fun slide() {
        val slides = views.wkSlides
        slides.can = { way ->
            // What is picked in a window or a conversation would be let go of by leaving. While one types there, there are no tabs.
            slidFrom == front && beside(way) != null && Choices.slides(this) && !groupShows && card == null && walkie.talking.value == null &&
                (if (pageShows) page?.picking == false else if (chatShows) chat?.picking == false else views.wkTabs.root.isVisible)
        }
        slides.begins = { if (moving) go(tab); slidFrom = front }
        slides.moved = { dx -> if (dx == 0f) { if (moving) go(tab) } else {
            // Somebody tapped just before is not to open in the middle of this.
            if (!moving) messages.forget()
            moving = true
            val here = tab
            val next = beside(slides.way(dx))!!
            for (other in Tab.entries) if (other != here && other != next) pageOf(other)?.isVisible = false
            bring(next)
            // The vault is a screen of its own, which asks first. Until then this page only gives way a little.
            pageOf(here)?.translationX = if (pageOf(next) == null) dx / 4 else dx
            pageOf(next)?.translationX = dx + if (dx < 0) slides.width else -slides.width
        } }
        slides.ends = ends@{ way ->
            if (!moving) return@ends
            val from = pageOf(tab)!!
            val dx = from.translationX
            val next = beside(way)?.takeIf { way != 0 }
            if (next == null || pageOf(next) == null) {
                val other = if (dx == 0f) null else pageOf(beside(slides.way(dx)))
                other?.animate()?.translationX(if (dx < 0) slides.width.toFloat() else -slides.width.toFloat())?.setDuration(SLIDE_MS)
                from.animate().translationX(0f).setDuration(SLIDE_MS).withEndAction { if (moving) go(tab) }
                if (next != null) tapped(next)
            } else {
                val to = pageOf(next)!!
                val at = to.translationX
                // From here on it is the other tab. The page that was left is only still seen to go.
                turnTo(next)
                moving = true
                from.isVisible = true
                from.translationX = dx
                to.translationX = at
                from.animate().translationX(if (dx < 0) -slides.width.toFloat() else slides.width.toFloat()).setDuration(SLIDE_MS)
                to.animate().translationX(0f).setDuration(SLIDE_MS).withEndAction { if (moving) go(tab) }
            }
        }
    }

    /** Pages are away from where they belong. Whatever goes to a page, by [go], puts them back. */
    private var moving = false
    private fun still() {
        if (!moving) return
        moving = false
        for (page in listOf(views.wkHome.root, views.wkContacts.root, views.wkMessages.root, views.wkChat, views.wkGroup, views.wkWindow)) {
            page.animate().cancel()
            page.translationX = 0f
        }
    }

    /** Also from the vault, where the tab that was left may be the one to come back to, with what was open over it. */
    private fun turnTo(which: Tab) {
        cameFrom = pageTab
        dropCard()
        // It lies over whatever is open in Messages, and would lead from there to Contacts.
        if (which != tab && groupFrom == Tab.CONTACTS) { dropGroup(); groupFrom = Tab.MESSAGES }
        go(which)
    }

    private fun go(to: Tab) {
        still()
        if (to != tab) {
            walkie.stopTalking()
            for (search in listOf(people.search, messages.search)) if (search.open) search.show(false)
        }
        tab = to
        views.wkHome.root.isVisible = to == Tab.BEESWAX && !pageShows
        people.inView(to == Tab.CONTACTS && !pageShows)
        messages.inView(to == Tab.MESSAGES && !pageShows && chat == null && group == null)
        views.wkChat.isVisible = chatShows
        views.wkGroup.isVisible = groupShows
        views.wkWindow.isVisible = pageShows
        views.wkCard.isVisible = card != null
        // Neither a screen reader nor a keyboard is to go to what lies under it.
        for (under in listOf(views.wkContacts.root, views.wkMessages.root)) {
            under.importantForAccessibility = if (card != null) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            under.descendantFocusability = if (card != null) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        tabs.show(to)
        back.isEnabled = pageShows || to != Tab.BEESWAX
        // Turning the phone while the button is held would take it from under the finger.
        requestedOrientation =
            if (pageShows || chatShows) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        settle()
    }

    /** Tell [Walkie] whose talk window or conversation can be seen: they are heard whatever is muted, and their ring is answered. */
    private fun settle() {
        val awake = started && !locked
        val covered = walkie.photo.value != null || walkie.notePlaying.value?.film != null
        page?.inView(awake && pageShows && walkie.photo.value == null)
        chat?.inView(awake && chatShows, covered)
        walkie.reading = chat?.id?.takeIf { awake && chatShows }
        messages.inSight(awake && tab == Tab.MESSAGES && !pageShows && chat == null && group == null && card == null && !covered)
        val now = if (!awake) null else if (pageShows) page?.id else if (chatShows) chat?.id else null
        val before = told.value
        if (now == before?.first && (now == null || before?.second == pageShows)) return
        told.value = now?.let { it to pageShows }
        if (before != null && before.first != now) { walkie.stopTalking(); walkie.channelLeft(before.first) }
        if (now != null) walkie.channelOpen(now, wide = pageShows)
    }

    /** On while somebody speaks and for a while after; not all night on a table. Just reading, the phone's own time holds. */
    private suspend fun keepScreenOn(whose: Pair<String, Boolean>?, speaking: Boolean) {
        if (speaking) spoke = whose?.first
        if (whose != null && (speaking || whose.second || spoke == whose.first)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (speaking) return
            delay(SCREEN_ON_MS)
        }
        spoke = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private var spoke: String? = null

    internal fun openWindow(id: String) {
        dropCard()
        // From a notification it may be asked for with one of these lying over everything.
        walkie.closePhoto()
        if (walkie.notePlaying.value?.film != null) walkie.stopVideo()
        val contact = walkie.engine.contacts.value.firstOrNull { it.contact.id == id }?.contact
        val from = tab
        put(id, if (contact != null && !contact.met && (contact.role == Role.HOST || contact.throughGroup)) Tab.CONTACTS else Tab.BEESWAX)
        cameFrom = from
        go(pageTab)
        // Again if it was open already: this may be the answer to their ring.
        if (started && !locked) walkie.channelOpen(id)
    }

    /** The conversation with somebody, or in a group, over the list of Messages. */
    internal fun openChat(id: String) {
        dropCard()
        dropGroup()
        if (chat?.id != id) {
            chat?.close()
            chat = ChatPage(this, id, views.wkChat)
        }
        if (messages.search.open) messages.search.show(false)
        go(Tab.MESSAGES)
    }

    /** [only]: not if another has been opened since. */
    internal fun closeChat(only: String? = null) {
        val closing = chat?.takeIf { only == null || it.id == only } ?: return
        chat = null
        closing.close()
        // One that was opened in Contacts has nothing to do with this conversation, which may have been burned under it.
        if (only == null || groupFrom != Tab.CONTACTS) dropGroup()
        go(tab)
    }

    /** The page of a group. Going back from it leads to the conversation there, or from its card to the list that lies under that, or to Contacts if it was opened there. Whatever is open in Messages then stays as it is. [asking]: with the contacts who can be asked in before it. */
    internal fun openGroup(id: String, asking: Boolean = false) {
        val from = tab
        if (card?.id == id || from == Tab.CONTACTS) dropCard() else openChat(id)
        dropGroup()
        groupFrom = if (from == Tab.CONTACTS) from else Tab.MESSAGES
        group = GroupPage(this, id, views.wkGroup, asking = if (asking) emptySet() else null)
        go(Tab.MESSAGES)
    }

    /** [only]: not if another has been opened since. */
    internal fun closeGroup(only: String? = null) {
        if (group == null || only != null && group?.id != only) return
        val showed = groupShows
        dropGroup()
        go(if (showed) groupFrom else tab)
    }

    private fun dropGroup() { group?.close(); group = null }

    /** The card of a contact or a group, over the list its picture is in. A search there stays as it is. */
    internal fun openCard(id: String) {
        dropCard()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(views.root.windowToken, 0)
        card = CardPage(this, id, views.wkCard)
        go(tab)
        card?.takeFocus()
    }

    /** [only]: not if another has been opened since. */
    internal fun closeCard(only: String? = null) {
        if (card == null || only != null && card?.id != only) return
        dropCard()
        go(tab)
    }

    private fun dropCard() { card?.close(); card = null }

    private fun put(id: String, over: Tab, photos: PhotoPile = PhotoPile(wallMs = System::currentTimeMillis)) {
        if (page?.id != id) {
            page?.close()
            page = ChannelPage(this, id, views.wkWindow, photos)
        }
        pageTab = over
        go(tab)
    }

    /** [only]: not if somebody else has been opened since. */
    internal fun closeWindow(only: String? = null) {
        val closing = page?.takeIf { only == null || it.id == only } ?: return
        val showed = pageShows
        page = null
        closing.close()
        go(if (showed) cameFrom else tab)
    }

    /** Their invite, open on this screen, has just been used. */
    internal fun joined(id: String) {
        if (page?.id != id || pageTab == Tab.BEESWAX) return
        val showed = pageShows
        pageTab = Tab.BEESWAX
        go(if (showed) Tab.BEESWAX else tab)
    }

    // ---- on, and what Android has to allow for it ----

    /** By the switch or by an invite. Rings are notifications, so this is when those are asked for. */
    internal fun turnOn() {
        walkie.turnOn()
        if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) else askToStayOpenOnce()
    }

    private var fromCard = false

    /** From the card on the first page: the question if Android still asks it, and otherwise its settings. */
    internal fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
            fromCard = true
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openNotificationSettings()
        }
    }

    private fun notificationsAnswered(granted: Boolean) {
        val card = fromCard
        fromCard = false
        if (card && !granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) openNotificationSettings()
        else askToStayOpenOnce()
    }

    private fun openNotificationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
    }

    // ---- the button to hold ----

    /**
     * The click action is for people using a screen reader, who cannot hold: it switches
     * talking on and off.
     *
     * With [tapped] a short press does that instead, and talking begins a moment later, so that
     * a tap is not heard at the other end.
     *
     * When there is a [photo] to take, that is all the button does, on being let go: sliding off it
     * first takes none.
     */
    @SuppressLint("ClickableViewAccessibility")
    internal fun holdToTalk(button: View, id: String, tapped: (() -> Unit)? = null, camera: () -> VideoCamera? = { null }, photo: () -> (() -> Unit)? = { null }, held: (Boolean) -> Unit = {}) {
        val begin = Runnable {
            if (!button.isAttachedToWindow || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@Runnable
            // A finger that drifts while talking must not turn into scrolling.
            button.parent.requestDisallowInterceptTouchEvent(true)
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            letGo = { held(false) }
            held(true)
            talk(id, camera())
        }
        button.setTag(R.id.wk_held, true)
        // The big button is round. A finger that comes down in a corner is on nothing, and may scroll.
        var on = false
        var shoot: (() -> Unit)? = null
        fun round(v: View, event: MotionEvent) = hypot(event.x - v.width / 2f, event.y - v.height / 2f) <= v.width / 2f
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    on = tapped != null || round(v, event)
                    shoot = photo()
                    if (on) {
                        v.isPressed = true
                        if (shoot != null) {
                            // Nor must one that takes aim.
                            v.parent.requestDisallowInterceptTouchEvent(true)
                            held(true)
                        } else if (tapped == null) begin.run() else v.postDelayed(begin, HOLD_AFTER_MS)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (on) {
                    v.isPressed = false
                    v.removeCallbacks(begin)
                    held(false)
                    shoot?.let { if (event.actionMasked == MotionEvent.ACTION_UP && round(v, event)) it(); return@setOnTouchListener true }
                    walkie.stopTalking()
                    val short = event.eventTime - event.downTime < TAP_MS && event.x.toInt() in 0..v.width && event.y.toInt() in 0..v.height
                    if (event.actionMasked == MotionEvent.ACTION_UP && short) tapped?.invoke()
                }
            }
            true
        }
        button.setOnClickListener { photo()?.invoke() ?: if (walkie.talking.value == null) talk(id, camera()) else walkie.stopTalking() }
    }

    private var letGo: () -> Unit = {}

    /** The microphone is being asked for because of Video, so the camera is next. */
    private var filmNext = false

    /** True if it may be used already; otherwise it is asked for, and the page is told of a yes. A photo has no sound. */
    internal fun mayFilm(photos: Boolean = false): Boolean {
        if (!photos && !allowed(Manifest.permission.RECORD_AUDIO)) { filmNext = true; microphone.launch(Manifest.permission.RECORD_AUDIO); return false }
        if (!allowed(Manifest.permission.CAMERA)) { camera.launch(Manifest.permission.CAMERA); return false }
        return true
    }

    private fun microphoneAnswered(granted: Boolean) {
        val go = filmNext
        filmNext = false
        if (granted) {
            if (go && mayFilm()) page?.videoAllowed()
        } else if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            toast(R.string.wk_need_mic)
        } else {
            // Refused for good: Android does not ask again, so this leads to where it can be allowed.
            AlertDialog.Builder(this).setMessage(R.string.wk_need_mic)
                .setNegativeButton(R.string.wk_cancel, null)
                .setPositiveButton(R.string.wk_open_settings) { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                }
                .create().showCovered(this)
        }
    }

    private fun allowed(what: String) = ContextCompat.checkSelfPermission(this, what) == PackageManager.PERMISSION_GRANTED

    private fun talk(id: String, camera: VideoCamera? = null) {
        if (!allowed(Manifest.permission.RECORD_AUDIO)) {
            // Asked for here, where it explains itself. The finger is off the button by
            // the time it is answered, so this press sends nothing.
            filmNext = false
            microphone.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        when (walkie.startTalking(id, camera)) {
            Walkie.TalkProblem.IN_A_CALL -> toast(R.string.wk_in_call)
            Walkie.TalkProblem.NOT_CONNECTED -> walkie.hurry()
            Walkie.TalkProblem.OVER -> toast(R.string.wk_group_out)
            null -> Unit
        }
    }

    /** Felt as well as seen: the phone may be at somebody's mouth. */
    private fun wasCutOff(why: MicEnd) {
        // Not kept is known only after it was let go, and by now the button may be down again.
        if (why != MicEnd.NOT_SAVED && why != MicEnd.NO_PHOTO) letGo()
        views.root.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS,
        )
        toast(
            when (why) {
                MicEnd.MINUTE_UP -> R.string.wk_cut_minute
                MicEnd.VIDEO_FULL -> R.string.wk_cut_video
                MicEnd.CAMERA_FAILED -> R.string.wk_cut_camera
                MicEnd.NOT_SAVED -> R.string.wk_not_saved
                MicEnd.NO_PHOTO -> R.string.wk_no_photo
                else -> R.string.wk_cut_mic
            },
        )
    }

    /** A button that does nothing looks broken, so it says why. */
    internal fun playOrStop(noteId: String, onwards: Boolean = false) {
        if (walkie.notes.of(noteId)?.photo == true) return walkie.openPhoto(noteId)
        when (walkie.playOrStop(noteId, onwards)) {
            Walkie.PlayProblem.IN_A_CALL -> toast(R.string.wk_in_call)
            Walkie.PlayProblem.SOMEBODY_SPEAKING -> toast(R.string.wk_play_speaking)
            null -> Unit
        }
    }

    // ---- the vault ----

    /** Asks for the fingerprint or PIN each time, if the phone has one. */
    internal fun openVault() {
        walkie.stopTalking()
        val go = {
            Guard.openVault(this)
            // Like turning to another tab.
            startActivity(Intent(this, VaultActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
        if (Guard.canAsk(this)) prove(R.string.wk_vault_ask, go) else go()
    }

    internal fun keep(noteId: String) = work { sayKept(walkie.notes.of(noteId)?.kind, walkie.keep(noteId)) }

    /** Copies of what is picked go into the vault. What could not be saved stays picked. */
    internal fun keep(picks: Picking) = work {
        val ids = picks.ids
        val kind = ids.singleOrNull()?.let { walkie.notes.of(it)?.kind }
        var how = emptyMap<String, Walkie.Keeping>()
        picks.whileBusy { how = walkie.keep(it); how.filterValues(::notKept).keys }
        if (ids.size == 1) sayKept(kind, how.values.first()) else sayKept(how.values, still = picks.on)
    }

    private fun notKept(how: Walkie.Keeping) = how != Walkie.Keeping.SAVED && how != Walkie.Keeping.ALREADY

    /** [still]: some of those that were not saved are there and picked. */
    private fun sayKept(all: Collection<Walkie.Keeping>, still: Boolean) {
        fun many(words: Int, n: Int) = if (n == 0) null else resources.getQuantityString(words, n, n)
        val not = all.filter(::notKept)
        val lines = listOfNotNull(
            many(R.plurals.wk_vault_saved_these, all.count { it == Walkie.Keeping.SAVED }),
            many(R.plurals.wk_vault_already_these, all.count { it == Walkie.Keeping.ALREADY }),
        )
        // Whoever goes on to burn them has to know which are not in there. That is not for a word that goes away by itself.
        if (not.isEmpty()) Toast.makeText(this, lines.joinToString(" "), Toast.LENGTH_LONG).show() else whenOpen {
            // It may have taken until after the lock came up.
            AlertDialog.Builder(this)
                .setTitle(many(R.plurals.wk_vault_not_these, not.size))
                .setMessage((lines + not.map(::whyNot).distinct().map(::getString) + listOfNotNull(getString(R.string.wk_vault_not_these_about).takeIf { still })).joinToString("\n\n"))
                .setPositiveButton(R.string.wk_ok, null)
                .create().showCovered(this)
        }
    }

    private fun sayKept(kind: Kind?, how: Walkie.Keeping) {
        // Which button at the top of the vault it is behind, so that nobody looks for it behind another.
        val under = getString(
            when (kind) {
                Kind.VOICE -> R.string.wk_filter_voice
                Kind.VIDEO -> R.string.wk_filter_videos
                Kind.TEXT -> R.string.wk_vault_notes
                Kind.FILE -> R.string.wk_vault_files
                else -> R.string.wk_vault_pictures
            },
        )
        if (how == Walkie.Keeping.SAVED || how == Walkie.Keeping.ALREADY) {
            Toast.makeText(this, getString(if (how == Walkie.Keeping.SAVED) R.string.wk_vault_saved else R.string.wk_vault_already, under), Toast.LENGTH_LONG).show()
        } else toast(whyNot(how))
    }

    private fun whyNot(how: Walkie.Keeping) = when (how) {
        Walkie.Keeping.FULL -> R.string.wk_not_saved
        Walkie.Keeping.SHUT -> R.string.wk_vault_not_now
        Walkie.Keeping.NOT_KEPT -> R.string.wk_vault_not_kept
        Walkie.Keeping.COMING -> R.string.wk_vault_coming
        else -> R.string.wk_vault_gone
    }

    // ---- pictures and files, from and to the rest of the phone ----

    internal fun pickPicture() { picking = true; runCatching { toSend.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }.onFailure { picking = false; toast(R.string.wk_me_bad) } }
    internal fun pickFile() { picking = true; runCatching { fileToSend.launch(arrayOf("*/*")) }.onFailure { picking = false; toast(R.string.wk_file_bad) } }

    /** As it stands in a question. */
    private fun nameOfPerson(id: String): String {
        val to = walkie.people.value.firstOrNull { it.contact.id == id } ?: return ""
        return if (to.group == null) to.contact.name else if (to.contact.name.isEmpty()) getString(R.string.wk_group_this) else isolated(to.contact.name)
    }

    /** Made anew and no larger than a photo taken here, so nothing goes along of where and when it was taken. */
    private fun picturePicked(uri: Uri) {
        val to = chat?.id ?: return
        work {
            // After Android has closed this app while its picker was open, nobody is there yet.
            walkie.load(to)
            val jpeg = withContext(Dispatchers.IO) {
                runCatching {
                    Faces.open(this@WalkieActivity, uri)?.let { image ->
                        val by = minOf(1f, VideoCamera.PHOTO_SIDE.toFloat() / maxOf(image.width, image.height))
                        VideoCamera.photoOf(android.graphics.Bitmap.createScaledBitmap(image, (image.width * by).toInt().coerceAtLeast(1), (image.height * by).toInt().coerceAtLeast(1), true))
                    }
                }.getOrNull()
            } ?: return@work toast(R.string.wk_me_bad)
            val look = android.widget.ImageView(this@WalkieActivity).apply {
                setImageBitmap(Photo.open(jpeg, 0))
                adjustViewBounds = true
                maxHeight = (320 * resources.displayMetrics.density).toInt()
                val gap = (20 * resources.displayMetrics.density).toInt()
                setPadding(gap, gap / 2, gap, 0)
            }
            whenOpen {
                asks.showUntilOver(AlertDialog.Builder(this@WalkieActivity).setTitle(getString(R.string.wk_send_picture_title, nameOfPerson(to))).setView(look)
                    .setNegativeButton(R.string.wk_cancel, null)
                    .setPositiveButton(R.string.wk_send_text) { _, _ -> sendIt(to) { walkie.sendPhoto(to, jpeg) } }
                    .create(), to)
            }
        }
    }

    private fun filePicked(uri: Uri) {
        val to = chat?.id ?: return
        work {
            walkie.load(to)
            val (name, bytes) = withContext(Dispatchers.IO) { runCatching { readFile(uri) }.getOrNull() } ?: return@work toast(R.string.wk_file_bad)
            if (bytes.isEmpty()) return@work toast(R.string.wk_file_empty)
            // What the phone says it is, or else what its name says.
            val kind = contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" }
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()).orEmpty()
            val place = when {
                kind.startsWith("image/") -> "\n\n" + getString(R.string.wk_send_file_photo)
                kind.startsWith("video/") -> "\n\n" + getString(R.string.wk_send_file_video)
                else -> ""
            }
            val hidden = if (walkie.groups.group(to)?.incognito == true) "\n\n" + getString(R.string.wk_incognito_file) else ""
            if (bytes.size > walkie.fileMost(to)) return@work sayNotSent(SendProblem.TOO_LARGE, to)
            whenOpen {
                asks.showUntilOver(AlertDialog.Builder(this@WalkieActivity).setTitle(getString(R.string.wk_send_file_title, nameOfPerson(to)))
                    .setMessage(getString(R.string.wk_send_file_about, name, android.text.format.Formatter.formatShortFileSize(this@WalkieActivity, bytes.size.toLong())) + place + hidden)
                    .setNegativeButton(R.string.wk_cancel, null)
                    .setPositiveButton(R.string.wk_send_text) { _, _ -> sendIt(to) { walkie.sendFile(to, name, bytes) } }
                    .create(), to)
            }
        }
    }

    private fun sendIt(to: String, send: suspend () -> SendProblem?) {
        chat?.sentSomething()
        work { send()?.let { sayNotSent(it, to) } }
    }

    internal fun sayNotSent(why: SendProblem, to: String) = when (why) {
        SendProblem.NOT_SAVED -> toast(R.string.wk_not_saved)
        SendProblem.TOO_LARGE -> {
            val most = android.text.format.Formatter.formatShortFileSize(this, walkie.fileMost(to).toLong())
            android.widget.Toast.makeText(this, getString(R.string.wk_file_too_big, most), android.widget.Toast.LENGTH_LONG).show()
        }
        SendProblem.OVER -> toast(R.string.wk_group_out)
    }

    /** Its name, and what is in it: at most a byte more than may be sent, whatever it says its size is. */
    private fun readFile(uri: Uri): Pair<String, ByteArray> {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        val out = ByteArrayOutputStream()
        contentResolver.openInputStream(uri)!!.use { from ->
            val some = ByteArray(1 shl 16)
            while (out.size() <= NoteBook.FILE_MOST) {
                val n = from.read(some)
                if (n < 0) break
                out.write(some, 0, minOf(n, NoteBook.FILE_MOST + 1 - out.size()))
            }
        }
        return fileName(name ?: uri.lastPathSegment.orEmpty()) to out.toByteArray()
    }

    /** The file that is about to be saved, while Android asks where. */
    private var saving: String? = null

    /** Android asks where. It is never opened from here. */
    internal fun saveFile(note: Note) {
        saving = note.id
        picking = true
        runCatching { saveTo.launch(note.name to "application/octet-stream") }.onFailure { picking = false; toast(R.string.wk_file_not_saved) }
    }

    private fun saveInto(uri: Uri?) {
        val id = saving ?: return
        saving = null
        if (uri == null) return
        work {
            walkie.loadNote(id)
            val done = withContext(Dispatchers.IO) {
                var begun = false
                runCatching {
                    val bytes = walkie.fileOf(id)
                    // Burned meanwhile, or not to be read.
                    check(bytes.isNotEmpty())
                    contentResolver.openOutputStream(uri, "wt")!!.use { begun = true; it.write(bytes) }
                }.onFailure {
                    // Half of it is no use, nor is the empty one Android has just made. One that was there before is not touched.
                    runCatching { if (begun || sizeOf(uri) == 0L) DocumentsContract.deleteDocument(contentResolver, uri) }
                }.isSuccess
            }
            if (done) walkie.seen(id)
            toast(if (done) R.string.wk_file_saved else R.string.wk_file_not_saved)
        }
    }

    private fun sizeOf(uri: Uri): Long? =
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    // ---- this phone's own picture, and that of a group hosted here ----

    /** The group whose picture is being chosen, or null for this phone's own. */
    private var pictureFor: String? = null

    /** Android's own picker, which hands over the one picture and nothing else. */
    internal fun choosePicture(group: String? = null) {
        pictureFor = group
        picking = true
        // A few phones have nothing to pick one with.
        runCatching { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }.onFailure { picking = false; toast(R.string.wk_me_bad) }
    }

    private fun fitPicture(uri: android.net.Uri) {
        val group = pictureFor
        work {
            val image = withContext(Dispatchers.IO) { Faces.open(this@WalkieActivity, uri) } ?: return@work toast(R.string.wk_me_bad)
            val crop = CropView(this@WalkieActivity, image)
            val gap = (20 * resources.displayMetrics.density).toInt()
            val question = AlertDialog.Builder(this@WalkieActivity).setTitle(R.string.wk_me_fit)
                .setView(android.widget.FrameLayout(this@WalkieActivity).apply { setPadding(gap, gap / 2, gap, 0); addView(crop) })
                .setNegativeButton(R.string.wk_cancel, null)
                .setPositiveButton(R.string.wk_me_use) { _, _ -> Faces.make(crop)?.let { if (group == null) setPicture(it) else asks.setPicture(group, it) } ?: toast(R.string.wk_me_bad) }
            whenOpen { question.create().showCovered(this@WalkieActivity) }
        }
    }

    internal fun setPicture(picture: Picture?) { work { walkie.engine.setPicture(picture) } }

    // ---- adding somebody ----

    /**
     * A new invite, which is both a link and a QR code. Turns the walkie-talkie on if need
     * be, and waits for Tor rather than sending them away.
     */
    internal fun invite() = askText(R.string.wk_name_title, R.string.wk_name_hint) { name ->
        if (walkie.engine.stuck.value) return@askText toast(R.string.wk_stuck)
        if (!walkie.on.value) turnOn()
        people.making(true)
        fun there() = listOf(page?.id, chat?.id, group?.id, card?.id)
        val before = there()
        work {
            try {
                val id = withTimeoutOrNull(INVITE_WITHIN_MS) { makeInvite(name) }
                // Not over another window that has been opened since, where somebody may be talking. It is in Contacts.
                if (id != null) { if (there() == before && walkie.talking.value == null) openWindow(id) else toast(R.string.wk_invite_ready) }
                else toast(if (walkie.torState.value is TorState.NoNetwork) R.string.wk_no_network else R.string.wk_invite_failed)
            } catch (_: NotSavedException) {
                toast(R.string.wk_not_saved)
            } finally {
                people.making(false)
            }
        }
    }

    /** Null without a network. */
    private suspend fun makeInvite(name: String): String? {
        while (true) {
            if (walkie.torState.first { it is TorState.Online || it is TorState.NoNetwork } is TorState.NoNetwork) return null
            try {
                return walkie.engine.invite(name)
            } catch (e: NotSavedException) {
                // Trying again would not make room.
                throw e
            } catch (_: IOException) {
                delay(1_000)
            }
        }
    }

    internal fun scanCode() {
        picking = true
        scan.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt(getString(R.string.wk_scan_prompt))
                .setBeepEnabled(false)
                .setOrientationLocked(false)
                .setCaptureActivity(ScanActivity::class.java),
        )
    }

    internal fun pasteLink() = askText(R.string.wk_paste, R.string.wk_paste_hint, most = 2_000, done = ::consider)

    /** From a notification, or from a tapped link. With a link nothing happens until the person has given it a name. */
    private fun openedWith(intent: Intent) {
        // Other apps come in by another name, that of the icon or of the link. What they put in is not looked at: some cannot even be unpacked.
        if (intent.component?.className == WalkieActivity::class.java.name) {
            intent.getStringExtra(OPEN)?.let { id ->
                setIntent(Intent(this, WalkieActivity::class.java))
                return openWindow(id)
            }
            intent.getStringExtra(TURN_TO)?.let { name ->
                setIntent(Intent(this, WalkieActivity::class.java))
                Tab.entries.firstOrNull { it.name == name && it != Tab.VAULT }?.let(::turnTo)
                return
            }
        }
        val link = intent.takeIf { it.action == Intent.ACTION_VIEW }?.dataString ?: return
        setIntent(Intent(this, WalkieActivity::class.java))
        consider(link)
    }

    private fun consider(text: String) {
        val invite = Invite.any(text) ?: return toast(R.string.wk_bad_invite)
        // Whoever was given it need not know which kind it is. The question says so.
        if (invite.forGroup) asks.join(invite) else whenOpen { askForName(invite) }
    }

    private fun askForName(invite: Invite) {
        askText(R.string.wk_name_title, R.string.wk_name_hint) { name ->
            if (!walkie.on.value) turnOn()
            if (walkie.engine.stuck.value) return@askText toast(R.string.wk_stuck)
            work {
                walkie.engine.load()
                val result = try {
                    walkie.engine.join(invite, name)
                } catch (_: NotSavedException) {
                    return@work toast(R.string.wk_not_saved)
                }
                when (result.problem) {
                    JoinProblem.EXPIRED -> toast(R.string.wk_invite_expired)
                    JoinProblem.OWN -> toast(R.string.wk_invite_own)
                    JoinProblem.ALREADY_USED -> toast(R.string.wk_invite_used)
                    // It never gets this far: see [consider].
                    JoinProblem.OF_GROUP -> toast(R.string.wk_bad_invite)
                    null -> openWindow(result.contactId!!)
                }
            }
        }
    }

    companion object {
        /** Long enough for Automatic to have gone through all the ways there are. */
        private const val SCREEN_ON_MS = 5 * 60_000L
        private const val INVITE_WITHIN_MS = 4 * 60_000L
        /** A press this long is no longer a tap. */
        private const val HOLD_AFTER_MS = 200L
        /** But one let go of by now was meant as one. What was said by then is too short to be kept. */
        private const val TAP_MS = 350L
        private const val OPEN = "open"
        private const val TURN_TO = "turn-to"
        private const val TAB = "tab"
        private const val WINDOW = "window"
        private const val WINDOW_TAB = "window-tab"
        private const val PHOTOS = "photos"
        private const val PHOTOS_GONE = "photos-gone"
        private const val CHAT = "chat"
        private const val GROUP = "group"
        private const val GROUP_LINK = "group-link"
        private const val GROUP_ASKING = "group-asking"
        private const val CARD = "card"
        private const val SHOWN = "shown"
        private const val GROUP_FROM = "group-from"
        private const val GROUPS_LISTED = "groups-listed"
        private const val SAVING = "saving"
        private const val PICTURE_FOR = "pictureFor"
        private const val UNREAD = "unread"

        /** Straight to somebody's talk window, with the first page under it. */
        internal fun intent(context: Context, contactId: String): Intent =
            intent(context).setAction("open $contactId").putExtra(OPEN, contactId)

        /** From the vault, which lies over this one and closes with it. */
        internal fun turnTo(context: Context, tab: Tab): Intent =
            Intent(context, WalkieActivity::class.java).putExtra(TURN_TO, tab.name)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        /** To the first page, from outside. */
        fun intent(context: Context): Intent =
            Intent(context, WalkieActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
