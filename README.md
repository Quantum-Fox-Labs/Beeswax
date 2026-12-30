# Beeswax

A push-to-talk walkie-talkie for Android. Hold a button and talk, and the other person hears you while you speak. Everything goes through Tor, from phone to phone. There is no server of ours, no account and no phone number.

It is for two people, and for groups of up to ten, which one of the phones carries.

- Voice, live or as a note that is kept, in four qualities
- Photos, videos of up to 20 seconds that can be watched while they are filmed, typed messages, and files
- Rings, for when the other phone lies somewhere
- Groups, joined under your own name or another one
- Burning: what was said goes from both phones, by hand or by itself after a time
- A vault for your own notes and for what you want to keep, and an app lock
- Bridges (obfs4, Snowflake, meek) for networks that block Tor

## What it protects, and what not

**It does**

- encrypt everything from phone to phone, on top of Tor's own encryption: P-256 and ML-KEM-768 together, AES-256-GCM, new keys for every connection;
- show twenty numbers to compare, so that you can be sure nobody is in between;
- keep the internet address of each phone from the other one, and who talks with whom from the network;
- keep contacts, messages and the vault sealed on the phone, with keys from its keystore, and out of backups.

**It does not**

- hide from your network that you use Tor. The bridges help against ordinary filters, not against a determined censor, and whoever runs them sees your internet address instead. **Automatic** goes straight to Tor, or by the way that worked last, and also tries the bridges if nothing moves for a few seconds; choose **Direct** if you do not want that;
- protect against somebody who can watch the networks of both phones at once, or who has control of one of the phones;
- make the other person's phone forget. Burning is a request that an unchanged Beeswax carries out, and does not reach copies saved elsewhere;
- hide anything in a group from the phone that hosts it. That phone opens everything said there and could change it. Joining incognito hides you from the other members, not from the host;
- keep messages anywhere for you. Both phones have to be on at the same time, and there is no backup.

The connection stays open all the time, so it uses more battery than an app that is woken by a server.

It has had no outside security review yet. The known limits are listed at the end of [docs/WALKIE-TALKIE.md](docs/WALKIE-TALKIE.md#known-limits) and of [docs/GROUPS.md](docs/GROUPS.md#known-limits).

## Permissions

| Permission | Why |
|---|---|
| Internet, network state | To reach Tor, and to notice when the phone changes network |
| Microphone | To talk. Open only while you hold the button, film, or record a note |
| Camera | Photos, videos, and scanning a code. Open only while you use one of these |
| Notifications | To say that Beeswax is on, and to ring |
| Foreground service (special use) | To keep the line open while the app is not on the screen |
| Foreground service (data sync) | To finish copying files into or out of the vault, and to go on handing a video to a player you have chosen |
| Keep the processor awake, run in the background without limits | Without these Android closes the line when the phone rests. You are asked for the second |
| Start with the phone | To be on again after a restart, if it was on |
| Fingerprint | For the app lock and the vault. Android asks; the app only hears yes or no |

There is no permission for contacts, location or storage. Pictures and files are chosen in Android's own pickers. Without a camera or a microphone the rest works.

## Building

You need the Android SDK (platform 36) and Java 21, which Gradle runs on. Where the SDK is, Gradle learns from `ANDROID_HOME`.

    ./gradlew :app:assembleRelease

The APK is in `app/build/outputs/apk/release/`. It is unsigned. To sign it as you build, put a `keystore.properties` with `storeFile`, `storePassword`, `keyAlias` and `keyPassword` in this folder. It and the key are never committed.

A debug build, which installs as it is: `./gradlew :app:assembleDebug`

The tests need no phone:

    ./gradlew :walkie:testDebugUnitTest :core:tor:testDebugUnitTest

Run nothing beside them: some of them count on the processor being free.

It runs on Android 8.0 (API 26) and later.

## Licence

Copyright (C) 2026 the Beeswax authors

Beeswax is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License, version 3 only, as published by the Free Software Foundation. It comes without any warranty. The text is in [LICENSE](LICENSE).

The logo, the bee, the app icon, the Quantum Fox logo and the ring sound were made by the Beeswax authors. Claude did some of the editing, and drew the body of the sitting fox on the opening page. They are under the same licence. What others have made is listed in [THIRD-PARTY.md](THIRD-PARTY.md).

## Folders

- `app/`: the app that is installed. Icon, name and release settings.
- `walkie/`: the walkie-talkie itself. `core/` in it has the protocol and the logic, without Android; `audio/`, `video/` and `ui/` the rest.
- `core/tor/`: starting Tor and speaking to it.
- `docs/`: [WALKIE-TALKIE.md](docs/WALKIE-TALKIE.md), how all of it works, and [GROUPS.md](docs/GROUPS.md), the inside of groups with every byte on the line.
- `fastlane/`: the texts for app stores.
- [THIRD-PARTY.md](THIRD-PARTY.md): the work of others that is in it, or used to build it.

This product is produced independently from the Tor® anonymity software and carries no guarantee from The Tor Project about quality, suitability or anything else.
