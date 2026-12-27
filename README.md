# Thyrida

English | [한국어](README-KO.md)

A privacy messenger for only the people you choose. Pronounced “tee-ree-da”.

![Language](https://img.shields.io/badge/Language-%23121011?style=for-the-badge)![Kotlin](https://img.shields.io/badge/kotlin-%237F52FF.svg?style=for-the-badge&logo=kotlin&logoColor=white)![C](https://img.shields.io/badge/c-%2300599C.svg?style=for-the-badge&logo=c&logoColor=white)![Bash Script](https://img.shields.io/badge/bash_script-%234EAA25.svg?style=for-the-badge&logo=gnubash&logoColor=white)![Python](https://img.shields.io/badge/python-%233670A0.svg?style=for-the-badge&logo=python&logoColor=ffdd54)<br>
![App](https://img.shields.io/badge/App-%23121011?style=for-the-badge)![Android](https://img.shields.io/badge/android-%233DDC84.svg?style=for-the-badge&logo=android&logoColor=white)![Jetpack Compose](https://img.shields.io/badge/jetpack%20compose-%234285F4.svg?style=for-the-badge&logo=jetpackcompose&logoColor=white)<br>
![Server](https://img.shields.io/badge/Server-%23121011?style=for-the-badge)![Ktor](https://img.shields.io/badge/ktor-%23087CFA.svg?style=for-the-badge&logo=ktor&logoColor=white)<br>
![Encryption](https://img.shields.io/badge/Encryption-%23121011?style=for-the-badge)![libsignal](https://img.shields.io/badge/libsignal-%233B45FD.svg?style=for-the-badge&logo=signal&logoColor=white)<br>
![Database](https://img.shields.io/badge/Database-%23121011?style=for-the-badge)![SQLite](https://img.shields.io/badge/sqlite-%23003B57.svg?style=for-the-badge&logo=sqlite&logoColor=white)<br>
![Build](https://img.shields.io/badge/Build-%23121011?style=for-the-badge)![Gradle](https://img.shields.io/badge/gradle-%2302303A.svg?style=for-the-badge&logo=gradle&logoColor=white)<br>
![Container Platform](https://img.shields.io/badge/Container%20Platform-%23121011?style=for-the-badge)![Docker](https://img.shields.io/badge/docker-%230db7ed.svg?style=for-the-badge&logo=docker&logoColor=white)<br>
![Cloud Platform](https://img.shields.io/badge/Cloud%20Platform-%23121011?style=for-the-badge)![AWS](https://img.shields.io/badge/AWS-%23FF9900.svg?style=for-the-badge&logo=amazon-aws&logoColor=white)<br>
![IaC](https://img.shields.io/badge/IaC-%23121011?style=for-the-badge)![Terraform](https://img.shields.io/badge/terraform-%235835CC.svg?style=for-the-badge&logo=terraform&logoColor=white)<br>
![AI](https://img.shields.io/badge/AI-%23121011?style=for-the-badge)![Claude](https://img.shields.io/badge/claude-%23D97757.svg?style=for-the-badge&logo=claude&logoColor=white)![Claude Code](https://img.shields.io/badge/Claude%20Code-%23D97757.svg?style=for-the-badge&logo=claudecode&logoColor=white)

> **Thy** words, only for the people you choose.<br>
> **Ri**ding on no commercial messaging platform.<br>
> **Da**ted chats, quietly let go.

**Talk only with people you invited, on a server you run, without a messaging company in between.**

If you know software or security, read the [technical document](TECHNICAL.md). This page is for people who are new to Thyrida.

> **Do not use it for real conversations yet.** It is still being tested.

The test app is on the [releases page](https://github.com/greyhawk16/thyrida/releases). You need an invite from someone who runs a server to use it. How to install and use it is on the [website](https://thyrida.amplify.app).

## In short

Thyrida is an Android messenger for one-to-one chats, with text, photos and files. Only invited people can join, and strangers cannot look you up and message you. Past chats are not kept on your phone. They are encrypted and left with the server. That makes it hard for someone who finds your phone to get at your chats, and the person running the server cannot read them either. In return, 10 wrong passwords erase your chats for good. Instead of using a messaging company's servers, you rent a small server for your own group. It is a bit like renting a room by the month: the person who runs it pays about US$15 a month.

## Why use it

#### - It uses no commercial messaging platform

Your chats do not pass through a messaging company, so no such company holds your sign-up details or your chat history. You talk only with invited people, on a server you run yourselves.

#### - Past chats are hard to extract, even with digital forensics

Digital forensics uses specialist equipment to find what is stored on a phone, including deleted records. Thyrida does not store past chats on the phone. The key that opens them is split between your password, your phone and the server, and it is gone for good after 10 wrong passwords.

## In detail

### Why it was made

What you say to someone close to you is for the two of you. Yet many messengers let anyone with your phone number message you, and past chats pile up on your phone.

Thyrida connects you only with people you chose, and does not store past chats on your phone. It is like leaving your diary in a bank vault instead of at home. The diary is also written in a code only you know, so even the bank guarding the vault cannot read it.

### You connect only with people you choose

Joining does not ask for a phone number, and the app does not read your contacts. You need an invite from the person who runs the server to get in. You connect with a contact directly, by scanning a QR code or reading out six short words. There is no people search.

### How it protects you

A server is a computer that is always on and connected to the internet. Thyrida's server has two kinds of compartments. A **vault** holds your past chats, and a **mailbox** is where letters to your contact wait for a short time.

![Your phone puts a locked copy in your vault and a locked letter in the mailbox. The other phone picks up the letter, puts a locked copy in its own vault, and reports that it was received.](docs/how-it-works-en.svg)

Only encrypted items go into either one. Only you and your contact can use the keys that open them.

### Following one message

Minji sends Junho “See you at 7 tomorrow” (an example). The numbers match the arrows in the picture above.

1. **Into Minji's vault.** Minji's app encrypts the message and puts it in Minji's vault on the server. Only Minji can open it again.
2. **Into the mailbox.** The same message is encrypted separately so that only Junho can open it, and goes into a mailbox. The mailbox does not carry its owner's name.
3. **Junho picks it up.** Junho's app fetches the letter and decrypts it on the phone.
4. **Into Junho's vault.** Junho's app encrypts it with Junho's own key and leaves it in Junho's vault.
5. **“Got it.”** Minji's screen shows “Delivered”, and the letter in the mailbox is deleted. If Junho does not open the app, the letter waits for up to 7 days.

When Minji turns the screen off, the app erases the memory it was using and quits. Reading the chat again takes the password.

### If you lose your phone

Opening your chats takes three things at once: the password you memorized, the security chip in your phone, and the key share held by the server. Someone who only has your phone gets only one of the three.

If you wrote down your member number beforehand, you can give it to the person who runs the server, and they can erase your key share and your chats from the server.

### Other features

#### - Disappearing messages

When this is on, messages are not put in the vault and are gone when you close the chat. If your contact turns it off, your messages are not sent until you confirm.

#### - Photos and files

Each person can keep up to 20 MB of photos in their own space on the server, locked with encryption. You can also have photos erased for both of you 7 days after they are sent. Files of up to 10 MB can be sent too, and your contact has to save them within 7 days. Details such as the place, the device and the author are removed before sending. If the app cannot tell whether all of them were removed, it asks you first.

#### - A built-in keyboard

Your phone's own keyboard may remember what you type, so the app has its own.

#### - Blocked screenshots

At first, nobody can take screenshots or record the screen of this app. On Android 13 and later, you can allow it in the settings. Screens with a password and disappearing messages stay blocked even then.

#### - Quiet alerts

Alerts are off at first. When you turn them on, they only say “You have a new message”. They do not show who wrote or what they said.

### Three things to remember

#### - A forgotten password cannot be recovered

After 10 wrong attempts, your chats and keys are erased for good. Remembering the right password afterwards does not help, and neither does asking the person who runs the server.

#### - Chats do not move to a new phone

You have to join again on the new phone and reconnect with each contact.

#### - The app locks often

It locks when the screen turns off, 5 seconds after you switch to another app, or after 5 minutes without a touch. It is inconvenient, and it is on purpose.

### Cost

Delivering and keeping messages takes a computer that is always on: a server. A messaging company usually lets you use its own. With Thyrida, you rent a server for your own group from Amazon (AWS). The person who runs it decides who gets in.

Amazon owns the building, but it cannot read the chats in your room. It can see when the server is busy, so it can guess what time of day you talk.

#### - About US$15 a month

The charge continues for as long as the server is on, even if nobody sends a message. It varies with tax, exchange rates and use.

#### - If the bill goes unpaid, the chats are gone

There are no backups, on purpose. If the server goes away because the bill was not paid, everyone's chats on it go too.

To set up a server, see [Run your own server](infra/README.md).

### What it cannot protect

#### - An open screen

If someone takes your phone while the app is open, they can see your chats.

#### - The other person

Nothing can stop your contact from photographing the screen with another camera or telling someone else.

#### - Who you talk to, and when

The person who runs the server cannot read your messages. But if they set out to monitor it, they can learn who talks to whom, and when.

#### - Fragments left on the phone

When Android moves the app's memory somewhere else, pieces can remain after the app quits. They can only be read with specialist equipment, and they disappear when the phone is turned off.

### Current status

Thyrida is still being tested. In tests on Android 17 virtual phones, a key or a message was found in memory several times right after the app quit. This happens because Android moves the app's memory without erasing the old place. We are making this less likely, but an app cannot prevent it completely. Do not use it for important conversations yet.

## Tech stack

<!-- Empty rows make GitHub shade by area, not by row. Each rowspan counts them. -->
<table>
<thead><tr><th>Area</th><th>Technology</th><th>Where it is used</th></tr></thead>
<tbody>
<tr><td rowspan="5">Language</td><td>Kotlin</td><td>The Android app, the server, the wire formats they share, and the tests</td></tr>
<tr></tr>
<tr><td>Bash Script</td><td>The server admin command <code>msgctl</code>, the server setup, and scripts that run the phone tests</td></tr>
<tr></tr>
<tr><td>Python</td><td>A test script that searches the server's whole disk for data that should have been erased</td></tr>
<tr><td rowspan="3">App</td><td>Android</td><td>The app itself (Android 12 or later), including the phone's Keystore</td></tr>
<tr></tr>
<tr><td>Jetpack Compose</td><td>Every screen of the app</td></tr>
<tr><td>Server</td><td>Ktor</td><td>The server that holds encrypted messages, and the app's connection to it</td></tr>
<tr><td>Encryption</td><td>libsignal</td><td>End-to-end encryption between two phones</td></tr>
<tr><td>Database</td><td>SQLite</td><td>The server's mailboxes, and the app's data on the phone (encrypted with SQLCipher)</td></tr>
<tr><td>Build</td><td>Gradle</td><td>Building the app and the server, and running the tests</td></tr>
<tr><td>Container Platform</td><td>Docker</td><td>Packaging the server and running it</td></tr>
<tr><td>Cloud Platform</td><td>AWS</td><td>The machine, disk and fixed address the server runs on</td></tr>
<tr><td>IaC</td><td>Terraform</td><td>Creating and removing everything on AWS</td></tr>
<tr><td rowspan="3">AI</td><td>Claude</td><td>Planning the design, reviewing it, and writing the documents</td></tr>
<tr></tr>
<tr><td>Claude Code</td><td>Writing the code and running the tests</td></tr>
</tbody>
</table>

## License

[AGPL-3.0](LICENSE)
