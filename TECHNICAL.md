# Thyrida technical document

English | [한국어](TECHNICAL-KO.md)

If you are new to Thyrida, start with the [README](README.md).

An Android 1:1 privacy messenger for talking only with the people you choose. Only invited people can join a server, and you connect only with people you exchanged a QR code or phrase with.
To keep past chats from being exposed when a phone is lost, they are encrypted and stored in a vault on the server. Messages are delivered through mailboxes that do not show their owner.

> **Do not use it for real conversations yet.** It is still being tested, and no outside expert has reviewed its security.

## Layout

| Folder | Contents |
| --- | --- |
| `protocol/` | Wire formats and limits shared by the app and the server |
| `server/` | Ktor server. Mailboxes (SQLite) and vaults (one preallocated file) |
| `app/core/` | The core of the app. Pure Kotlin, used as is by the Android app |
| `app/android/` | The Android app: screens, Keystore, SQLCipher, Argon2id, and tests on real phones |
| `infra/` | Terraform that puts the server on AWS, and the server admin command `msgctl` |
| `app/harness/` | Tools that run the engine on a PC, and kill tests. Not included in the app |

To set up a server, see [`infra/README.md`](infra/README.md). `app/android` is part of the build only when the Android SDK is present (`ANDROID_HOME` or `local.properties`).

Code comments are in Korean. The Korean documents (`-KO.md`) are the reference: change both languages in the same commit, and if they differ, the Korean one is right.

## Tests

You need JDK 21 or later.

```
./gradlew test
```

Every push to `main` runs these tests, `ScreenTest`, `volume-check.sh` and a vulnerability check on GitHub ([`tests.yml`](.github/workflows/tests.yml)). Every night they run again, with the kill tests extended to 3000 runs and 300 seconds ([`nightly.yml`](.github/workflows/nightly.yml)). A server image is published only after everything in `tests.yml` passes. Tests that need an emulator or a phone run only by hand.

Gradle checks every library and tool it downloads against the hashes in `gradle/verification-metadata.xml`. After changing a version, run the command below and look at what changed in that file. Gradle records only the build tool (`aapt2`) for your own OS, so when the Android Gradle plugin changes, add the ones for macOS and Linux yourself.
`./gradlew --write-verification-metadata sha256 :server:installDist :app:harness:testClasses :app:android:compileTrialUnitTestKotlin :app:android:phoneTestKit`

The vulnerability check compares the libraries that really go into the app and the server with the [OSV](https://osv.dev) list, and fails if any is on it. Findings in build tools are only reported. It cannot see vulnerabilities in native code compiled into a library, such as libsignal. Exceptions go into [`osv-scanner.toml`](osv-scanner.toml) with a reason and an end date.

The bar is: “killing the process between any two steps never loses or duplicates a regular message and never reuses a message key.” Two tests check this.

- **`KillFuzzTest`**: runs three phones and a server in one process, talking 1:1 and in a room of three, and cuts them off at random: at every point in `Step`, in the middle of a vault write on the server, and between request and response. At the end of each run it also hands the room over and moves to the new room, and manages the room (promoting a vice owner, muting, removing, leaving) while cutting off. On failure it prints the seed. libsignal's keys are random every time, so a run cannot be reproduced exactly.
  `./gradlew :app:harness:test --tests '*KillFuzz*' -Dfuzz.runs=3000 -Dfuzz.seed=1`
- **`SigKillTest`**: starts two apps and a server as real processes, has them talk over sockets, 1:1 and in a room, and kills them with `kill -9`. In the room the owner hands over every 12 messages, so the room keeps moving to a new one.
  `./gradlew :app:harness:test --tests '*SigKill*' -Dsigkill.seconds=300`

The other tests:

- **`volume-check.sh`**: uses the server on a new ext4 volume, destroys an account, then searches the whole volume for the server share, the member number and the overwritten vault contents. It then has three engines talk to each other and searches for the vault slots of deleted chats, delivered envelopes and mailbox numbers, message plaintext, identity keys, client IPs, and chunks of erased or delivered photos. Finally three people talk in one room, one leaves, the owner dissolves the room and the remaining member deletes the closed room, and it searches for the group vault slots, the room's envelopes and mailbox numbers, room messages, the names of the room and its people, the room number and signing keys, and records. Needs Linux root.
  `sudo app/harness/volume-check.sh`
- **`GroupForensicTest`**: after leaving a room, after deleting a dissolved room, after leaving a room that continued an older one, and after deleting a 1:1 contact, reads the phone's DB file and WAL file whole and searches for room messages, the names of the room and its people, the room number and signing keys, records, and each connection's mailboxes, keys and session. It looks both while the app is running and after it is closed. The DB is not encrypted here, so anything left is visible as it is.
- **`PhoneTest`**: on a phone connected over USB, tests Argon2id reference values, encryption of the phone's database, unlock time, and destruction after 10 failures. The test server runs its waiting times 200 times faster.
  `./gradlew :app:android:phoneTestKit && app/android/build/phone-test/phone-test.sh`
- **`ScreenTest`**: runs the real screens on a PC with the engine and the server. Only the security chip, the camera and SQLCipher are replaced. Screenshots go to `app/android/build/screens`.
  `./gradlew :app:android:testTrialUnitTest`
- **`DataUseTest`**: counts the data used in a day with 10 contacts, 200 messages and 20 unlocks. Currently about 4.5 MB.
- **`SpeedTest`**: measures how long one device takes in a room of 20: sending a message, unlocking, receiving a backlog, and a room whose records are full. The other 19 people and the server run on the computer. The backlog is timed by unlocking only after all 19 have finished sending. Run it with `speed-test.sh`. The test app has the same name as the real app, so it does not run on a device that has the real app installed.
- **`TrioTest`**: installs the same app on three emulators, connects them with phrases and has them talk to each other. Run it with `trio-test.sh`.
- **`forensic-test.sh`**: holds a conversation with the real app on an emulator, turns the screen off, then searches all memory and storage for messages, passwords and keys. Needs a google_apis image, where `adb root` works.

To try the app with a single phone, build `phoneTestKit` and run `app/android/build/phone-test/try-app.sh`. It starts a test server and an automatic contact on your computer and shows a QR code.

`KillFuzzTest` and `SigKillTest` only test the process being killed. The fsync order is designed for cases where the OS stops too, such as a power cut, but this has not been tested.

## Orders that must hold

Changing these orders loses messages or uses a message key twice. Check them whenever you change `Engine.kt`.

- **Regular receive:** open the envelope → decrypt → vault → save the session and the received number together → confirm “Delivered” → delete from the mailbox
- **Regular send:** catch up on receiving → vault and outbox → encrypt → save the session → send → “Sent”
- **Sending a photo:** seal each chunk with a new id and key and upload it to the transit space → record slots of my photo space in the phone's database → the server copies the chunks into those slots → vault → from there as in a regular send. If this is interrupted before the vault is written, nothing was sent, and trying again uses a new id and key
- **Receiving a photo:** decrypt → record slots in the phone's database → copy → vault → save the session and the received number → delete the transit chunks → confirm “Delivered”. If it is interrupted with only the slots recorded, the next attempt uses the same slots
- **Burn-after-read receive:** decrypt when the chat is opened → screen → save → confirm “Delivered” → delete. If the app is killed partway, a message may be shown once more
- **Burn-after-read send:** catch up on receiving → encrypt → save the session → send. If the app is killed before sending, the message is gone
- **When the contact turned burn-after-read off:** nothing is sent until the user confirms or turns it back on. This also holds when the app only learns of it while catching up just before sending
- **Sending to a room:** catch up on receiving → the group vault and the “not yet delivered” table (one row per recipient) together → encrypt for every recipient → save all their sessions and sequence numbers together → send the envelopes one after another without waiting for answers → delete the rows of those the server accepted. Messages to one person must stay in order, so each batch carries one message per person. If one person cannot be reached, the others still get theirs
- **Receiving in a room:** open the envelope → decrypt → group vault → save the session, the received number and the sequence number together → delete from the mailbox. Deletes are sent together once everything from one fetch has been handled. If the connection drops before that, the mail is fetched again, but the received number is still there, so it is only deleted. No “Delivered” is sent
- **Receiving room records:** open the envelope → decrypt → save the session, the received number, the records, the cards and the introductions together → delete. The sender notes “records the other side knows” only after the server has accepted them, so an interruption in between sends the same records once more
- **Writing a room record:** compute whether it would be accepted → save the record → send to each person. If interrupted after saving, it is sent on the next connection
- **Someone dropped off the roster:** write the joined or left mark to the group vault → save that it was shown → send that person the records → delete that connection
- **Closing a room and handing it over:** the owner saves and sends the question to the next owner → the next owner's app signs the first record of the new room, saves it and answers → the owner checks that the answer equals the state it computes now → saves the close record and the first record of the new room together → to each person: the close record, then the first record of the new room. If the answer differs, the owner does not close and asks again. A stop before the close record is written leaves the room as it was; after it, the records go out on the next connection
- **Moving to the new room:** only when both the close record and the first record of the new room have arrived and I am on its roster → the new room's row, the leave records carried over, the people's rows, the room number of the connections and spare invites, and the records I write again are saved together. A stop in between leaves either nothing changed or everything changed. The old room stays with its messages
- **Leaving a room:** save the leave record → send it to those who stay → delete the room from the group vault → delete it from the phone. If the app stopped after writing the record, leaving again sends that record first. If interrupted while deleting from the vault, the next connection finishes it
- **Automatic resend:** if there are unopened burn-after-read messages, resending waits until that chat is opened. libsignal keeps keys for only the 5 most recent receiving chains

Before writing to the vault, the app records the new marker and slot number in the phone's database. So if the response is lost, it can tell on the next connection whether the write happened, and if the server returns old contents it throws `VaultRolledBack`.

**Deleting a contact:** the slots in my photo space → the chat in the vault → what is left in my mailbox → the name and keys in the phone's database. If this is interrupted, the contact is still there and can be deleted again. The contact is not told. For a used invite, only a hash without a name is kept for 24 hours, so that the app recognizes the same QR code if it is scanned again.

**What is deleted from the phone DB:** in the DB file, SQLite's `secure_delete` overwrites deleted content with zeros. The WAL file, however, keeps the earlier pages until they are overwritten later. So after deleting a contact, leaving or deleting a room, or cancelling or declining an invite, and every time the DB is opened, the app moves the WAL into the DB file and truncates it to zero length (`Db.settle`). The blocks the WAL used may remain in the free space of the storage; their content is encrypted with SQLCipher and the key is not on the phone.

## Rooms

A room is a chat for several people. Rooms carry text only (`Rooms.kt`, `group/`).

- **Permission records:** who the owner is and who has joined is decided by signed records (`group/Record.kt`). Apps that hold the same records compute the same roster (`group/Rules.kt`). A new signing key is made for each room, and its public key is the member's number in that room. Records hold only the hash of a card (the identity key and the name used in the room), not the identity key
- **Connections:** there is no key shared by the whole room. Every two members set up their own libsignal connection, the same kind as for 1:1, and each text is encrypted separately for every recipient. A room connection is used for that room only and does not appear in the contact list. The body of an envelope starts with the room number, and anything that arrives over another room's connection is dropped
- **Joining:** the owner or a vice owner sends a contact the room's name and the number of people over their 1:1 connection. The person who accepts makes a signing key and one single-use invite for each person already there, and sends them back. The inviter writes the record that admits them, and hands the records, the cards and one invite each to the people already there. When several people are invited at once, those invited later make that many more, and invites left over go to people who join afterwards
- **Checking who uses an invite:** a room invite is valid for 7 days and is not shown in the list of invites. The guest checks the host's identity key against the card, and the host checks that the guest's identity key matches a card on the room's roster. Someone who only got hold of the invite cannot connect
- **Pairs that did not connect:** the member with the larger number makes a new invite, after an hour if the two joined without knowing each other or there were too few invites, or after 7 days, when the first one ends, if an invite was handed out but not used. A member connected to both passes it on. Until they connect, texts for that person wait for 7 days
- **Keeping records in step:** everything sent over a room connection carries the hashes of the last records the sender knows. Records the other side does not know are sent before any text. If the other side says it knows a record that I do not, I ask for everything again, at most once a day
- **Texts that did not arrive:** there is no “Delivered”. Instead each text carries its sequence number on that connection. If a number was skipped, the next text is marked as having missing texts before it. A resend goes out with the same number
- **Daily intake:** at most 256 KB a day from one room, 64 KB of that from one person, and 512 KB from all rooms together are written to the group vault. Texts over the limit stay in the mailbox until the next day, and nothing is sent to that person until then. Other rooms and 1:1 chats go on as usual
- **Mailboxes listened to:** the app listens to one mailbox per member. The server listens to at most 400, so the app does not join another room once that would take it past 360
- **Managing:** the owner promotes and demotes vice owners and changes how many there may be (0 to 3). A limit of 0 is a room without vice owners, and a new room starts at 0 unless the owner turns vice owners on when creating it. Turning them off while there are vice owners makes the app demote them all to members and then write a limit of 0. The owner and vice owners mute one member or all members, and remove members. A vice owner cannot touch the owner or another vice owner. Anyone can leave; the owner has to hand the room over or dissolve it to leave. The app does not write a record that would not be accepted. If a modified app writes and sends one anyway, the other apps compute the same rules and ignore it
- **Texts from muted and removed people:** the receiving app decides from the state it computed. A text from someone who is muted or not on the roster is not written to the group vault. A person who dropped off the roster is sent the records up to that fact and then the connection is deleted
- **Joined and left marks:** when the computed roster differs from what was last shown, the app writes a mark among the room's texts, whichever record caused it. The mark's number comes from the person and the direction, so a mark interrupted halfway is still written only once
- **Broken room:** if the owner writes two records with the same sequence number, the room freezes at the state before the fork. No text envelope leaves, and record envelopes go only to the roster before the fork minus anyone the owner removed on any branch or who left. A text sent by someone who does not know about the fork yet is kept, and that person is sent the forked records again
- **Record limits:** the owner's line is valid up to sequence 4,000 and each vice owner's line up to 1,000. The owner's app says at 3,600 that the room must be continued, and keeps the last number for closing. One record may point to at most 32 leave records. A receiving app keeps at most 1.5 times the line limit of records per writer, and at most 64 per writer of records that cannot be applied yet because an earlier record is missing or that sit on a vice line of someone who was never a vice owner. Records it did not take are filled in by the once-a-day request for everything
- **Undelivered texts:** a text that could not be sent to someone for 7 days does not become “sent”, and the phone keeps who it did not reach (`room_failed`). It is not sent again
- **Screens:** rooms appear in the chat list. A person in a room is shown under the name they chose, with the name you gave them next to it if they are one of your contacts. The same contact can be in a room only once
- **Closing and the new room:** the owner of a room never changes. To hand a room over, the owner closes it and the room continues in a new one whose first record is signed by the next owner. The number of the new room is the hash of that first record, which holds the roster, vice owners, muted people and limits at the time of closing and the number of the old room. People keep their signing keys and connections. The next owner's app answers without asking its user, and shows a prominent notice after the move that they are now the owner. An owner who leaves while handing over is not on the new roster, and their phone deletes the room once everyone has been told or after 7 days. With no one to hand over to, the owner dissolves the room (the others can only read it)
- **Messages during the move:** a room message envelope carries the first 8 bytes of the room number in front of the libsignal ciphertext (wrapped with the mailbox key, so the server cannot see it). A message that arrives late with the old room number goes into the old room. Messages for a new room the app has not moved to yet stay in the mailbox, up to 64 per connection, and are received after the move. Unsent messages of the old room still go out with the old number after the move
- **An app that got the close but not the new room:** it does not stall. The old room stays readable, and the app asks again once a day per connection. Whoever closed sends the first record of the new room with every close record. Connections that have not moved after 7 days are removed
- **An app that was away for long:** if its last connection was more than 7 days ago, it does not move by itself for a day after it returns. It receives the records it missed in the meantime
- **What carries over:** leave records of people who left the old room are carried into the new one (`room_carry`), so they are dropped even if the close did not know about them and put them on the roster. If the close did not know a removal or mute written by a vice owner in the old room, the vice owner's app writes it again in the new room after moving. That the person was in the new room until then stays visible as join and leave marks. People a vice owner added are not written again; the vice owner's screen says they need a new invite
- **Two closes:** if the owner writes two close records, the old room becomes a broken room, and a new room that was already moved into warns that others may have gone to a different room
- **Starting a new room:** when the owner is gone or the room is broken, anyone can create a new room and invite those who are left. The invite and the answer travel over the connections of the old room, and people join only if they accept. One person sends one invite per old room, and the connections of the new room are made anew. The old room stays, and deleting it loses invites that have not been answered
- **How long it takes:** in a room of 20, one message is encrypted for 19 people and sent in one go, and on connecting the app checks the mailboxes it listens to 64 at a time. Measured on a computer over a real socket: about 0.1 seconds to send one message, 1.4 seconds to receive a backlog of 190 messages, 2.2 seconds to join a room whose owner line is full at 4,000 records and receive them all, and 0.4 seconds from unlocking to the room list when such a room exists (`GroupSpeedTest`, `SpeedProbe`). On an Android 14 emulator (Apple M3 Pro): 1.1 to 1.2 seconds to join the room and connect to 19 people, 0.3 seconds to send one message, 1.6 to 1.8 seconds to join a room with 4,000 records, and 0.4 seconds from unlocking to the room list. Most of the 0.3 seconds for one message was the server on that computer committing to disk (the same run without a phone took the same time). It has not been measured on a real phone yet; use `speed-test.sh`
- **Not there yet:** photos and files in rooms. Handing a room over needs the next owner's app to come online

## Locking and destruction

- Opening takes all three of the password, the phone's security chip and the server share. The order of the computation is in `Lock.kt`
- **Checking:** the failure count is raised on disk first, and only then is the password compared. The other way round, cutting the power right after the comparison would get around the limit
- **Changing the password:** the master key that opens the chats stays the same and is locked again with the new password and a new server share. The phone saves the old and the new entry side by side and checks that the new one opens → the server overwrites the share and the verifier hash at once, within one sector → the phone deletes the old entry. Until the server makes the change only the old password works, and afterwards only the new one. If the response is lost, the app finds out which it is on the next connection. The salt does not change. The old password cannot open old copies of the entry left on the phone, but a copy of the server disk (a snapshot) taken before the change still holds the old share. Five wrong entries of the current password in an open app lock the app
- **Destruction on the server:** mark for destruction → overwrite the server share → overwrite the vault → delete the member. If interrupted, it finishes at the next start
- **Destruction on the phone:** Keystore keys → database → lock file. If interrupted, the files that remain cannot be opened
- A response saying that the account does not exist on the server is not enough to erase the phone, because the server itself may be wrong

Measured on a Galaxy A37 (Android 16): 0.55 s for a full unlock (0.33 s of it Argon2id, with a server connected over USB), and all three keys are in the TEE. StrongBox was not available. The waiting times on the way to 10 wrong passwords add up to 111 minutes.

The app ends its process when the screen turns off, 5 seconds after switching to another app, or after 5 minutes without a touch. Only while a screen for choosing a photo or file is open, it waits 1 minute instead of 5 seconds, and runs a short foreground service so that it is not frozen meanwhile (`Picking.kt`). If the screen turns off, it still locks at once. It does not stay in the background for long because Android freezes an app after about 10 seconds. A frozen app gets neither the screen-off event nor its timers, so its keys would stay in memory.

Ending the process alone leaves the memory contents in place until something else reuses the memory. So just before it ends, `wipe.c` overwrites the app's memory with zeros. It cannot do this after a crash or a forced stop.

Always install the `release` build (`mailbox.apk`) on a phone. With a debug build, a computer connected over USB can read the app's files and memory through `run-as`, without root. Tests use the `trial` build (`app.apk`), which differs from `release` only in that it connects to test servers without TLS and skips the debugging checks. Neither is debuggable, so they cannot open their own `pagemap` and `mem`. `guard.c` and `wipe.c` turn on `PR_SET_DUMPABLE` only for the moment of opening them.

The app does not open while USB or wireless debugging is on, and locks if either is turned on while it is open. If the phone looks rooted, or the security chip reports an unlocked bootloader, the app warns at every start and opens only if the user accepts. If the user declines, it quits. Root can fool these checks (`DeviceCheck.kt`), so no other protection is dropped in reliance on them.

Keys that are held for a long time are masked by `Secret` with 64 KB of random data and spread over several pages. A single page that the kernel moved and left behind is not enough to recover a key. Three keys are masked: the database key, the vault key and the password proof given to the server. The identity key and the per-contact ratchet state are held directly by libsignal and SQLite, so they cannot be masked. They are overwritten at lock.

**Stacks of finished threads:** when an idle thread ends, libc returns its stack to the kernel without clearing it. Keys used by crypto functions can remain there. So `guard.c` clears the used part of the stack when a thread created by ART ends. This does not cover threads that were not created through ART (Argon2's worker threads).

**Registers saved by the kernel:** functions that copy text or decrypt load 32 bytes at a time into vector registers, and when a thread goes idle the kernel saves those values in its own memory (`task_struct`). This memory is not cleared when the thread ends. With app32, after reopening the app, viewing a chat and locking, 16 of the 24 characters of a received message remained there and disappeared within a minute. The app cannot reach that memory. So since app33, each thread zeroes its registers at lock before it goes idle, which makes the kernel overwrite the saved values with zeros (`registers.h`). Threads that end while the app is in use do the same.

**Last touches:** Android keeps the coordinates of the last few touches in system_server's memory. The keys of the in-app keyboard are always in the same place, so a memory dump taken right after locking reveals the last two or three keys pressed. The app cannot erase this. Further touches on the screen push it out.

**Memory the app gave up:** even while the app is open, the kernel moves its memory to other places and does not clear the old ones. We followed the physical addresses used by the app on an Android 17 emulator. In the runs where the kernel moved memory, 19 and 42 copies of passwords and messages appeared outside the app, and in the runs where it did not, there were none. The app cannot know where those places are, so just before it ends, `wipe.c` takes free memory and overwrites it. The kernel always keeps part of the free memory in reserve and hands out the most recently freed pages first, so simply taking memory leaves pages that were freed long ago untouched to the end. So `wipe.c` takes ordinary pages and page tables in turn. The kernel draws the two from different lists, which pushes the remaining pages out. Memory is also split into two zones (DMA32 and Normal), and each CPU holds some pages of its own. So one thread per CPU takes memory together with the others, and the pages held by each CPU are taken one CPU at a time after making some room. If a single thread takes memory, the kernel drops caches to refill only one zone, and the other is hardly taken at all.

On Linux 7.0 in QEMU (2 GB of memory), about 10,000 to 12,000 pages were freed in advance. With app26's method, about 4,000 of them remained. With the current method, 0 to 144 remained in four of five runs, and 1,116 in the other. If the app's pages are all in one zone, many of the pages freed in the other zone remain. **So this method lowers the chance that something remains, but does not remove it.** Preventing it completely takes root, or a kernel that clears memory as soon as it is freed (`init_on_free=1`).

**Keystore:** values passed to and returned from Keystore go through the `keystore2` process, whose memory the app cannot erase. With app23, we confirmed that the password proof, which was part of the data signed when joining, remained there. So secrets are not handed over as they are. Only a hash of the proof goes into the signature. The password HMAC is given only a hash of the Argon2id result, and the original result is mixed back into the returned value (`Lock.stretch`).

- Accounts created with app24 or earlier still open the old way, and the raw HMAC result passes through `keystore2` at every unlock. Someone who has that value and can also use the phone's signing key can open the account without the password. Switching to the new way takes joining again
- Someone who gets both the hash left in Keystore and the salt on the phone can guess passwords without the server's attempt limit. Then only Argon2id and the length of the password stand in the way
- The signature used to join has changed, so joining now needs app25 or later and server 0.1.7 or later. Existing accounts are not affected

**What remained in tests (Android 17):** app18: 1 of 2 runs, one page with the database and vault keys. app19 and app20: 0 of 6 runs each. app23: 1 of the first 2 runs, one sent burn-after-read message (free memory), and 1 of 9 runs under changed conditions, the password proof (`keystore2`). What remained in free memory with app18 and app23 looks like the result of the moves described above, but physical addresses were not followed in those two runs, so this is not confirmed.

**Measured again (Android 17, with memory moves forced):** no test value remained in 3 runs of app23, 5 of app26, 3 of app27 and 10 of app28. Of the 3,000 to 20,000 free pages the app had given up, 0 to 659 were left as they were with app26, and 0 to 54 with app28 (not zero in 4 of 8 app28 runs). So the chance is lower, but not zero. It takes 1.0 to 1.2 seconds from locking the phone until the app ends, and in 1 of 8 runs Android ended one other idle app to free memory. The app erases its own name too, so to `pidof` it seems to have ended while it is still erasing. Tests must wait until `/proc/<pid>` is gone.

**app29 and app30:** under the same conditions, app29 failed 0 of 2 runs with app.apk and 1 of 2 with mailbox.apk. The database key remained in a free page that looks like a stack. We watched idle threads end 4 times with app29, and the stacks of all 16 threads that ended held this key. app30, which clears stacks, failed 0 of 12 runs on Android 17 and 0 of 4 on Android 14. We also saw that when the kernel moves a stack while the app is open, the key remains in the old place. Only the step that takes and clears free memory at lock can erase this, and that step cannot guarantee every page. Locking and ending takes 1.1 to 1.6 seconds.

**app32 and app33:** this test reopens the app, enters the password and messages with real touches, then locks. On Android 17, part of one received message remained in the registers saved by the kernel in 5 of 5 runs with app32, and in 0 of 10 with app33. On Android 14, only app33 was tested, 3 times, and nothing remained. Earlier tests did not find this because they opened the app only once before locking.

**Remaining limits:** when memory runs short and Android compresses the app's memory and moves it (zram), fragments can remain after the app ends. On an emulator, forcing 60 to 100 MB of the app's memory out often left keys or messages behind, and nothing remained when nothing had been moved. Seeing them takes a full memory dump with root, and they disappear when the phone is turned off. The approach of pushing memory out with `MADV_PAGEOUT` and overwriting it will not be added back. The kernel of a Galaxy A37 once stopped right after an app with it was installed. We could not find the cause.

Passwords, contact names and invite phrases can only be typed on the in-app keyboard (`Keyboard.kt`). On an emulator, we confirmed that a password typed on Google's keyboard remains in the keyboard app's memory after this app has ended. Chats also use the in-app keyboard by default, and settings let you switch to the phone's keyboard.

Text fields in Compose report what is typed to the autofill service regardless of the screen's autofill setting, and that text remains in `system_server` after the app ends. So every text field is wrapped in `PrivateTyping`, which stops the reporting.

The interface is in Korean and English. The app asks for the language when first installed, and it can be changed in settings and on the join screen. To add a language, write a translation file like `English.kt` and add one line to `Language.kt`. The chosen language is needed on the lock screen too, so it is kept in an unencrypted file.

## The server's disk

The contents of a deleted file stay in the volume's free space, and the server cannot overwrite that space again. So places that hold secrets are always overwritten in place.

- **`seats.bin`:** holds the server shares and vaults. Seats for 100 people (about 210 MB) are filled with random data from the start, and each new member gets a random free one. With one file per member, the file name would reveal the number, and the modification time would reveal when that person last wrote. Now only the time of the last write on the whole server remains
- **`members.db`, `mail.db`:** SQLite's journal is kept, not deleted, and is overwritten with zeros every 10 seconds (`scrubJournal`). With WAL, or when the journal is truncated or deleted, old mailbox numbers and envelopes remain in free space
- **`photos.bin`:** photos that stay in chats. Each member has 20 MB (320 slots of 64 KB), and all 2 GB are filled with random data from the start, so a new server takes a few minutes at its first start. The server finds a member's space by their number but does not know which slots are in use. The slot layout is in the phone's database, and the keys that open the photos are inside the messages in the vault. When the space is full, the app overwrites the oldest photos of the contact who uses the most
- **`groups.bin`:** the vault for group chats. Each member has 8 MB (2,048 slots of 4 KB) and a journal. All of it, about 800 MB, is filled with random data from the start. It has its own tag and journal, separate from the 1:1 vault, so filling one does not push anything out of the other. Seat numbers are the same as in `seats.bin`, and it is overwritten together with the seat when a member is destroyed or removed. A server that did not have this file creates it once at the first start of the new version and leaves `seats.bin` alone
- **`parcels.bin`, `parcels.db`:** photos and files waiting for delivery. 1 GB is filled in advance and slots are scattered. Only the id, the number of chunks and the expiry date are recorded, not who uploaded or who receives. They are overwritten when received or after 7 days
- **Copies in two spaces:** if the same chunk sat in both people's spaces, the server disk alone would show who talks to whom. So when copying, each person's copy gets one more layer under a one-time key that the server does not store. Someone who controls the running server can still see the pair at the moment of copying
- **Upgrading from 0.1.2:** at the first start, the old files are moved into `seats.bin`, overwritten and deleted. Numbers and file names that were already in free space cannot be erased. Removing them takes a new volume. If you go back from a newer version to 0.1.2, the old server shows no members. They return when you upgrade again

## Malicious contacts and unknown connections

- **Vault:** all contacts share it, and the oldest items are pushed out first. So the app accepts at most 256 KB a day from one contact, leaves the rest in the mailbox and says so on the screen. To avoid losing the keys to the messages left there, it does not send to that contact until then. This does not stop someone from filling the vault over many days
- **Rooms:** see “Rooms” above
- **Invites:** the guest's app does not delete the inviter's key from the mailbox. So even if someone who saw the invite connects first, the conflict shows when the real contact uses the same invite within 24 hours, and the connection is canceled. A modified app can delete that key, so this does not replace comparing safety numbers
- **Copying and saving invites:** only invite phrases and QR codes can be taken out of the app or brought in (`Carry.kt`). Chats and passwords cannot be copied. The app warns every time before letting one out. It cannot delete an invite left in the clipboard or the photos app. An invite works once and ends after 24 hours, but someone who sees it before then can connect first, so the safety numbers have to be compared. Reading a QR from a picture and choosing a photo to send use the Android photo picker, so the app has no permission for photos and receives only the one that was picked
- **Connections to the server:** connections that have not proven membership are limited to 20 per address, 200 in total and 20 seconds each (`Gate.kt`), and requests before unlocking are limited to 4 KB. Someone who keeps all 200 filled from several addresses can block new connections for that time
- **Screenshots:** at first every screen has `FLAG_SECURE` (`Shield.kt`). When you allow screenshots in the settings, the flag is lifted only while the app is unlocked, and set again on the change password page and in chats with disappearing messages. The preview in recent apps is saved as a file on the phone, so it is always blocked with `setRecentsScreenshotEnabled(false)`. Android 12 does not have that function, so screenshots cannot be allowed there
- **Received photos:** only JPEGs whose longer side is at most 3,200 pixels are passed to Android's decoder (`Pictures.kt`). Photos from one contact can take at most half of my space (10 MB) a day, and the rest can be seen for 7 days only. Paths, control characters and characters that change text direction are removed from file names. A file is written to the phone only when the user chooses to save it
- **Details in files you send:** photos are recompressed from pixels only. For files, `scrub/` removes the author, device, location and times before sending, with no setting to turn it off. It handles JPEG, PNG, GIF, WebP, HEIC, MP4 and MOV, MP3, WAV, Word, Excel and PowerPoint, OpenDocument, unencrypted PDF and plain text. For other formats, or when a file has parts that cannot be checked, such as macros, embedded files or PDF comments, the app asks before sending. A damaged file is not sent. Encoder settings inside video and audio data, font and color information, and names written in the document itself are not removed
- **Photos that disappear after 7 days:** if either person turns this on, neither app copies photos into its own space. The server does the erasing, so changing a phone's clock does not help. It does not stop a contact with a modified app, or one who photographs the screen. A photo the contact sent before the setting reached them stays in their space
- **Transit space:** one member can reserve at most 50 MB a day, and a reservation holds its space for 7 days even if nothing is uploaded. So one person can hold about 350 MB, and three people acting in bad faith can nearly fill the 1 GB. Then no new photos or files can be sent, but text still goes through. Only invited people use the server, so nothing more is done about this
- **Mailboxes:** one member can put in at most 50 MB a day. The limit for all mailboxes together is 2 GB

## New message alerts

Alerts are off by default. When they are on, `AlertService` stays connected to the server from a separate process even while the app is locked. Google push is not used.

- **Phone:** the alert process connects only with the device key and does not receive the password or the chat keys. It can ask the server for nothing except whether there is a new message
- **Server:** for people who turned alerts on, the list of their mailboxes stays in memory while they are locked. It is not written to disk, so after a server restart alerts come only once the app has been opened again. During this time, someone who can see the server's memory can tell which mailbox belongs to whom
- **Sending app:** marks only messages written by a person, so that things like “Delivered” do not cause an alert. The server does not store this mark, but can see it pass
- **Phones in deep sleep:** a Galaxy A37 (app20) left overnight lost its connection about 14 times in 4 hours and took 5 seconds to 5 minutes to reconnect. The alert for a message sent in between was 1 minute 43 seconds late. So the server now waits up to 2 minutes for an answer instead of 20 seconds, and when the app notices a lost connection it keeps the phone awake for up to 1 minute until it has reconnected. This has not been measured again since the change
- **Traces left:** Android may keep its own record of when alerts arrived

## Connecting to the server

- **TLS 1.3:** the server creates its own certificate at the first start. The invite contains its fingerprint, and the app connects only to a server with the same fingerprint. No domain or certificate authority is used
- **Requests are not held back:** the app's socket sends what is written right away (TCP_NODELAY). A vault write is over 8 KB and goes out in two pieces; if the socket is left to gather writes, the second piece waits for the acknowledgement of the first, which adds about 40 milliseconds to every write. Every message sent or received writes to the vault, so 1:1 chats were that much slower too
- **Nine-word phrase:** contains the server's IPv4 address, a 64-bit one-time secret and a 3-bit typo check. There is no room for the fingerprint, so the app and the server prove to each other that they know the secret, with the proof bound to the fingerprint. If someone in the middle presents a different certificate, the proof does not match

`infra/load-test.sh` tests 100 people connected and talking at once. With the server held to 20% of one CPU (a t3.micro that has used up its credits) and each person sending once every 20 seconds, half of the messages arrived within 0.2 seconds and the slowest within 0.7. With one message every 3 seconds the CPU is not enough, and half take more than 7 seconds. While the app's socket was still holding requests back, half took 0.9 seconds at one message every 20 seconds.

`ROOMS=5 infra/load-test.sh` has the same 100 people write in several rooms of 20. It does no encryption and sends the same requests the app sends. Under the same limit, with 5 rooms or with 20, up to 2 messages a second over all rooms together (38 envelopes) half arrived within 0.2 to 0.4 seconds and 95% within 1 to 2. Delays start at 3 a second, and at 4 a second 95% take 5 to 10 seconds. More rooms only change how many mailboxes one person listens to; what the server can carry is set by the number of messages. Each setting was measured once for 24 seconds.

## License

[AGPL-3.0](LICENSE), because libsignal is AGPL.
