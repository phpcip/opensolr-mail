# Opensolr Mail

**Every Fastmail account in one inbox, and all of your mail found in a second.**

Opensolr Mail is a free, open source Android mail client for Fastmail. One unified inbox for all your
accounts, conversations in threads, push notifications you can act on, Fastmail Notes, and your Fastmail
calendars in the phone's calendar app, search and contacts, all with a Fastmail account alone.

**The app does not need an Opensolr account for anything.** Mail, notifications, notes, calendars, search
and contacts all work with Fastmail only. An Opensolr account is an optional extra: connect one and every
message you ever received, with the text inside its attachments, becomes searchable by words and by meaning,
with AI answers on top, and new mail is pushed at once.

**[Download the APK](https://github.com/phpcip/opensolr-mail/releases/latest/download/opensolr-mail.apk)** ·
[Website](https://opensolr.com/opensolr-mail) ·
[Documentation](https://opensolr.com/opensolr-mail-docs) ·
[Mail on the web](https://email.opensolr.com) ·
[Releases](https://github.com/phpcip/opensolr-mail/releases)

---

## What it does

| | |
|---|---|
| **One inbox for every account** | All Inboxes, Drafts, Sent, Archive, Junk, Trash and Flagged across every Fastmail account, plus each account's own folders. Conversations are grouped in threads, and the list is grouped by day, month, sender, company or account. |
| **Native Fastmail sign-in** | Your Fastmail password and two-factor code are typed on Fastmail's own page, in the phone's browser. The app never sees them and needs no IMAP settings and no app password. |
| **Push you can act on** | New mail arrives at once with an Opensolr account, every 15 minutes without one, and the notification has three actions: Mark as read, Delete, and Reply all, typed right in the notification. |
| **Swipe** | Left to delete, right to flag. Long press selects conversations for bulk actions. |
| **Housekeeping** | Mark all as read, on any view or mailbox. Long press Trash or Junk to empty it for good. A list opens where you left it, whatever mail came or left meanwhile. |
| **Drafts and files** | A message you leave is kept as a draft on Fastmail, and a tap on it in Drafts goes on writing where you stopped. A forwarded message takes its files along. Share files or text from any app to Opensolr Mail and a new message opens with them in it. |
| **Says when it is signed out** | When Fastmail ends the sign-in of an account, a notification and a line above the list name the account, until you sign in again. |
| **Notes** | Fastmail Notes, read and written from the app. |
| **Calendars** | Each account's Fastmail calendars sync both ways with the phone, so they show up in Google Calendar or any calendar app. |
| **Search** | Two searches, chosen in **Settings → Preferences → Search**. **Fastmail**: a classic search by words, newest first, on Fastmail's own servers, with nothing else to connect. **Opensolr**, with an Opensolr account: words and meaning blended, an AI answer drawn from your own mail, a Fresh switch that favours recent mail, filters (from, to, company, account, folder, year, attachment type, weekday, dates, unread, flagged, answered, attachments), grouping by date, sender, company or account, and suggestions as you type: the people whose name or address holds what you typed, and the newest conversations whose words start with it. |
| **Chat with your mail** | With an Opensolr account: ask your mail anything, in your own words, and talk on with follow-ups and corrections. It looks in every folder and answers in your language. Every answer links the mails and attachments it comes from: a tap opens the conversation or the file. Commands starting with `/` look things up at once: `/search`, `/time`, `/rate`, `/vat`, `/vatcheck`, `/distance`, `/place`, `/postal`, `/ip`, `/language`, `/translate`, `/help`. A chat keeps 50 questions, then starts anew. |
| **Mail on the web** | With an Opensolr account: [email.opensolr.com](https://email.opensolr.com) opens the same mail index in a browser, signed in with the Opensolr account and its two-factor code. Search with the app's filters and groups, read whole conversations, and switch to **Ask AI** for an answer from what you searched, then a chat about it. Read only: nothing there sends, moves or deletes mail. **Settings → Opensolr Account → Mail on the web** opens it. |
| **Contacts** | Everyone you can write to, in one list: your Fastmail address books, the phone's contacts (only if you allow it), and, with an Opensolr account, everyone in your mail. Merged into one card per person, under A to Z, with names, addresses, phone numbers and postal addresses, pictures from the phone, from Fastmail or from Gravatar, a search box, and Compose on each card. Nothing is ever edited or deleted. The same people are suggested as you type in To, Cc and Bcc. |
| **Attachments searched too** | With an Opensolr account, the pictures and documents (PDF, Word, OpenDocument text, RTF, plain text, HTML) in your mail are read on Opensolr's servers, so a search finds the invoice by the number printed inside it. Archives, spreadsheets and presentations are never opened. |
| **Backup** | **Settings → Backup → Export all** puts the whole app, with every sign-in, setting and the mail kept on the phone, into one file locked with your password. Import it on another phone, or into another version of the app, and it is as it was. |
| **Updates itself** | Once a day the app looks at the latest release on GitHub, and **Settings → Updates → Check** asks on the spot. Android installs it over the current one. A copy installed from Google Play is updated by Play instead. |
| **Seven languages** | English, Deutsch, Français, Español, Română, 日本語, 中文. |

## With and without an Opensolr account

With a Fastmail account alone you have mail, notes, calendars, contacts and search by words. Choose **Fastmail** in
**Settings → Preferences → Search**: the newest mail comes first, and `+word`, `-word` and `"phrase"` work. New mail is
checked every 15 minutes.

With an Opensolr account you also have search by meaning, AI answers, the chat, text inside attachments, filters,
grouping and instant push. The app creates an **Opensolr Index** in your account, one for all your phones. When the index
is out of disk space or bandwidth, or cannot be reached, the search falls back to Fastmail and says why.

What your plan decides, shown in **Settings → Opensolr Account**:

- **Disk space or bandwidth used up:** Opensolr closes the index: indexing stops and search falls back to
  Fastmail until you upgrade, or until the month resets for bandwidth.
- **Monthly AI requests used up:** search goes on by words only, without search by meaning and without AI
  answers, until the allowance resets. New mail gets its meaning later.
- **A plan without vector search:** search by words only.

## Your data

- **Your mail stays between Fastmail, your phone and your own Opensolr Index.** No analytics, no ads, no
  tracking.
- **What reaches Opensolr, only with an Opensolr account connected:** the text of your messages, which goes into your
  index; attachments, which are read into text on Opensolr's servers, fetched from Fastmail with your sign-in for that one
  request, keeping neither the sign-in nor the files; and the questions you ask in the chat, with its earlier messages.
  The questions of a chat and the mails found for them are kept for 24 hours, so that follow-ups are understood, then
  deleted; the answers are not stored.
- **Push notifications** pass through opensolr.com and Google's Firebase encrypted. Only your phone can read them.
- **The index is yours:** you can see it, back it up or empty it in the Opensolr control panel.
- **Passwords are only typed in the browser.** The sign-ins are stored encrypted on the phone and
  excluded from phone backups. They leave the phone only inside an export you make
  yourself, locked with your password.

## Requirements

- Android 8.0 (API 26) or newer.
- A [Fastmail](https://www.fastmail.com) account.
- Optional: an [Opensolr](https://opensolr.com) account, for search by meaning, AI answers, the chat and instant push.
  The free account includes them.

## Install

From [Google Play](https://play.google.com/store/apps/details?id=com.opensolr.mail), or the signed APK:

1. On your phone, download
   [opensolr-mail.apk](https://github.com/phpcip/opensolr-mail/releases/latest/download/opensolr-mail.apk).
2. Allow your browser to install it when Android asks.
3. Open **Opensolr Mail** and sign in with Fastmail. Connect Opensolr for search now or later in Settings.

The APK is signed with the Opensolr release key. SHA-256 of the signing certificate:

```
2C:04:4A:A1:4F:A3:A2:8A:4F:6B:66:E4:08:B5:D3:93:63:5B:EA:30:DC:2D:62:6A:44:9F:63:EE:5C:7C:A9:C0
```

## Build from source

```bash
git clone https://github.com/phpcip/opensolr-mail.git
cd opensolr-mail
./gradlew assembleGithubDebug
```

JDK 17 or newer and the Android SDK (platform 36) are needed. Push needs a Firebase project of your own;
without it the app builds and runs with push off. Details: [building](docs/building.md).

## License

[MIT](LICENSE) © Opensolr SRL. Space Grotesk font: SIL Open Font License, see
[third_party/space-grotesk/OFL.txt](third_party/space-grotesk/OFL.txt).

Contributing: see [CONTRIBUTING.md](CONTRIBUTING.md). Security issues: see [SECURITY.md](SECURITY.md).
