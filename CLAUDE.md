# Jav-Caldav

Part of **Jav** ("YOU-DEVICE"). The owner's calendars, tasks and contacts from CalDAV / CardDAV servers for every
brain: a proxy device (platform `caldav`) with `calendar`, `tasks` and `contacts`. Architecture: `../CLAUDE.md`.
Protocol: **PROTOCOL.md**.

## Layout
```
service/src/main/kotlin/jav/caldav/
  Ical.kt             iCalendar / vCard as components + properties (folding, escapes, params), dates with TZID,
                      VALARM triggers, RRULE expansion (DAILY / WEEKLY+BYDAY / MONTHLY / YEARLY, COUNT, UNTIL, EXDATE)
  Dav.kt              WebDAV on java.net.http + javax.xml: discovery (.well-known → principal → home sets → collections),
                      calendar-query / addressbook-query REPORTs, PUT / DELETE with ETags; redirects by hand
  Accounts.kt         caldav-accounts.conf (default, timezone, [account] url user password contacts_url default_*)
  DavCapabilities.kt  CalendarCapability, TasksCapability, ContactsCapability (the phone's action names and args)
  Main.kt             CLI: --dir, --proxy, --listen, --name, --check, --pairing, --debug-ui (DcmDebugScreen)
```
A `DcmEngine` from `../Jav-DCM` (includeBuild). Build and test in a scratch copy with Jav-DCM next to it.
Tests run every action against an in-memory DAV server (JDK HttpServer).

## Decisions (owner)
- "The tasks (if the server supports it), calendar and contacts features from android into a server", multiple
  accounts, the same features as the phone: same action names and arguments, so the brain's hints serve both.
- Reads cover every account; writes go to the default account's default list unless one is named.
- Edits change properties in place (other apps' fields survive) and use If-Match; new objects If-None-Match.
- No screen: "ask" levels are confirmed on the owner's screen by the brain (DcmEngine.askThroughClient → "CONFIRM: …").
- caldav.conf, caldav-accounts.conf, *.p12: private, gitignored. Never commit.
- **Untested against a real server** (no test account): only against the fake one in the tests.
