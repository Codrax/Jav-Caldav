# Jav-Caldav protocol

A device of the proxy (platform `caldav`, see ../Jav-DCM/PROTOCOL.md for the link). Three capabilities with the
phone's action names and arguments (Jav-DCM `Calendar.kt` / `Contacts.kt`), so the brain treats both alike.
Empty arguments mean "not given"; `none` clears a field. Every action also takes `account` (a section name of
caldav-accounts.conf; default: every account to read, the default account to write). Dates: `YYYY-MM-DD` (all day) or
`YYYY-MM-DDTHH:MM`, in the `timezone` set on top of caldav-accounts.conf (else the machine's).

| Action | Arguments | Result |
|---|---|---|
| `calendar.viewcalendars` | – | `calendars: [{name, account, new_events_go_here?}]` (those that take events) |
| `calendar.viewevents` | `from?, to?` (default today + 7 days), `search?, calendar?, limit?` | `events: [{title, start, end?, all_day?, location?, notes?, calendar, reminders?, repeats?}]`, repeats expanded |
| `calendar.viewevent` | `event, calendar?` | `event` (notes in full) |
| `calendar.createevent` | `title, start, end?, location?, notes?, reminders?` ("10m, 1h"), `calendar?` | `created, start, calendar, reminders` |
| `calendar.editevent` | `event, calendar?`, then `title, start, end, location, notes, move_to, reminders, add_reminders, remove_reminders` | `changed, what, repeats, reminders, calendar` (a repeating event: the whole series) |
| `calendar.deleteevent` | `event, calendar?` | `deleted, start, repeats` — **ask** |
| `tasks.viewlists` | – | `lists: [{name, account, open, new_tasks_go_here?}]` |
| `tasks.viewtasks` | `search?, done?` ("true" = completed ones), `list?, limit?` | `tasks: [{title, due?, done?, priority?, notes?, reminder?, list}]`, `total` |
| `tasks.createtask` | `title, due?, reminder?, notes?, priority?` (high / medium / low), `list?` | `created, list, due, reminder` |
| `tasks.edittask` | `task, list?`, then `title, due, reminder, notes, priority, move_to` | `changed: {task}` |
| `tasks.completetask` | `task, done?` ("false" = open again), `list?` | `completed` / `reopened`, `list` |
| `tasks.deletetask` | `task, list?` | `deleted, list` — **ask** |
| `contacts.viewlists` | – | `lists: [{name, account, contacts, new_contacts_go_here?}]` |
| `contacts.viewcontacts` | `search?` (name, number, email, company, any card text, or a relation: "my mom" via `me =` in caldav-accounts.conf, else a nickname), `list?, limit?` | `contacts: [{name, nickname?, phones? ("n (label)"), emails?, organization?, job_title?, birthday?, dates?, addresses?, relations? ("mother: …"), websites?, chat?, notes?, list}]`, `total` |
| `contacts.createcontact` | `name, phone?, email?` (several with commas), `organization?, notes?, birthday?, list?` | `created, list, phones, emails` — **ask** |
| `contacts.editcontact` | `contact, list?`, then `name, phone, email` (replace all), `add_phone, remove_phone, add_email, remove_email, organization, notes, birthday` | `changed, what, now` — **ask** |
| `contacts.deletecontact` | `contact, list?` | `deleted, list` — **off** |

**Ask** without a screen: the engine runs with `askThroughClient`, so an "ask" action without `_confirmed: true` fails
with `CONFIRM: <what>`; the brain shows that on the owner's screen and sends it again with `_confirmed` on their OK.
