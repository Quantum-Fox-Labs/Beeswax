# How Beeswax works

A push-to-talk walkie-talkie over Tor, for two people, and for groups of up to ten. This is what it is like to use, how it works, and where its limits are. The inside of groups is in [GROUPS.md](GROUPS.md).

File names without a path are in `walkie/src/main/java/dev/quantumfox/walkie/`.

Contents: [Using it](#using-it) · [Groups](#groups) · [How it works](#how-it-works) · [The parts](#the-parts) · [Known limits](#known-limits)

## Using it

1. **Turn it on** with the switch on the Beeswax tab, or go straight to making an invite, which turns it on. Tor takes a few seconds the first time, sometimes a minute.
2. **Adding somebody**, in the Contacts tab: the person with a plus (a link or a QR code) or the QR button (**Scan code**, **My code**). Every invite is new, works once and lasts 24 hours. Where the link cannot be tapped, they copy it and use **Add a person**, **Paste their link**. The scanner (`ScanView`) focuses all the time where the camera can, focuses for four seconds where it is tapped, and zooms up to 4 times by pinching or with the button in the corner (1, 2, 3).
3. **Read the twenty numbers to each other.** The same on both phones means that nobody is in between.
4. **Hold the big button and talk.** Let go to listen. One minute at most for each press.
5. **The dial** sets how your voice is sent to that person: Saver, Standard, High or HD. They set their own. Tap an arc, or drag sideways to it.
6. **Voice**, **Photo** and **Video**, three buttons over the big one, say what it does. It is Voice each time the window is opened. Under it are three bars, **Voice notes**, **Video notes** and **Photos**, with everything said and sent, newest first: play it, or burn it with the flame. The red number on a bar counts what is new.
7. **Ring**, under the big button, rings the other phone.
8. **Connection**, on the Beeswax tab and in the menu of a talk window: how this phone reaches Tor. Automatic, Direct, obfs4, Snowflake or meek; the "i" beside each says what it does. The two phones need not use the same one.
9. **Removing somebody**: a contact and its channel are one thing. Removing the contact, or **Burn this channel** in the talk window, erases both, with everything said and sent, on both phones, and your own notes about them on yours. If the phones are not connected, the other one is told when they next are, for up to a week. After that it stays on the other phone, unable to reach this one.

### The four tabs

- **Beeswax**: the switch, **Muted**, **Connection**, and a card for everybody connected right now, with a Talk button (held, it talks; tapped, it opens their window) and a speaker to mute them. After the contacts come groups, marked with the sign of a group, while somebody else is there: in one's own group anybody, in a joined one its host. The settings are behind the three dots. A card in orange says so when notifications are off, as this phone then cannot ring.
- **Contacts**: this phone's own picture, a search, adding, and two lists from A to Z, **Contacts** and **Groups**, with a tab for each. Only a tap goes from one to the other, as sliding goes to the next page. A group has the same kind of row as a contact, and **New group** is under them. "Invite" is only for somebody who has not joined yet. Rings nobody came to are said here.
- **Messages**: everybody there is something with, latest first, with **All**, **Voice**, **Videos** and **Groups** to choose from. Typed messages, photos and files of contacts are under All; Groups has the invites as well. The red number counts everything of theirs that has not been heard, seen or saved, and an invite into a group until its row has been on the screen for a moment. Play in a row starts at the first one missed and goes on through the others. A tap opens the conversation, or on the picture the card; two quick taps on either open the talk window, unless it is a group that is over. So one tap waits up to 300 ms for a second (`ui/Taps.kt`).
- **Vault**: notes written or spoken there, and copies of whatever was saved from a conversation. See [The vault](#the-vault).

**The conversation**, behind a row in Messages, has messages, files, photos and videos from both sides, but of voices only those of theirs that were missed. Everything else said is in the talk window, behind the big **Walkie-Talkie** button. It opens at the oldest thing not heard, watched or read, however far back that is. The plus sends a picture or a file. While it is open they are heard, whatever is muted.

**The card**, behind somebody's picture or a group's: a larger picture, and **your notes**, for a contact also a **phone number**. It saves by itself and is never sent. The sign beside the number opens the phone app or copies the number; nothing rings before call is pressed there, and that is an ordinary call outside Beeswax. The host of a group adds a picture of it here, changes it or takes it away, with a tap on the picture; so can they on the page about the group. Everybody in it gets it as they get the picture of a contact.

**Several at once**: press and hold something in a conversation or the talk window to select it; after that a tap adds others. They can be saved in the vault, copied (typed ones) or burned together.

## Groups

- **Making one**: **New group** is in Contacts under **Groups**, and behind the write button in Messages. It needs a name for the group, and once your own name in groups, which your contacts are not told. It works without a network. Next comes the list of your contacts, to tick whom to ask in.
- **Asking contacts in**: **Invite contacts** on the page of the group. More can be ticked than there is room for: whoever joins first gets in. The page says of everybody who was asked how it stands, and an invite can be taken back, from their phone too.
- **A link for somebody else**: **Make a link for somebody**, as text and as a code to scan, for one person, once, within 24 hours. It can be taken back while it is not used.
- **Being asked in**: a row in Messages, "Sam invites you to Hiking", with **Join** and **Decline**. It stays until it is answered or taken back.
- **Joining incognito**: with an invite and with a link alike you choose **As myself**, which is set, or **Incognito**, with a name for that group only. Whoever is incognito has a mark and the word beside the name. It cannot be changed while you are in.
- **Using it**: a group looks like a conversation, with the name over what each person sent and the voice messages among the rest. The talk window has Voice, Photo and Video and the dial, and no Ring or numbers to compare. It works without a line: what you say waits, and a notice says so.
- **Hearing**: a voice plays while its button is still held, by itself and where a contact would be heard, one after the other. Whoever is talking has a glowing bubble with their name at the end of the conversation, which becomes their voice message.
- **Videos and photos** come up at the top of the talk window while it is open. Three people at most see a video while it is filmed; the rest see it as soon as all of it is with them.
- **Two at once**: nothing is lost. **First come, first played**, a switch of the host's and on from the start, plays whoever began first, and the talk window says "Yours comes next". Off, whoever finishes first is played first.
- **Asking to connect**: tap somebody's name on the page of the group. With a yes the two of you are contacts, apart from the group. Without an answer it goes after 7 days, and nobody is told of a no.
- **The page of a group**, behind its name: who is in it, Mute, the room it takes, and Leave, with or without its messages. The host has the links there, the switches, who is online, **Remove**, **Remove and wipe** and **End the group**.
- **Burn for everybody** is for what you sent yourself, and for the host for everything. The rest you can remove from your own phone.
- **Ticks**: one means that it is on its way, two that the host's phone has it. Only the host sees how many people have it, and nobody sees who listened.
- **Limits**: 10 people with the host, 3 groups of your own, 10 of others, files up to 3 MB. One member can send 500 messages and 300 MB a day.

What to know before trusting one:

- **The host's phone carries the group.** It opens everything said there and could keep it, and with a changed app alter it or put words under somebody's name. You have to trust the host. The host also sees who is online and when.
- **When the host's phone is off, the group stands still.** Messages wait on the phones they were written on. If it was off for long, the others may take up to about half an hour to find it again; opening Beeswax makes a phone look at once. If the host's phone is lost, the group is gone.
- **Incognito does not hide you from the host.** Whoever invited you or gave you the link, and the host, can work out that it is you. To the others you are a name and a mark. Your voice, your face, the way you write, when you write, and a file can give you away to anybody.
- **Connecting ends being incognito for that person.** The host's phone knows that you two connect, and a host with a changed app could get in between. Only comparing the twenty numbers shows it, in person or in a phone call and not in that group.
- **Remove and wipe is a request** that the other phone carries out. It does not reach the vault, files saved elsewhere, screenshots, a changed app, or a phone that stays off for more than 30 days.
- New people get nothing from before they joined. Whoever is away for more than 14 days misses what is older; a line in the conversation says so.
- Being host costs data and battery even when nobody speaks: about 85 MB a day in each direction with ten people, as measured on an emulator. Battery has not been measured.

The rest, with the reasons and the numbers, is in [GROUPS.md](GROUPS.md).

## How it works

### The line

- **One connection for each person, open all the time**, through Tor. The phone that made the invite answers on an onion address made for that one contact; the other phone calls it. There is no server of ours.
- **Pings** go every 5 seconds. After about 8 seconds of silence the screen says "Weak line"; 25 seconds counts as a dead one. From "Weak line" on the phone that was invited tries for a second line beside the first. The old one is dropped only once the new one is up; if it comes back to life first, the try is given up.
- **Reconnecting** waits 2 seconds, then 4, then 8 at most for the first five minutes after a line was lost or a network came back; after that up to 2 minutes. A call not answered in 7 seconds gets another beside it, by another road through Tor and with the address looked up afresh, up to four at once: one that set out for where the other phone used to be would otherwise hold things up for 40 seconds. The network coming back, or opening the screen, tries at once.
- **Looking somebody up afresh** (`core/Lookups.kt`) is one blunt command to Tor. It spoils every call still on its way, to anybody, and makes Tor change relays it means to keep for days. So it is not sent while somebody else is being called, by the first and the third of four calls made side by side but not the last, and for somebody gone over an hour every five minutes at most.
- **Changing network.** Android keeps the network it is leaving for about half a minute. When Wi-Fi comes on while mobile data works, nothing is cut: Tor is told to keep off the relay it is using (`ExcludeNodes`), so it opens a connection to its next one over the new network; addresses are published again; then the caller makes a second line and the first is dropped. If it was the called phone that moved, it asks for that with `CALL_AGAIN`. Whoever is speaking is allowed to finish, for up to 12 seconds. When Wi-Fi is turned off its connections die at once and there is a gap. With a bridge, or when a VPN comes or goes, everything is cut and made again. A change of network beneath a VPN is treated as a move too.
- **Moving to a new line**: the caller leaves hanging up the old one to the other phone, or does it itself after 3 seconds, so neither side is without a line in between.
- **"No longer knows this channel"** is said after three refusals in a row, not one.
- **What goes wrong stays small.** If anything about a frame fails, that one line is closed and called again; the others, and the app, go on.
- **Staying connected** with another app in front, the screen off or the app swiped away is the job of `WalkieService`. The app asks once for Android's "always run in background" permission, without which some phones stop it anyway.

### Encryption

- **On top of Tor's own**: fresh keys for every connection, proved with a secret that the two phones share (`core/Handshake.kt`). The secret in an invite is replaced the first time it is used, so an invite works once. Every frame is AES-256-GCM with keys of its own for each direction.
- **Post-quantum**: every connection uses P-256, ML-KEM-768 and the shared secret together, so all of them would have to fail. It protects against traffic recorded today being opened later by a quantum computer, even by somebody who also copied the invite.
  - A phone with an early version can still connect without it, until the two have connected once with it. From then on both refuse to go without. An invite ends in `.2` to say that its maker can do this.
  - The key two contacts share stays the one from their first meeting, and is as safe as that meeting was. Burning the channel and inviting again makes a new one.
  - What Tor itself uses to reach the other phone is Tor's own affair and not covered by this.
  - ML-KEM is Bouncy Castle's, checked against OpenSSL in `MlKemTest`. The release build leaves out the rest of that library (`app/proguard-rules.pro`).
- **The twenty numbers** come from the keys of the first meeting. If somebody got in between by using the invite first, the numbers on the two phones differ.

### An invite

`beeswax://join/` and then 76 bytes in base64url and `.2`: a version (1 byte), the onion address (35), a secret (32), the time it ends (4) and a checksum (4). Whoever has it can use it, once, so it should go to one person by a way that only they can read. A tapped link only ever leads to a question.

### Voice

- Opus at 8, 16, 24 or 56 kbit/s in packets of 60 ms, all of one size within a quality, so the sizes say nothing about the words (`core/Quality.kt`).
- Tor sends cells of 514 bytes, and a packet sent alone fills one however small it is. So the lower settings send several packets together (Saver six at a time), which adds a little delay. Measured while talking, Tor included: about 20, 35, 45 and 90 kbit/s.
- **Several people at once** are played one after the other (`core/Playout.kt`). With over a minute still waiting to be played, the next message is not played aloud but kept as a new voice note.
- **Playing**: aloud, unless the contact is muted, or the phone is on silent or vibrate or its media volume is at zero and Beeswax is not on the screen. It waits while you are in a phone call or talking.
- **Muting.** Muting one person is silent always. With **Muted** on, somebody is heard only while their own talk window or conversation is on the screen. The rule is one function, in `core/Hearing.kt`. Whatever was not heard to its end is a new voice note. Rings are not muted by either.
- **Being cut off** while holding the button, by the minute running out, the line or the microphone, buzzes and says why.

### Voice notes

- They are kept on both phones, sealed with a key from the phone's keystore, and out of backups. At the end of each press the speaker says how many packets there were and the listener answers how many it has. What is missing is sent again, and asked about at the start of the next connection, so a note cut off by a bad line becomes whole later.
- If the line drops while the button is held, keep talking: the rest is sent afterwards. The late part is not played aloud; the note is marked Unheard, as is one that stood still for over 15 seconds on the way.
- The listener says that a note has arrived only once it is safely on its disk. With less than 40 MB free, or 50 of one person's not finished, it takes no new ones; the sender keeps them and offers them again.
- **The time on a note** is when the button went down, by the speaker's clock, sent with the speech. If that is over two minutes off the listener's clock, the time it arrived is used.
- **Burning a note** removes it from both phones. If the other is off, it goes when that phone is next online.

### How much is on its way

- Three queues on a line (`core/WalkieEngine.kt`, `Outboxes`): one for voice, video and photos, one for text, one for files, so a message never waits for a file. In the first, voice goes before video, and photos last.
- Photos, videos and files go several lots at a time (`core/Pace.kt`). Each lot of 31,000 bytes is answered, and up to 200,000 bytes may be on their way on one line, 600,000 on all of them. It begins with one lot, and there are more only while the answers do not come later for it. One lot at a time was some 26 kB a second through Tor, whatever the line could carry.
- While somebody speaks, a video goes out live, or a message is on its way it is one lot again, whoever that is for. Speech begun just then waits for what had gone out before: by calculation a second or two on a good line, and some six at 10 kB a second.
- Measured between two emulators over Tor: a message about a second and a half, a photo two seconds.

### Video

- With **Video** chosen in the talk window, holding the button records picture and voice, 20 seconds at most (`video/VideoCamera.kt`, `ui/Film.kt`). The camera is open only while Photo or Video is chosen and the window can be seen.
- H.264 at 200 kbit/s, up to 480 by 360, with AAC sound: about 560 kB for 20 seconds. It is a note whose packets are pieces of the MP4 file, so resuming, burning and the red mark are the same. It is played and recorded in memory, or recorded by Android's own recorder into a file that has already been deleted, so nothing unsealed stays on the phone.
- **Live video** (`video/FilmRecorder.kt`, `core/FilmFile.kt`, `audio/FilmPlayer.kt`, `core/FilmPlayout.kt`, `ui/Live.kt`). If the other person has this one's talk window open, they see the video a moment after it is filmed, at the top of that window. The rule is `watchLive` in `core/Hearing.kt`: the talk window and not the conversation, that person not muted, no photo open, the microphone closed, no call, and nobody else speaking.
  - It is one stream and one file: an MP4 that is only ever added to, with its index at the end. What is played live is the same note that is kept. Whatever goes wrong with the live way, the rest goes as an ordinary note after the button is let go.
  - `CAN`, said on every new line, tells the other phone that this one takes live videos, and `VIDEO_LIVE` begins one. The pieces go as `NOTE_PART` and the end is a `VIDEO_OFFER`, as for any video. Older versions ignore both frames.
  - It starts with a second and a half in hand and stops to wait if that runs out. After 10 seconds with nothing new it gives up, or after standing still for 3 if speech is waiting. One not seen to its end is Unwatched.
  - A phone on which the new recorder fails twice in a row goes back to Android's own (`MediaRecorder`) until the app is started anew, and sends when the button is let go.
- **Sideways** (`core/Sideways.kt`, `ui/TopBox.kt`). The talk window stays upright however the phone is held, so while the camera is open the tilt sensor says how it is held, and a photo or video made with the phone on its side is wide and the right way up for whoever gets it. In the box at the top of the talk window a wide one fills the box, with some cut off at the top and the bottom. The box is larger for it: 8 dp from the sides instead of 20, and 36 dp higher, for which Voice, Photo and Video move down into the room above the ring until it is gone. In a group it also covers the status meanwhile; as whom one is there, if incognito, moves up into its place. With the numbers to compare on the page it only gets wider. Full screen a wide one is whole. Turning the phone in the middle of a video changes nothing.

### Photos

- With **Photo** chosen, a tap on the button takes a still on being let go (sliding off it takes none) and sends it at once. One from the phone is picked with Android's own picker, which needs no permission, and shown with a question first.
- A JPEG, 1,280 at the longest side and 400 kB at most, turned upright and written anew, so nothing the camera put in the file goes along: no time, make of phone or place. It waits up to a second for the camera to see how light it is, or a tap right after opening would give a black picture.
- What arrives must be a JPEG, of 2,600 a side at most, before it is opened. Photos that come while the talk window is open are shown at the top of it.

### Messages and files

- Notes like the others, whose packets are pieces of the text (4,000 letters at most) or of the file (10 MB at most).
- Messages go in the order they were typed, also after a restart.
- A file goes exactly as it is, with whatever is in it, which the question before sending says; for a photo or a video it adds that the place may be in it. The name that arrives is cleaned (`fileName`). Beeswax never opens a received file. Save asks Android where on the phone to put it, and that copy is out of reach of burning.
- A message or photo counts as seen only once it is on the screen whole. There is no notification for one, only the red number and a sound.

### Ringing

- Android plays the sound, as a notification of the kind "Rings", so the phone's own settings decide and the mutes in the app do not (`Ringer.kt`). 20 seconds at most; a minute between rings for whoever rings; at most one in 45 seconds and five an hour from one person make a sound on the phone being rung, and the rest only show as missed (`core/RingLimit.kt`).
- Android fixes a channel's sound when it is made, so each new sound makes a new channel, `wk_rings_<n>`. What the person allowed for Do Not Disturb and the lock screen cannot be taken along, and they are told once.

### Reaching Tor

- **The ways** (`core/tor`, `Route.kt`): all but Direct go through a bridge, using the Tor Project's lyrebird, which Tor runs as a program of its own. Changing it restarts Tor, which takes a few seconds and drops the line meanwhile.
- **Automatic** starts Direct, or what worked last. If nothing moves for 4 seconds the next two start beside it, and the last one after 10 more; the first to get through is kept and the rest are stopped. Each way is a Tor of its own with its own folder, so each keeps its first relay between runs; the public list of relays is copied from whichever folder has the newest. It remembers what worked, separately for Wi-Fi, mobile data and VPN, for 12 hours; choosing Automatic again starts afresh. It also notices when a phone that was connected moves to a network that blocks Tor.
- **No internet behind the network**, as with a router that has just started: when nothing gets through at all, what is known about the ways is dropped, and when Android says the internet is there, Direct gets the first try again. Otherwise the slowest bridges, which wait longest, would win. Before all of them are tried again there is a pause of 5 seconds, then of 15, 30, 60 and at most 120, which any change of the network ends.
- **How Tor is started** (`Tor.kt`): its port on the phone leads to onion addresses only, so no other app can browse through it; with `DormantCanceledByStartup`, or after a day without contacts it would never connect again; woken (`SIGNAL ACTIVE`) whenever a network comes, for the same reason; and with `KISTLite`, as its usual scheduler makes system calls that Android refuses, many times a second.
- **The bridges** are Tor Browser's public ones, in `Bridges.kt`. They change now and then; the file says where to get the current list.
- **Who else a bridge involves.** Whoever runs a bridge sees the phone's internet address. meek and the meeting point of Snowflake run on CDN77, a commercial network, and Snowflake also asks public STUN servers. They can see that address too, and that Tor is probably in use, but nothing of what is said, nor to whom. Automatic uses them when nothing moves on the ways before, and first when one of them is what worked last on that kind of network; Direct never does.
- **Tor going silent.** Tor makes only so many attempts at keeping an address reachable in five minutes, then waits. Several network switches in a row use them up, so `Tor.kt` (`revive`) publishes the same address again when it sees that.

### What is stored

- Everything is in the app's own storage and left out of backups. Contacts, groups, messages, cards and the vault are sealed with keys from the phone's keystore. The settings, the way that last got through to Tor and Tor's own folders are not.
- **Writing** (`SealedFiles.kt`): beside the old file and then put in its place, so a flat battery leaves one or the other. A keystore that does not answer is waited for and nothing is thrown away meanwhile; contacts are set aside, not deleted, and only when they are certainly damaged. If they have not opened after half a minute the screen says so, rather than showing nobody.
- **Pictures** (`core/Pictures.kt`, `ui/Pictures.kt`). Chosen with Android's own picker; cropped and made into a new JPEG of 256 by 256 (32 KB at most), which drops anything the camera wrote in the file. On every new line each phone says which picture it has and the other asks for it if that is new. Kept sealed, and gone when the channel is burned. Everybody gets the same picture, so two contacts who compare can tell that it is the same person.
- **Cards** (`core/Cards.kt`, `EncryptedCardStore.kt`): one's own notes and a phone number, never sent and never in a log. Each is a sealed file of its own in `walkie/cards`, and not part of a contact, whose record stays for up to a week after it was removed. They are erased when the contact or group leaves this phone, by either side or by the host's wipe; what a crash left behind goes at the next start, but only once contacts or groups have really opened. On a full phone the text stays in memory, the screen says so, and it is tried again every minute. A card that cannot be opened just now is locked, not shown empty.

### The vault

Copies, not links: what is saved stays when the message burns, its time runs out or the contact is removed, until it is deleted in the vault. The other person is not told; the questions before burning and removing say that a saved copy stays. (`core/Vault.kt`, `EncryptedVaultStore.kt`, `ui/VaultActivity.kt`)

- Sealed in `noBackupFilesDir/walkie/vault` with a key of its own from the phone's keystore. Nothing in it is ever sent, and only files can be copied out again.
- **Files** (`core/SealedFile.kt`, `core/Errands.kt`, `CopyService.kt`, `VaultProvider.kt`) are chosen in Android's own list, which hands over only what was chosen, so there is no storage permission. Only files on the phone are offered, no clouds. Each is sealed in pieces of 256 KB with a key of its own, never in memory whole, and is read back before it is said to be saved. No limit but the room on the phone, and at most 500 at once (100 before Android 11).
- The originals are never changed or deleted. Afterwards there is a reminder that they are still on the phone, and in the trash if deleted. What was saved and what was not is written down until somebody has pressed OK, also if the app ends halfway.
- Copying goes on after the vault or the app is left, also with Beeswax off (a `dataSync` service that ends with it).
- Pictures (up to 40 MB) and plain text (up to 200 KB) open inside; from other people only JPEG and text. Anything else is lent to one app that is chosen each time, after a question. It is unsealed as that app reads it, never on the disk, on a card of its own that is left out of Recents.
- With a screen lock on the phone, the fingerprint or PIN is asked for each time, whether the app lock is on or not; without one it opens unasked. It is the phone's own box. It shuts as soon as it leaves the screen, and stays open behind Android's list of files for two minutes at most.
- Leaving in the middle keeps the words and the recording. What cannot be saved, as on a full phone, is held in memory and comes back at the next opening; it is lost if the app is stopped before then.
- A voice note there is HD, 10 minutes at most. Meanwhile speech from contacts waits, and is played afterwards. Answering a call ends the note and saves it.

### Settings

Behind the three dots. The first page (`ui/SettingsActivity.kt`) has a card about privacy, then **Help**, **Look**, **Sound and video** and **About Beeswax**, each with what is set there in a few words. What can be changed is on the pages behind it (`ui/SettingsPageActivity.kt`): a row is tapped to change it, and its **i** opens what it does under it. App lock, screenshots and sound recording are kept by `ui/Guard.kt`, the rest by `Choices.kt`.

- **Help** (`ui/HelpActivity.kt`): how each thing works, in a few lines, most with a picture. The words are in `res/values/wk_help.xml`. The pictures (`drawable-xhdpi/wk_help_*.webp`) were taken of the app with invented people. When a button or what it does changes, look there too.
- **App lock**, off at first. Opening Beeswax then takes the fingerprint or the phone's own PIN, asked for by Android; so does changing the switch. It locks 30 seconds after the last screen is left, or at once if the phone goes dark. People are still heard and can still ring. It keeps out somebody holding the unlocked phone; it does not add to how things are stored. A phone whose own screen lock has been removed is not asked, or it could never be opened again.
- **Block screenshots**, on at first. With it off and the lock on, the picture among the recent apps is still hidden on Android 13 and later.
- **Block sound recording**, on at first, from Android 10 on (`Guard.protectSound`). Other apps that record what the phone plays, the phone's own screen recorder and live captions get silence from Beeswax. It goes for everything the app plays, at once, also in the middle of a word. Without it Android would let any app record it that the person has allowed to record the phone. It does nothing for a file from the vault that is opened in another app, against a microphone, against what the other person's phone does, or on a phone whose Android was changed. Before Android 10 ordinary apps cannot record another app's sound, and the switch is not shown.
- **Messages that burn themselves**: off, 1 hour, 1 day, 1 week, 30 days; off at first. A note that was heard here goes from both phones that long after it was played *to its end* (`Note.doneAt`). One said here goes from this phone that long after it arrived, and the other phone is asked (`NOTE_FADE`) to burn it that long after it has been heard there. One not heard, not delivered or not whole never goes. A message counts from when it was seen, a photo from when it was seen or opened, a file from when it was saved; nothing of somebody goes while their conversation is open. Played with the volume at zero is not heard. Turning it on asks first if some would go at once.
- **Theme** (dark at first, light, or as the phone) and **Text size** (0.85 to 1.3 times the phone's own).
- **Slide to next screen**, on at first: a thumb that moves sideways goes from one tab to the next (`ui/Slides.kt`), also from a conversation, with the keyboard up too, and from a talk window. Both stay open over their tab, as when a tab is tapped. It does not start from a button that is held to talk (`holdToTalk` marks it with `wk_held`), from the dial, from what scrolls sideways itself or from where one types, nor while one talks, searches with the keyboard or has picked messages, nor with a card or a group's page open. Into the vault it asks as the tab does.
- **Ring sound**: the app's own (`walkie/src/main/res/raw/wk_ring.m4a`), one of the phone's, or none.
- **Licences**: the programs and libraries in Beeswax, and the terms they come with.
- **Missed message** (`Chime.kt`), on at first. One second of the ring's whistle (`wk_message.wav`, cut from it at 1.6 to 2.6 s) when something typed or sent has come in whole, or speech that nobody heard, and only while Beeswax is not on the screen. It waits up to a minute for speech, a note being played, a ring, the microphone or a call to end. The phone's silent mode and Do Not Disturb silence it, the mutes in the app do not.
- **Live video**, on at first and for both ways. Off, a video is sent when the button is let go, and one of theirs is not shown before it is finished. The other phone is not told of the choice.
- **Voice quality for new contacts**: what the dial of somebody invited or joined from now on begins at.

### The look

Drawn in code in black and gold (`ui/Rings.kt`, `ui/Drawn.kt`): the full ring is an open line, red moving outward is you talking (the ring empties as the minute runs out), green moving inward is them. The marks inside follow how loud the voice is. It stands still when the phone's animations are turned off, and stops drawing when the screen is not visible. The screen stays on while somebody speaks and for five minutes after; then the phone's own timeout applies.

**The opening page** (`app/src/main/java/app/quantumfox/beeswax/Opening.kt`): the logo, one line, and the fox that sits, spins and becomes the Q of "Quantum Fox". It comes when the app was closed altogether and is opened by its icon, once for as long as the app runs: not on coming back, not from an invite, a ring or a message, and not while somebody is ringing. After a restart of the phone it comes the first time, although the connection may have begun by itself. The very first time it stays, with "Tap to continue", until it is tapped. After that it takes under three seconds, a tap ends it, and the app starts up behind it meanwhile. With the phone's animations turned off it stands still. With the app lock on, the question for the finger comes after it. The line is `bw_opening_line` in `app/src/main/res/values/bw_strings.xml`; how long each part takes stands at the end of `Opening.kt`.

Screenshots come out black. To take pictures, turn off **Block screenshots** in the settings, under Your privacy.

## The parts

| Module | What |
|---|---|
| `:core:tor` | Starts and watches Tor, publishes and dials onion addresses. Knows nothing about walkie-talkies. |
| `:walkie` | Everything else. `core/` (no Android, tested on a computer), `audio/`, `video/`, `ui/`. Depends only on `:core:tor`. |
| `:app` | The app people install: icon, name, `BeeswaxApp`, which has every screen protected by `Guard`, the opening page, and what goes into a release. |

- The app id is `app.quantumfox.beeswax`. The packages in the code are `dev.quantumfox.walkie` and `dev.quantumfox.tor`.
- The app needs `packaging.jniLibs.useLegacyPackaging = true`, or Tor and lyrebird are not there as files and cannot be run.
- The name is in `app/src/main/res/values/bw_strings.xml`, the icon in `app/src/main/res/drawable-nodpi/bw_icon.webp`, the logo in `walkie/src/main/res/drawable-nodpi/wk_logo.png`.
- The start of invite links, `beeswax://`, is in `core/Invite.kt` and in the manifest of `:walkie`. Changing it makes old and new versions unable to read each other's invites.
- AppCompat would ask Google Play services for a font of newer emoji at every start; the app's manifest takes that out.

Libraries: Tor from `org.briarproject:tor-android` (BSD), lyrebird from `org.briarproject:lyrebird-android` (BSD, with parts under GPL-3.0-or-later: `transports/meeklite` and `internal/x25519ell2`), Opus in Java from `io.github.jaredmdobson:concentus`, as Android has no Opus encoder before Android 10, ML-KEM from Bouncy Castle, and the scanner for QR codes from ZXing. Briar's ready-made controller for Tor, `onionwrapper` (GPL), is not used; `core/tor` has the small part of it that is needed. Where the licences are: [THIRD-PARTY.md](../THIRD-PARTY.md).

## Known limits

**What others can see**

- The phone's network can see that Tor is in use. The bridges hide it from ordinary filters, not from a determined censor, who can block the public bridges too. There is no way yet to type in a private one.
- How much is sent follows what you do. Somebody watching the network cannot read anything, but can see when something is being said or filmed.
- Somebody who watches the networks of both phones at once can tell by the times that they talk with each other. Tor does not protect against that.
- The other person's phone knows when yours is connected.
- **Beeswax cannot make the other person's phone forget.** Burning is a request that an unchanged Beeswax carries out. It does not reach a copy in a vault, a saved file, a picture taken of the screen, or a changed app.
- Whoever has the unlocked phone in hand has the app, unless the app lock is on.

**Phones and lines**

- Both phones have to be on, with Beeswax on, at the same time. Nothing is kept anywhere in between.
- **Battery**: the pings need the processor awake, so it costs noticeably more than an app that is woken by a server. Without a network, or without contacts, it may sleep. Off means off: Tor stops too. A quiet contact costs about 35 MB of data a day in each direction, as measured on an emulator.
- **Android's notification** cannot be hidden while it is on. It says "Beeswax is on".
- **HD** records from the plain microphone, without the phone's call processing, which may let more background noise through.
- With an older version on the other phone, what that version does not know stays marked as not arrived until it is updated.
- If the app is killed while a video is being recorded, that video is lost, and the part of it on the other phone is burned.
- There is no backup and no moving to another phone. If the phone is lost, or Beeswax uninstalled, contacts, messages and vault are gone.

**The vault**

- It does not help against somebody who knows the phone's PIN or makes its owner open it, spyware or expert tools on the phone, an original or a copy that is still somewhere else, or an app that was shown a file and kept it.
- **A file lent to another app**, if Beeswax is off: Android freezes Beeswax in the background, and with it what the other app reads from it. For a video `LendService` prevents that, with a small notification, until the other app has closed it for a minute or has read nothing for ten. Other files can stop loading; open them again, or leave Beeswax on.
- Files cannot be shared into the vault from another app's Share button.

**Size**: Tor adds about 14 MB and the bridges about 26 MB, for four kinds of processor together.

**Not tried or measured**: the speed of groups on real phones, battery, and the whole app with a screen reader. See also the [known limits of groups](GROUPS.md#known-limits).
