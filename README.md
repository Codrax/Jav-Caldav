# Jav-Caldav

Part of **Jav**, a local-first voice assistant. This module gives every Jav your calendars, task lists and contacts
from a CalDAV / CardDAV server (Nextcloud, Radicale, Baïkal, iCloud, Fastmail, mailbox.org…): it links to the Jav
proxy like a device and offers the same actions the phone does. "What's on this week?", "move the dentist to 5",
"add milk to my shopping list", "what's Ana's number?".

- **Several accounts.** Calendars, task lists and address books are found on each server (`.well-known`, principal,
  home sets). Lists cover every account unless you name one; new things go to the default account's default list.
- **Tasks** when the server keeps them (VTODO). A due time reminds you at that time unless you set another reminder.
- **Edits keep what other apps wrote**: Jav changes only the fields you asked about, and won't overwrite a change
  someone made meanwhile (ETags).
- **Asks first**: deleting an event or task and creating or editing a contact ask on your screen (Jav shows the
  question; the server has no screen of its own); deleting a contact is off. Change any of them in `caldav.conf`'s
  `[levels]`.

## Setup
```bash
./gradlew :service:run --args="--proxy https://your-proxy:7720"   # first start prints the block for the proxy's cap.conf
```
Then add your accounts to `caldav-accounts.conf` (made on first start, readable only by you):
```ini
default = nextcloud
timezone = Europe/Bucharest        # optional: yours, if the server machine's differs

[nextcloud]
url = https://cloud.example.com/remote.php/dav
user = you
password = an app password
default_calendar = Personal
default_tasks = Tasks
default_contacts = Contacts
```
`--check` signs in and lists what it found.

## Actions
See [PROTOCOL.md](PROTOCOL.md): `calendar.*` (viewcalendars, viewevents, viewevent, createevent, editevent,
deleteevent), `tasks.*` (viewlists, viewtasks, createtask, edittask, completetask, deletetask) and `contacts.*`
(viewlists, viewcontacts, createcontact, editcontact, deletecontact).
