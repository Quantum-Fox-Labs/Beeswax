# How groups work

For developers and for whoever reviews the security. What a group is like to use, and the rest of the app, is in [WALKIE-TALKIE.md](WALKIE-TALKIE.md). File names without a path are in `walkie/src/main/java/dev/quantumfox/walkie/core/`, which has no Android in it.

Contents: [The shape](#the-shape) · [Whom to trust](#whom-to-trust) · [Frames](#frames) · [Keys and sealing](#keys-and-sealing) · [What is stored](#what-is-stored) · [The engine](#the-engine) · [Talking](#talking) · [Invites](#invites) · [Incognito](#incognito) · [Asking to connect](#asking-to-connect) · [Ending and burning](#ending-and-burning) · [Time](#time) · [Limits](#limits) · [Measured](#measured) · [Known limits](#known-limits) · [Tests](#tests)

## The shape

One phone, the host's, carries the group. There is no other server.

- **On the host's phone**: one onion address for each group, made when the first person is let in, and one ordinary paired link for each member over that address, each with a secret of its own.
- **On a member's phone**: one link to the host, and no onion address of its own for the group. A member's phone knows the group by the id of that link. Members have no line to each other.
- **Up**, from a member: the frames that contacts use for speech, notes and videos. **Down**, from the host: `GROUP_OFFER`, and then the same `NOTE_HAVE` and `NOTE_PART` as between contacts.
- A note is stored once on the host's phone, with a list of who still has to get it.
- **Order**: the host's phone gives each note a number when it posts it. All phones, the author's too, list and play by that number.

Below, "the host" is mostly the host's phone, and "a note" is anything sent: a voice, video, photo, typed message or file.

Groups run in a second `WalkieEngine`, on the same Tor. The contacts keep theirs, with their files unread and unchanged by groups. What differs for groups is behind the interface `House` (`House.kt`), which is null for contacts; `GroupHall.kt` implements it. The way from the contacts' engine to the groups is `Aside`, which only puts a frame in a channel, so the contacts never wait for a group.

| File | What |
|---|---|
| `GroupFrames.kt` | Every group frame, its parser and its builder; `cleanName`, `hereId` |
| `Groups.kt` | The records, and `GroupBook`, which saves every change before it is told |
| `House.kt` | What the engine asks about a group line, and the settings of the group engine |
| `GroupHall.kt` | The host's and the member's side: greeting, posting, delivering, ending, clearing |
| `TalkQueue.kt`, `Air.kt`, `Ahead.kt` | Whose turn it is; passing speech and video on live; what has come ahead of its note |
| `GroupTurns.kt`, `GroupVoices.kt`, `GroupTalk.kt` | Playing one at a time; who is talking |
| `GroupInvites.kt`, `Incognito.kt` | Invites between contacts, and joining under another name |
| `GroupConnects.kt`, `Handover.kt` | Asking to connect, and the sealed invite that answers it |
| `GroupDesk.kt`, `GroupView.kt`, `Notebooks.kt` | What the screens ask for and see |
| `Pace.kt` | How much is on its way at once, for contacts too |

## Whom to trust

- **The host's phone opens everything said in the group** and could keep it. There is no encryption past the host, and no proof of who wrote something. With a changed app the host could alter things or put words under somebody's name, and the others could not tell. The app says so where one joins.
- The host sees who is online and when. The others are not shown that. Nobody is told anybody's internet address.
- A member is limited in what they can do to the host's phone and to the others, and so is a host in what they can do to a member's phone: see [Limits](#limits).
- Nothing about a group goes into the log but the kind of event or the class of an exception: no name, id, address, key or number of people.

## Frames

The line itself is that of contacts (`Frames.kt`, `Link.kt`). Each frame is a 2-byte length and then AES-256-GCM of one type byte and the body, with a 16-byte tag. A sealed frame is 2,048 bytes at most, a body 2,031. The nonce is four zero bytes and an 8-byte counter from 0, one for each direction, with keys that are new for every connection.

Types 1 to 25 are the frames contacts have, 26 to 34 are for groups. A type that a version does not know is passed over.

Numbers are big-endian. Names are UTF-8 behind a 1-byte length. Every parser returns null for a body that is too short or makes no sense, and passes over extra bytes at the end, so that something can be added later. Every builder returns null for what does not fit. Neither throws.

**Names** go through `cleanName` on both sides: 40 letters and 120 bytes at most, one line, no control, format or invisible characters, no halves of a surrogate pair, not blank. The host adds " (2)" and so on to a name like one that is in use, compared after NFKC and in lower case. File names go through `fileName`: 80 letters, with an ending of 12 at most.

### On the line between two contacts

`CAN` (24) has one byte of bits, said on every new line: 1 "I take a video as it is recorded", 2 "I know groups". On a group's line 4 means that the host passes on what is said as it comes. No group frame goes to a contact before bit 2 has come on the present line. An older version reads bit 1 only.

**26 `GROUP_INVITE`**, host to contact:

| Bytes | |
|---|---|
| 16 | token, which stands for this one asking |
| 1 | 1 open, 0 taken back |
| 1 + n | name of the group; may be empty with 0, as the group may be gone by then |

It has no address and no secret in it.

**27 `GROUP_REPLY`**, both ways: token 16, step 1, and after `WAY_IN` 76 bytes more.

| Step | From | Meaning |
|---|---|---|
| 1 `HERE` | contact | It is written down here, also that it was taken back |
| 2 `NO` | contact | Declined |
| 3 `LET_ME_IN` | contact | Join was pressed |
| 4 `WAY_IN` | host | The 76 bytes of an invite, good for 24 hours |
| 5 `CLOSED` | host | No such invite, or no longer |
| 6 `FULL` | host | No place just now; the invite stays |
| 7 `NOTED` | host | `NO` or `ALREADY` is written down |
| 9 `ALREADY` | contact | In that group already, by another way; answered like a `NO` |

8 is not used. A token counts only from the contact it was made for.

### On a group's line

On every new line the member says `GROUP_HELLO`, the host answers with `CAN` (1 + 4) and `GROUP_IS`, and only then does either offer notes.

**28 `GROUP_HELLO`**, member to host: version 1, flags 1 (1 incognito, 2 takes what is said as it is said), name. Flag 2 says what the version can do and not what is set on that phone. A second one on the same line is passed over.

**29 `GROUP_IS`**, host to member, on every line and after every change, always complete:

| Bytes | |
|---|---|
| 1 | version |
| 1 | flags: 1 people may ask to connect, 2 the talk queue is on, 4 the host's phone is full, 8 "missed" follows, 16 "gone" follows |
| 2 | your number |
| 1 + n | name of the group |
| 1 | how many people |
| each | number 2, flags 1 (1 incognito, 2 host), name 1 + n |
| 8, with flag 8 | place in the order of the last message that did not wait for you |
| 1 + 2 each, with flag 16 | numbers of incognito people who are gone and of whom something still waits for you, 200 at most |

Ten names of 120 bytes come to about 1,400 bytes. One in which a number stands twice is refused. So is one in which one's own number is missing, is the host's, or has changed, and then no notes go over that line. A version of 1 or higher is accepted.

**30 `GROUP_OFFER`**, host to member: "do you have this?"

| Bytes | |
|---|---|
| 8 | id of the note on this line |
| 1 | kind: 1 voice, 2 video, 3 photo, 4 text, 5 file |
| 1 | quality |
| 4 | packets in all |
| 8 | ms since the button went down |
| 8 | ms since the host posted it |
| 4 | length in ms, 60,000 at most |
| 8 | size of a file, 10 MB at most in the frame; the hall holds to 3 MB |
| 8 | place in the order |
| 2 | number of the author |
| 1 + n | name of the author |
| 2 + n | name of the file |

Both ages are taken as between 0 and 365 days. There are two of them because they serve two things: the first is the time that is shown, the second decides whether it is still new enough to be played. Answered with `NOTE_HAVE`. The author gets one as well, under the id they gave the note, so that they learn its place; they answer that they have all of it.

**31 `GROUP_TALKING`**, host to member: the numbers of those who are speaking, 2 bytes each, in the order they began; nothing for nobody. Not saved and not answered. Nobody is told of their own speaking. A phone forgets it when the line goes, or after 75 seconds.

**32 `GROUP_ASK`**, both ways by way of the host: id 8, step 1, number 2, rest. The number is the other one's: from the asker, whom they ask; the host puts in who it is from as it passes it on.

| Step | Rest |
|---|---|
| 1 `ASK` | 1,249 bytes: one-time P-256 point 65, one-time ML-KEM-768 key 1,184 |
| 2 `ALLOW` | 1,245 bytes: point 65, ML-KEM box 1,088, the sealed invite 76, tag 16 |
| 3 `NO` | |
| 4 `NOT_POSSIBLE` | |
| 5 `GOT_IT` | |

**33 `GROUP_OUT`**, host to member: 1 removed, 2 the group has ended. Answered with `BURNED`.

**34 `GROUP_LIVE`**: step 1, id of the note 8, rest. The id is the one `GROUP_OFFER` uses afterwards. No name and no time.

| Step | From | Rest |
|---|---|---|
| 1 begun | host | kind 1, quality 1, author 2, film format 1 |
| 2 pieces | host | number of the first 4, answer wanted 1, then for each length 2 and bytes |
| 3 whole | host | how many there are 4 |
| 4 cut | host | no more for now |
| 5 gone | host | burned, or its author is out |
| 6 have | member | how many are here 4; for a video only |

### Contact frames on a group's line

- `VOICE_START` is id 8 and quality 1. Between contacts it has the speaker's clock as well; on a group's line it does not, as the error of a phone's clock would tie the lines of an incognito member together.
- `NOTE_HAVE` has -1 for "gone, or not wanted", as between contacts, and -2 for "not now, ask again later", which there is on group lines only.
- `NOTE_BURN` from the author burns the note for everybody. From anybody else it only takes that member off the list of those who are to get it. Both are answered with -1.
- `BURN` from the host is "removed and wiped", from a member "I am leaving". Answered with `BURNED`.
- `PICTURE_IS`, `PICTURE_WANT` and `PICTURE_PART` are about the picture of the group, never of a person. The host says on every new line, and after every change, which one there is or that there is none, and a member asks for it if it is another than the one here. Versions before December 28, 2026 pass over all three. While the host's phone cannot open its pictures it says nothing of them, or everybody would throw theirs away.
- A `PING` of nine bytes, 0 and a number of 8, is a question: its `PONG` shows that everything said before it was heard.

What is allowed (`permitted` in `GroupFrames.kt`); everything else on a group's line is ignored:

| | |
|---|---|
| Both ways | `PING`, `PONG`, `NOTE_HAVE`, `NOTE_PART`, `NOTE_BURN`, `BURN`, `BURNED`, `GROUP_ASK`, `GROUP_LIVE` |
| From the host only | `CAN`, `CALL_AGAIN`, `GROUP_IS`, `GROUP_OFFER`, `GROUP_TALKING`, `GROUP_OUT`, `PICTURE_IS`, `PICTURE_PART` |
| From a member only | `GROUP_HELLO`, `PICTURE_WANT`, `VOICE_START`, `VOICE`, `VOICE_END`, `VIDEO_LIVE`, and the offers of contacts (`NOTE_OFFER`, `VIDEO_OFFER`, `PHOTO_OFFER`, `TEXT_OFFER`, `FILE_OFFER`) |
| Never | `RING`, `RING_ANSWER`, `NOTE_FADE`, `GROUP_INVITE`, `GROUP_REPLY` |

### Links

`beeswax://group/` and then the 76 bytes in base64url and `.2`. The bytes are those of any invite (`Invite.kt`):

| Bytes | |
|---|---|
| 1 | version, 1 |
| 35 | onion address |
| 32 | secret |
| 4 | when it ends, in seconds since 1970 |
| 4 | the first bytes of SHA-256 of all that |

It is for one person, once, within 24 hours, and has no name in it. A group link without `.2` is refused. The contacts' `beeswax://join/` and this one turn each other away.

## Keys and sealing

**Each member's link** has 32 random bytes of its own, which the first meeting replaces, as between contacts (`Handshake.kt`). Every connection has a fresh P-256 pair and a fresh ML-KEM-768 pair, and gets fresh AES-GCM keys from them and from the shared key. Group links are post-quantum from the first moment on both sides, so the older opening `QFW1` is refused on them. Nothing of a group comes from the key of a pair of contacts.

**The handshake**, for both:

1. The caller says "QFW2", a P-256 point of 65 bytes and a proof of 32, an HMAC with a key made from the shared one.
2. Whoever answers says a point of 65, an ML-KEM public key of 1,184 and a proof of 32.
3. The caller says the ML-KEM box of 1,088 and a proof of 32.

Keys are HMAC-SHA-256 of `qfox walkie <1 or 2> <label>` and a byte 1. The first root is an HMAC with the shared key over the P-256 secret and SHA-256 of everything said; the second mixes in the ML-KEM secret on top of it. On the first meeting the caller writes the new shared key down before its last proof goes out, and keeps the old one until the first frame opens. Whoever answers writes it down once that proof has been checked, before anything else is said.

**One address, several secrets.** `Handshake.answer` takes a list of keys, tries every one of them against the proof of the opening before it looks which fits, and says which it was. If none fits, the caller is refused. A way in works once, because the first through the door changes the key and the second no longer fits when the engine looks again.

**No key is shared by the group.** When somebody is removed their key is no longer accepted and nothing is sent to them, so nothing has to change for the others. They still know the address: they cannot get in, but can tell whether the host's phone is on.

**Ids of notes.** What the other end names is never taken as it is. It is filed under `hereId`: the first 8 bytes of SHA-256 of the text `qfox group note`, the id of the link and the id on the line, both in hexadecimal. The id of a link is random and never sent, so nobody can aim an id at a note of another group and have it taken for one that is here already. The id on the line is kept beside it for the answers. An offer and a `VOICE_START` never use an id directly. `NOTE_HAVE` and `NOTE_BURN` look first for a note of that very group by its own id, then for `hereId`, and each is checked: a note is served only to somebody who is on its list, so a member cannot fetch what was said before they came by knowing its id.

**The answer to "ask to connect"** is sealed past the host; see [Asking to connect](#asking-to-connect).

## What is stored

In `noBackupFilesDir/walkie/groups/`, which is left out of backups:

- `groups`: one file with groups, people, links, invites and questions together, so that none of these can say something the others do not. Sealed with the keystore key `walkie-groups` (AES-256-GCM, the 12-byte IV in front), written beside the old one and then put in its place, synced, and read back. It is set aside, not deleted, and only when it is certainly damaged. One of a later version is left alone and never overwritten, and the screen says so.
- `notes/`: the notes, as those of contacts are stored but under the key `walkie-group-notes`. Each file has its name bound in, so files cannot be swapped.
- `pictures/`: what each group looks like, one file each, under the key `walkie-group-pictures`. It goes when the messages do: when the group is wiped or deleted here, and not when it has only ended.

One's own notes about a group are a card of their own (`Cards.kt`), are never sent, and go with the group.

The file is JSON:

- `v` (1), and `me`, one's own name in groups.
- `groups`: `id`, `name`, `hosting`, `address`, `onionKey`, `myNumber` (0 until told; the host is 1), `incognito`, `mayAsk`, `queue`, `muted`, `state` (`IN`, `OUT`, `ENDED`, `WIPED`), `nextNumber`, `people` (`number`, `name`, `incognito`, `state` of `COMING`, `IN`, `OUT`, `since`, `host`, `missed`), `cameBy` (the first 8 bytes of SHA-256 of the secret of the way in), and when they are needed `missed`, `masked` (incognito people who are gone, 200 at most), `refusedAt`, `quality`.
- `links`: a contact's record with `group`, `number`, `parting` (0 no, 1 removed, 2 ended, 3 wiped or left) and `partingAt`.
- `invitesOut`: `token`, `groupId`, `contactId`, `state` (`UNSENT`, `WAITING`, `LETTING_IN`, `DECLINED`, `DONE`, `TAKEN_BACK`), `linkId`, `number`.
- `invitesIn`: `token`, `contactId`, `groupName`, `at`, `state` (`HERE`, `JOINING`, `DECLINED`, `OVER`), `name`, `incognito`, `linkId`, `news` (why it came to nothing, or not yet), `seen`, `way`, `good`, `there`.
- `asks`: `id`, `groupId`, `from`, `to`, `state` (`TO_ASK`, `ASKED`, `TO_ALLOW`, `TO_REFUSE`, `DONE`, `ALLOWING`, `NOT_POSSIBLE`, `CLOSED`), `at`, `privateKeys`, `publicKeys`, `sealedAnswer`, `contactId`, `name`, `seen`, `met`, `said`.
- `leftOver`: ids of groups that are written down nowhere else any more and whose messages still have to go.

Fields that this version does not know are kept and written back, but not those of links: whoever adds one there has to raise the version. A state that a version does not know makes the file unreadable to it, and it then leaves the file alone.

A note has, when it is of a group: `author`, `from` (their name then), `seq` (its place), `wire` (its id on the line), `owed` (the numbers of those who still have to get it, or, once it is burned, to be told), `postedAt`. On the host's phone a member's note lies under the id of the *link* until it is posted, and then under that of the *group*. What lies under the id of a link is never shown, counted or played.

### The order of writing

So that a phone may die at any moment, and nothing is lost or there twice:

1. A member's note: first the sound, then the note, both synced. Only then `NOTE_HAVE` to the member.
2. Posting is one lasting write, with group, author, place and who is to get it. Then the offers go out.
3. At a start whole notes under a link's id are posted, oldest first; those of somebody who is out are deleted. Who is not in is struck from every list.
4. If "delivered" was not written down, there is one more offer and one more "I have it".
5. Joining: the person and their link in one write, then `WAY_IN`. A person is `COMING` until their first `GROUP_HELLO`: they hold a place and are not shown. The name is fixed at that moment.
6. Ending: first the records say that it is over, then the messages go, then the other phone hears of it. Everything after the first is done again at each start.

A place in the order is the larger of the last one plus one and the host's clock in ms. The last one is read from the notes at the start, with the markers of burned ones. If a note cannot be given its place because it cannot be saved, everything after it in that group waits too, or the order would be wrong. It is tried again every half minute, and the host's phone is said to be full meanwhile.

A phone that goes back to a version without groups does not look at the folder, and its contacts are as they were.

## The engine

**Answering.** A `Reception` is one onion address and those who may call it. A contact's has one guest, a group's one for each link. It is open while the group has at least one link. Whoever has several unfinished calls at the door loses the oldest first when others are waiting too, so one guest cannot keep out the rest.

**Settings of the group engine** (contacts in brackets): a ping every 20 seconds (5), dead after 70 seconds of silence (25), 24 doors (6), up to 5 minutes between calls (2), at most 100 threads that wait for a line, and people are told of what happened to them for 30 days (7). Speech from a member goes in full frames, 16 to a lot.

**What goes wrong stays small.** On every line, of groups and of contacts, an exception while a frame is handled closes that one line and is logged by its class. A bad frame of one member never closes the line of another, and never the app.

**Calling back.** After a line has dropped, up to 10 seconds by chance are added before a member calls again, or all of them would come at once; opening the app cuts that short. When the host moves to another network it asks its members one by one to call again, 400 ms apart.

**A host who is away.** Looking somebody up afresh makes Tor drop calls that are on their way and change relays it means to keep (see WALKIE-TALKIE.md). Once a host has been gone for an hour there is one such look every 30 minutes instead of every 5; the calls go on. It is quick again when the app is opened, the network changes, or the line has just been there. If the host has a new place in Tor and nobody opens the app, it can take some 30 minutes until a phone finds it. Contacts do not wait for a call to a host who has been gone that long, nor for one that has gone on for 45 seconds.

**Sending.** Each line has queues of its own for voices, for photos and videos, for texts and for files, so a message never waits for a file. Voices and texts go in their order. A lot is 31,000 bytes at most, or 16 frames, and is answered. Voices and texts have one lot on its way; photos, videos and files have several (`Pace.kt`):

- up to 200,000 bytes unanswered on one line and 600,000 on all lines of the host together, but each line always has its one lot, so a slow phone holds up nobody;
- it begins with one, has one more when an answer comes within 1.25 times the best so far and 200 ms, and one less when it takes more than twice as long and 200 ms. The best is taken only from what went out with nothing else under way on any line;
- what has not been answered within 10 seconds no longer counts against the others, so nobody can keep them back by saying nothing;
- while a contact's speech goes out, only two lots are on their way on all group lines together, and the others look again every 200 ms.

The sound of what is being sent is in memory once for all lines, 24 MB at most.

**"Not now"** (-2) is said when the host's phone is full, when a member is over a limit, and when something could not be saved. It is asked again after 1, 1, 2, 4, 8 and then 15 minutes, and begins anew within a minute when something of that sort is taken or the host says that there is room. It counts once for each offer on a line, and any answer about a note counts only while that note stands offered there.

**A start.** No group line begins before the group's notes have been opened. If the file of the groups is of a later version, the group engine does not start; the contacts are started before and do not wait for it.

## Talking

### The talk queue

On the host's phone (`TalkQueue.kt`), told the time from outside, with ids only in it. It is for voices, and for videos that come in as they are filmed. Texts, photos, files and videos that come in some other way are posted when they are whole.

- A place is taken when `VOICE_START` or `VIDEO_LIVE` reaches the host, or when the host presses the button. Pressing is never refused.
- **On** (as a group begins): a note is posted once it is whole and every place before it is over. A place is over when its note was posted or dropped, after 10 seconds with nothing new, when its line goes, 75 seconds after it began, or 45 for a video. A note that becomes whole later comes in at the end.
- **Off**: whatever is whole first is posted first. Phones still play one at a time.
- Each person has one open place of each kind; beginning again ends the one before.
- The hard end after 75 seconds is there because a changed app could otherwise send a packet every 9 seconds and hold up everybody for hours.
- Switching it off gives all that is whole its place, in the order it was begun.

**Who gets a note**: everybody who was in when it was *begun* and is in when it is posted. Whoever joins in the middle of a speech does not get it. This is only in memory: after a restart of the host's phone in between they do.

### Live

The host's phone passes on what somebody says or films while the button is still held (`Air.kt`). It is only a quicker view. The note is stored, posted, offered, answered and made good as without it, and when anything goes wrong with the live way that is what is left.

- One goes out in each group: the first place that is not over. The next one goes out from its beginning once that is finished.
- It goes to those who were there when it was begun, whose line is up and whose version can. Never to the author, and to nobody twice. Whoever comes in the middle gets nothing of it live.
- Whoever cannot be told the next of it, because their line is full or new, gets no more live, only that it is over, and the rest with the note. So nobody holds up anybody.
- **Speech** begins with the fifth packet, so a button only brushed is never heard. It is not answered. No more than 3 seconds of it goes out ahead of the clock, 1 while a contact is heard or spoken to, so that a minute that had to wait does not fill the connection.
- **Videos** of our own recorder go to three people at most over all groups, those first whose last one is longest ago, and to nobody while this phone speaks or films with a contact or hears one. At most 40 pieces are on their way to one person unanswered, 4 while somebody's speech is live in any group; every fourth asks for an answer, and after 10 seconds without one that person gets the rest with the note.
- While anybody is passed something live, photos, videos and files in groups go in two lots in all.
- **On the others' phones** what comes ahead of its note is in memory only (`Ahead.kt`): the last two, for five minutes. When `GROUP_OFFER` comes the note is filled with it, and the usual answer says how much is there. So there is never half a note without a place in the book.
- An older member gets no new frame and has everything once it is whole; what they say goes out live to the others all the same. With an older host nothing is live.

### Playing

Voices of groups have a loudspeaker thread of their own (`audio/GroupPlayer.kt`), so a long group voice cannot fill up the line in which contacts wait. `GroupVoices.kt` decides, around `GroupTurns.kt`.

- By itself a voice plays if it was posted less than 2 minutes ago, by the host's own reckoning of "how long ago" and the clock that runs since this phone was started; no clock of any phone is compared with another. It must be of a group that is not muted, and be where a contact would be heard too. What was there when the app started is never played by itself.
- One at a time. After 5 minutes in line it is left as a new message. Of one person 4 minutes of voices wait in line at most.
- **Contacts go first.** A contact in the middle of speaking is never held back; one who begins waits for the group's voice that is playing and for no other. A contact's live video cuts it off. During a call, and while one's own microphone is open, it holds back and goes on afterwards.
- It is written down as heard at its end, so an app that dies in the middle finds it unheard. With the volume at zero it stays unheard. One that broke off goes on from a second before that.
- A packet of more than 60 ms is not played: ours are all 60 ms, and the length of a voice is told by their number.
- The sound of a message comes only once it is certain that the voice will not play.
- A video plays by itself in the same line, at the top of the talk window while that is open, and begins with 2.5 seconds in hand.

### Who is talking

What the screens show follows from `GROUP_TALKING` (`GroupTalk.kt`). Somebody who has let go stays for 3 seconds, or 15 once their voice is offered, and goes when it can be played, was burned, or they or the line are gone. The host's phone says that somebody has finished before it posts what they said. "Yours comes next" counts those of whom this phone knows that they began earlier and may not be posted yet.

A voice that waits at the host behind another is not offered until its turn, so its author's sign goes after 3 seconds and the voice comes later without one.

"Let go to listen" stands on the button only while it is so as far as that phone can know: the host passes on live, the line takes it, and nobody who began earlier is still at it. A member's phone is not told whether anybody hears it live.

### Quality

`GroupRecord.quality` is what a member has chosen for how they sound to the group. HD goes out as High with more than 6 people, as the host's phone could not carry it to all. Whoever is incognito always goes out as Standard.

## Invites

Behind it is `GroupInvites.kt`. What contacts say is put in line there, 64 frames of each at most, and heeded on the groups' thread.

**An invite from the host to a contact** has three steps, so that it can wait for as long as it likes, costs no place and gives nobody the address who does not want in:

1. The host says `GROUP_INVITE` with a token and the name of the group. The contact answers `HERE`.
2. On "Join" the contact says `LET_ME_IN`. Only now does the host make an address, if there is none, and a secret, and says `WAY_IN`.
3. The contact calls that address, and is in with the first `GROUP_HELLO`.

What there is to say is worked out from the records each time, and said on every new line, after every change, and every 5 minutes on a line that stays, until the next step has come. Nothing is answered that is not saved. Several can be asked at once, also more than there is room for: whoever joins first gets in.

- A way in holds a place for 24 hours. The host gives the same one again while it is good, and another only when it is worth nothing any more. If it lapses, the contact's phone says `LET_ME_IN` once more. A contact is given 20 ways in a day at most and heeded 60 times.
- Somebody who came through the door and never said who they are lapses an hour after the 24.
- **Somebody who seems to be in and asks again.** `LET_ME_IN` from somebody who is in by that invite is passed over while their line is up and in the first five minutes. After that they never heard that they were in, so they are put out and let in once more under a new number.
- **A way in to a group one is in already** looks the same as being asked in after a removal: same address, another secret. So the contact's phone asks the host on the old line, with a `PING` of nine bytes, which cannot overtake "you are out". An answer means `ALREADY`. Without a line to the host it waits. Whoever is incognito does otherwise; see below.
- A contact who is removed takes their open invites with them, and any way in that was not used. Being in the group stays.
- The host's records say which contact is which member in one place only, `number` in `invitesOut`, so that nobody is asked twice; never for somebody incognito.

**A one-time link** is for somebody who is no contact. The host's phone makes one at a time for each group. It can be taken back while nobody has used it. The host does not see which contact came by it, as seeing that would give away somebody incognito.

Whoever is in a group can join it a second time by another link, and is then two people in it. The app asks first; it cannot refuse, as they may have been removed without having heard so.

## Incognito

Whoever joins, by invite or by link, does so as themselves or incognito: under a name for that group only, made up (`Incognito.kt`) or typed. It holds for as long as they are in.

**What the others get** is that name and the mark, and nothing else: not the name in groups, the picture, whose contact they are, their settings or their clock. That they are incognito they do see.

**What the host gets** is the same, and the host's app neither says who it is nor keeps a note of it. When an incognito member says who they are, their invite loses its token and its contact in the same write, and goes within half a minute. But the host can work it out: whoever was asked and said yes, and then one incognito came in. So can whoever gave them a link.

**What goes out from an incognito phone**, so that nothing of it is theirs alone:

- `VOICE_START` without a clock, always Standard, times only as "so long ago".
- Ids of notes and the starting number of pings by chance, also when the same photo goes to a contact and to the group. Keys and paths through Tor are new for each link.
- Photos are written anew without what the camera put in. Films are made by our own recorder, which writes no dates, whatever "Live video" is set to, or each film would tell how that is set. Where a phone cannot use it, Android's recorder puts the time and the version of Android in the film, and `withoutDates` takes both out.
- A file goes as it is, with its name and what is in it. The app says so before it is sent.
- Connecting with one of the others, by asking or by allowing, tells that person who it is. The app says that first; see [Asking to connect](#asking-to-connect).

**In, and never heard so.** An incognito member's phone that has been through the door does not give that way in up by the clock alone, but keeps both keys, so that it comes in as the same person whenever the two phones meet; the host has no way to know whose old entry it would be. If the host turns it away it asks again: by an invite at once, by a link not at all. After a day of being turned away the way in goes. If nobody else is in the group, nobody answers at that address who could turn anybody away, so after a day and an hour `LET_ME_IN` is said again, and a new `WAY_IN` takes the place of the old. A `CLOSED` is believed only when it is still said more than a day later, on a contact line that has stayed for an hour in which the group's line could have come up. With a link there is nobody to ask, and it goes after 30 days.

**Asked by a contact into a group they are in already.** Whoever asks need not be the host: any member could offer the address to a contact to see whether they are in there. So an incognito phone does not say `ALREADY`, but what somebody new would say, and when they would. It says `LET_ME_IN`, calls with the way in it gets (`WalkieEngine.knock`), goes through the handshake to the end so that the way in is used up, and then hangs up, as a phone that went off at the door. It has a path through Tor of its own, and there is no `PING` on the group's line. Its owner is told that they are in already. The same happens when the host asks. A test plays one script to somebody new and to a member and compares every word.

What this does not hide: afterwards nobody new is in the group. See [Known limits](#known-limits).

**Numbers of those who are gone.** The mark has to stay beside messages of somebody incognito who is out. Whoever was away while they came and went hears of it by flag 16 of `GROUP_IS`.

## Asking to connect

Two members can become contacts, apart from the group. The host's phone passes the question and the answer on, and can open neither what is in the answer nor what the two say afterwards. `GroupConnects.kt` has it for all three phones; the host can be one of the two.

1. The asker makes a one-time P-256 pair and a one-time ML-KEM-768 pair. The private halves are in the sealed file until it is answered, about 7 days at most. `ASK` carries the public ones.
2. Whoever allows makes an ordinary invite for a contact, with an address of its own, good for 7 days, and seals its 76 bytes (`Handover.kt`) with a fresh P-256 pair and a fresh ML-KEM box:
   - bound in ("said"): the label `qfox walkie ask 1`, the id of the question 8, the asker's number 4, the allower's number 4, the asker's 1,249 bytes, the allower's point 65;
   - first = HMAC(label, P-256 secret + SHA-256(said));
   - root = HMAC(first, ML-KEM secret + SHA-256(said + ML-KEM box));
   - key = HMAC(root, label + byte 1), for AES-256-GCM with a zero nonce. The key is used exactly once: the answer is stored and sent again as it is, never sealed twice.
3. The asker's phone opens it, makes the contact, and says `GOT_IT`.

**A host with a changed app can get in between** by swapping the keys. The app cannot see that. Comparing the twenty numbers shows it, and for such a contact the card says to do so in person or in a phone call, and not in the group.

Rules:

- What there is to say follows from the records, and is said on every new line and every 5 minutes on one that stays.
- **A no** goes as far as the host's phone, which says nothing. The question stays there as an open one for its 7 days and counts as one, or the asker could tell by the place that became free. A test compares every word with that of silence. What the host turns down, it does not answer either.
- A question is known by its group and its id together, and one with an id from another group is answered like one nobody has heard of. Otherwise somebody could ask the same in two groups and learn that a name in one and somebody incognito in the other are the same phone.
- One question allows one contact. An answer cannot claim more than 7 days.
- If two ask each other, the second is taken as a yes to the first. One contact each.
- The contact on either side carries the id of the question (`ask`) and the name of the group (`through`), and is saved before the question is moved on. By that a phone that died knows how far it had come, and a contact that nobody will call goes.
- When it can no longer be (the asker is out, the group ends, it has lapsed, the answer cannot be opened), the host tells whoever allowed it (`NOT_POSSIBLE`), and the contact that waited there goes. An answer that may have arrived stays until the invite runs out, for the two can meet without the group.
- The host can switch asking off. What nobody has answered goes on all phones; what has an answer still arrives.
- The 7 days count for the asker from when the host's phone has said that it has the question, so the keys are there for as long as the host keeps it.
- The app does not notice that two people are contacts by another way already. To say so would be to tell what incognito hides. They are then in Contacts twice, and both work.
- For somebody incognito this ends it towards that contact, who gets the picture and sees that this contact and that name are one person. The app says so before asking and before allowing. The name from the group is the name of the contact, on both sides.

## Ending and burning

| | Host's phone says | Member's phone does |
|---|---|---|
| **Remove** | `GROUP_OUT` 1 | keeps what was said, and can send nothing more |
| **Remove and wipe** | `BURN` | deletes the group's messages and its own notes about it |
| **End the group** | `GROUP_OUT` 2 to all | keeps what was said |
| **Leave** | | says `BURN`; keeps or deletes the messages here as chosen |

- They work without a network and hold as soon as they are written down. The member answers `BURNED`; that is said once, as the link is then gone there. It goes out before everything else, and the line stays 5 seconds for it. If it is lost all the same, the host cannot know, and the screen says "No answer yet" and never "not told".
- The host tells for 30 days, and keeps the address that long after an end. Whoever stays away for longer never hears of it. Their phone is turned away, and the group stays there until they leave it themselves.
- **Removed**: that person is out and their link is parting in one write; they are struck from every list, their places in the queue and their questions go, what they had not finished is deleted, and what was waiting is not said. What had left the host's phone for the network cannot be called back; what still waits on the phone is thrown away.
- **Left**: what the host has whole is still said, at once. If that cannot be written down there is no answer, and they say it again on the next line. The host answers no more after that; their phone stops calling once it has been turned away for a day without a break.
- **The end of a group**: what is whole on the host's phone gets its place first. While something cannot be saved, the group does not end.
- A wipe takes also what somebody meant to keep on leaving. If both end it at the same moment, the member answers the host's word.
- Asked in again after a removal: the old link and the new one live side by side, so a wipe that still waits reaches them all the same. The new one is another conversation and another number. The check for "used before" is on address *and* secret.

**Burning one note.** The author and the host can burn it for everybody. A marker with the bare id stays for those who are still to be told, 30 days at most. Everybody else can remove it from their own phone; nobody is told, and the bare id stays there for a while, as the host may offer it once more. What is burned is told before the last word on a line, however it ends.

**Messages that burn themselves** go from this phone only when they are of a group: nothing is sent, and never while the note is still owed to somebody, not delivered, or not whole.

**What does not wait for ever**: a message for a member who is away 14 days, a burn marker or the news of a removal 30 days, a link that nobody used 24 hours, what is written while waiting to be let in as long as the way in. Whoever missed messages is told so by flag 8 of `GROUP_IS`, and a line stands in the conversation at that place.

## Time

Most of these limits count days, and the clock of a phone can be wrong: after a flat battery by years, until the network sets it.

- Nobody is given up, after 14 days or 30, before this phone has had a network for an hour, counted by the clock that never goes back (`SystemClock.elapsedRealtime`). It may have been the host's phone that was away, and then whoever calls gets what waits. On a phone where the app never runs for an hour at a time nothing is given up. A way in that nobody used lapses at once.
- No date is put right before that hour is over. What is dated while the clock is behind after a start is dated anew when the clock jumps by more than an hour within that first hour.
- What began "in the future", because the clock was ahead, begins anew when that is seen.
- If the clock jumps ahead while the phone is on and has had its hour, that cannot be told from time that has passed, and what waits is given up.
- Because of the hour a host may offer something much older than 14 days. A member's phone therefore counts the days of a half message from when it was last offered or grew, and keeps the bare id of what it removed until the host has been on the line for an hour.
- No question to connect lapses while the clock was put right and Tor has yet to confirm it.

## Limits

People and groups: 10 people with the host; 3 groups hosted and 10 joined. Files 3 MB, texts 4,000 letters, voices a minute, videos 20 seconds.

What is over a limit is answered with "not now" and waits, without a word why. The counts begin anew when that phone starts again.

| | One member, on the host's phone | The host, on a member's phone |
|---|---|---|
| Unfinished at once | 8 | 50 |
| New in a minute | 20 | 200 |
| New in a day | 500 | 5,000 |
| Bytes in a day | 300 MB | 1 GB |

- The oldest unfinished voice or video whose length nobody has said makes room when a member is at 8.
- The first to say how large a message is decides; another size later is refused.
- 300 times a day a member can have something sent that they were sent before, and 300 times something half there is read back from the disk. All that one dropped line can lose counts as one, some 200 kB. After that a note is only offered again, once a minute.
- `GROUP_IS` is heeded 30 times a minute at once, and after that only the last of it every 3 seconds.
- The picture of a group: 32 KB, and 20 times an hour to or from one phone, however often its line is new.
- Asking to connect: 3 open questions for each member in a group, the same person once in 7 days; the host takes 30 new questions a day from each line, and keeps 3 that came to nothing between the same two.
- Invites: 20 waiting from one contact.
- With less than 100 MB free a phone takes nothing more from groups; contacts can still send down to 40 MB. So a group never takes the last room.

## Measured

Over Tor. The host was an Android emulator with its screen off. The others were made up on a laptop (`GroupLoadTest`), each with an engine and a path of its own, but all behind one Tor and one connection to the internet. No real phone, no mobile data, no battery. Each line was measured once or a few times, and Tor differs from minute to minute.

Ten people, in seconds from letting go or sending. "Told" is when the author's phone hears that the host has it; then the first, the middle and the last of the others.

| What | Told | First | Middle | Last |
|---|---|---|---|---|
| Text | 1.1 to 1.5 | 1.7 to 2.0 | 2.0 to 2.5 | 2.2 to 3.6 |
| Voice of 10 s, not live | 0.6 to 1.3 | 1.4 to 1.7 | 1.8 to 3.0 | 2.4 to 4.1 |
| Photo of 250 kB | 7 | 11 | 30 | 33 |
| Video of 20 s, 560 kB | 1 | 21 | 39 | 45 |
| File of 3 MB | 44 | 145 | 293 | 308 |

With one lot at a time instead of several (see [Sending](#the-engine)) the photo took 10, 22, 24 and 30 seconds, the video 1, 26, 27 and 41, and the file 117, 301, 329 and 384.

- **Live**, with three phones: speech is heard 1.1 to 1.9 s after the button is pressed (1.0 to 1.1 between two contacts), with 0 to 5 gaps in 8 to 15 s of it, the longest 0.48 s. A video is seen 4.0 to 4.7 s after filming began. By calculation, whoever is not among the three sees a video of 20 seconds about 8 s after it was made with five people, and 35 s with ten.
- **Three who begin at once** and speak for 6 s, not live: heard one after the other, by the middle one after 2.1, 4.9 and 5.6 s. A voice in the middle of the 3 MB file: middle 4.5, last 5.1 s.
- **Joining** by a one-time link takes 4 to 7 s, nine at the same moment 6 to 15 s. By an invite 9 to 17 s, and up to 20 for the first one, for whom the address is made.
- **Asking to connect**: 17 s from Allow until the two are connected.
- **Coming back**: the host's app stopped for 100 s, all back 24 s after it was started again; in another try with three phones 40 s. The host without a network for 45 s, all back 9 s after it returned. That a host is gone is noticed after a good minute, or at once if its phone can still say so.
- **Upload of the host with nine others**: about 0.2 MB for 10 s of speech, 8 MB for the photo and the video together, 26 to 28 MB for the 3 MB file. By calculation 35 to 39 kB/s for one speaker in Standard and 90 to 101 in HD, which is why HD stops at six.
- **A quiet day**: about 9 MB in each direction for each of the others, some 85 MB with ten people. A contact's line costs about 35 MB a day, as it pings four times as often. The host used 1.5 % of one core.
- **What sets the speed is Tor.** Tor alone on one phone, sending random bytes to eight at once, carried 100 to 125 kB/s in all and some 75 to one; the app gets 95 and 70. Every member has a path of their own, but all of them leave the phone through the same one or two first relays. Two Tors side by side carried 145 to 170 kB/s. That is not used: it takes a second program's memory and battery, and lets another first relay see that this phone uses Tor.

## Known limits

**The host**

- The host can read, keep, alter and invent. See [Whom to trust](#whom-to-trust). `GROUP_HELLO` has a version byte, so that a key for each member could be added later.
- While the host's phone is off the group stands still. If it is lost, the group is gone; it cannot be handed to another phone.
- Whoever was removed can still tell whether the host's phone is on. The address does not change.
- The host cannot see that a phone was lost: it stays on the list until the host removes it.
- Some 85 MB a day with ten people, plus battery nobody has measured.

**Remove and wipe is a request** that the other phone carries out. It does not reach the vault, files saved elsewhere, screenshots, a changed app, or a phone that stays off for more than 30 days.

**Incognito** hides somebody from the other members and not from the host. To anybody, a voice, a face, the way of writing, a file, the size and look of a video, or when somebody writes can give them away. Whoever asks an incognito member into the group they are in is told nothing, but can see that nobody new comes in afterwards.

**What traffic and timing can give away.** Frames are encrypted, but not padded to one size, and there is no made-up traffic:

- The phone's network can see that Tor is in use, and from the amounts when somebody speaks, films or sends something large. Within one quality all packets of speech have one size, so the sizes say nothing about the words.
- Whoever can watch the network of the host's phone sees much more traffic going out than coming in when a member speaks, and from the pings roughly how many lines there are.
- The host's phone has the line of a contact and that of a group member side by side. If both come and go at the same moments, or stall at the same moments while somebody speaks live, they are probably the same phone. The app does not compare them and keeps no such times, but a changed one could. The same holds for anybody who can watch the networks of both ends, against which Tor does not protect.
- Tor's onion services, and somebody who knows the address of a group, can tell when the host's phone is on.
- The host sees when each member's line is up. Members see when somebody speaks, by number, and nothing about who is online.

**Asking to connect**

- The host's phone knows that these two connect, and knows of a no, though its screen shows neither.
- Whoever asked is not told of a no, but can draw a conclusion after 7 days.
- An Allow can come to nothing: on the last day, if the asker's phone is off until it is over, or if the host switches asking off while the allowing phone has no line. The waiting contact then goes without a word.
- An answer that arrives in the moment before a phone has opened its contacts after a start is passed over, and said again after 5 minutes.

**Not as good as between two contacts**

- A slow video can hold up the next speaker for 45 seconds, and with five people or more not everybody sees it live, so an answer may be heard before what it is about has been seen.
- Speech begun in the middle of a photo or a file can be some seconds late.
- Whoever leaves and joins again has two rows of the same name, as they are two memberships and the old one may hold messages.
- "7 of 9 have it" can say too few, never too many. Nobody sees who has listened.
- A link that was taken back says "Not let in" only while the host still answers at that address. With nobody else in the group it looks like a host who is off.
- No pictures of the people in a group, only one of the group, no joining a video halfway, no poorer picture for a large group.

**Not measured**: real phones, mobile data, battery. **Not tried**: days without the host outside of tests, nine others that are not made up, a phone call in the middle, a full phone, a screen reader, names written from right to left. What a hostile phone does, ten phones coming back at once, and the longer pauses after "not now" were tried in tests on a laptop only.

## Tests

In `walkie/src/test/java/dev/quantumfox/walkie/core/`, without a phone:

- `GroupFramesTest`: every frame there and back, byte by byte, cut short at every length, and with nonsense in it.
- `PairLineTest` and `HandshakeBytesTest`: what contacts say, held against what it was before there were groups, so that older versions go on understanding it.
- `GroupHallTest`, `GroupRacesTest`, `HouseTest`: a host with up to nine members; what is said by each reaches everybody else once, by the right author and in the same order.
- `GroupEndingsTest`, `GroupEndingsDyingTest`: each way in which a group ends, with a phone there, away for a week and away for longer than anybody is told, and with either phone dying after each of its writes.
- `GroupInvitesTest`, `IncognitoTest`, `GroupConnectsTest`, `HandoverTest`: the steps with phones that die or lose their line in between; everything that leaves an incognito phone, held against all it knows.
- `GroupHardeningTest`, `GroupChaosTest`: the limits, nonsense in every kind of frame, and a hundred random runs. One that fails says its number, and with that number it does the same things again.
- `GroupLoadTest` is a tool more than a test: made-up members on a laptop join a real host over a real Tor. Its comment says how to run it.

Run nothing beside them. A line in the tests counts as silent after a fraction of a second, and with a busy processor `ReceptionTest` counts more calls than it expects.
