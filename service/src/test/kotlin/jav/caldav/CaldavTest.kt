package jav.caldav

import com.sun.net.httpserver.HttpServer
import jav.dcm.ActionException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IcalTest {
    @Test fun parsesFoldedLinesParamsAndEscapes() {
        val c = Ical.parse("BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nSUMMARY:Lunch\\, with Ana\r\n  and Dan\r\nDTSTART;TZID=Europe/Bucharest:20261228T120000\r\nX-A;X-P=\"a:b\":v\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n")
        val v = c.child("VEVENT")!!
        assertEquals("Lunch, with Ana and Dan", v.text("SUMMARY"))
        assertEquals("a:b", v.prop("X-A")!!.param("X-P"))
        val (t, allDay) = Ical.time(v.prop("DTSTART"), ZoneId.of("UTC"))!!
        assertEquals(LocalDateTime.of(2026, 12, 28, 10, 0), t); assertTrue(!allDay)
    }

    @Test fun foldsLongLinesWithoutBreakingCharacters() {
        val long = "DESCRIPTION:" + "ăîșț".repeat(40)
        val folded = Ical.fold(long)
        folded.split("\r\n").filter { it.isNotEmpty() }.forEach { assertTrue(it.toByteArray().size <= 75) }
        assertEquals("ăîșț".repeat(40), Ical.parse("BEGIN:X\r\n$folded" + "END:X\r\n").text("DESCRIPTION"))
    }

    @Test fun triggersAndRepeats() {
        assertEquals(10, Ical.triggerMinutes("-PT10M")); assertEquals(1440, Ical.triggerMinutes("-P1D")); assertEquals(0, Ical.triggerMinutes("PT0S"))
        assertEquals("-PT1H", Ical.trigger(60)); assertEquals("-P2D", Ical.trigger(2880))
        val z = ZoneId.of("UTC")
        val start = LocalDateTime.of(2026, 12, 1, 9, 0)   // a Tuesday
        val weekly = Ical.occurrences(start, "FREQ=WEEKLY;BYDAY=TU,TH", emptySet(), LocalDateTime.of(2026, 12, 7, 0, 0), LocalDateTime.of(2026, 12, 14, 0, 0), z)
        assertEquals(listOf(LocalDateTime.of(2026, 12, 8, 9, 0), LocalDateTime.of(2026, 12, 10, 9, 0)), weekly)
        val yearly = Ical.occurrences(LocalDate.of(1990, 5, 4).atStartOfDay(), "FREQ=YEARLY", emptySet(), LocalDateTime.of(2027, 1, 1, 0, 0), LocalDateTime.of(2028, 1, 1, 0, 0), z)
        assertEquals(listOf(LocalDate.of(2027, 5, 4).atStartOfDay()), yearly)
        assertEquals(3, Ical.occurrences(start, "FREQ=DAILY;COUNT=3", emptySet(), start, start.plusDays(30), z).size)
        assertEquals(2, Ical.occurrences(start, "FREQ=DAILY;COUNT=3", setOf(start.plusDays(1)), start, start.plusDays(30), z).size)
    }
}

/** A tiny CalDAV + CardDAV server in memory: one calendar (events + tasks), one tasks-only list, one address book. */
class FakeDav {
    val objects = ConcurrentHashMap<String, String>()
    private val etags = ConcurrentHashMap<String, Int>()
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base get() = "http://127.0.0.1:${server.address.port}"
    private val cols = mapOf("/dav/cal/home/" to Triple("Home", "calendar", "VEVENT,VTODO"), "/dav/cal/todo/" to Triple("Chores", "calendar", "VTODO"),
        "/dav/card/people/" to Triple("Contacts", "addressbook", ""))

    init {
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readBytes().decodeToString()
            fun reply(code: Int, text: String = "") {
                val b = text.toByteArray(); if (text.isNotEmpty()) ex.responseHeaders.add("Content-Type", "application/xml; charset=utf-8")
                ex.sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong()); if (b.isNotEmpty()) ex.responseBody.write(b); ex.close()
            }
            if (ex.requestHeaders.getFirst("Authorization") != "Basic " + java.util.Base64.getEncoder().encodeToString("me:pw".toByteArray())) return@createContext reply(401)
            fun ms(vararg r: String) = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cr="urn:ietf:params:xml:ns:carddav">${r.joinToString("")}</d:multistatus>"""
            fun resp(href: String, props: String) = "<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
            when (ex.requestMethod) {
                "PROPFIND" -> when {
                    path == "/.well-known/caldav" || path == "/.well-known/carddav" -> { ex.responseHeaders.add("Location", "/dav/"); reply(301) }
                    path == "/dav/" -> reply(207, ms(resp("/dav/", "<d:current-user-principal><d:href>/dav/me/</d:href></d:current-user-principal>")))
                    path == "/dav/me/" -> reply(207, ms(resp("/dav/me/", "<c:calendar-home-set><d:href>/dav/cal/</d:href></c:calendar-home-set><cr:addressbook-home-set><d:href>/dav/card/</d:href></cr:addressbook-home-set>")))
                    path == "/dav/cal/" || path == "/dav/card/" -> reply(207, ms(*(listOf(resp(path, "<d:resourcetype><d:collection/></d:resourcetype>")) +
                        cols.filter { it.key.startsWith(path) }.map { (h, c) -> resp(h, "<d:resourcetype><d:collection/>" + (if (c.second == "calendar") "<c:calendar/>" else "<cr:addressbook/>") +
                            "</d:resourcetype><d:displayname>${c.first}</d:displayname>" + if (c.third.isNotEmpty()) "<c:supported-calendar-component-set>" + c.third.split(',').joinToString("") { "<c:comp name=\"$it\"/>" } + "</c:supported-calendar-component-set>" else "") }).toTypedArray()))
                    else -> reply(404)
                }
                "REPORT" -> {
                    val comp = Regex("""comp-filter name="(VEVENT|VTODO)"""").find(body)?.groupValues?.get(1)
                    val items = objects.filter { it.key.startsWith(path) && (comp == null || it.value.contains("BEGIN:$comp")) }
                    val tag = if (path.startsWith("/dav/card/")) "cr:address-data" else "c:calendar-data"
                    reply(207, ms(*items.map { (h, d) -> resp(h, "<d:getetag>\"${etags[h]}\"</d:getetag><$tag>${d.replace("&", "&amp;").replace("<", "&lt;")}</$tag>") }.toTypedArray()))
                }
                "PUT" -> {
                    val match = ex.requestHeaders.getFirst("If-Match"); val none = ex.requestHeaders.getFirst("If-None-Match")
                    if (none == "*" && objects.containsKey(path)) return@createContext reply(412)
                    if (match != null && match != "\"${etags[path]}\"") return@createContext reply(412)
                    objects[path] = body; etags[path] = (etags[path] ?: 0) + 1; reply(if (match == null) 201 else 204)
                }
                "DELETE" -> { if (objects.remove(path) == null) reply(404) else reply(204) }
                else -> reply(405)
            }
        }
        server.start()
    }
}

class CaldavTest {
    private val dav = FakeDav()
    private val dir = File.createTempFile("jav-caldav", "").also { it.delete(); it.mkdirs() }
    private val accounts = run {
        File(dir, "caldav-accounts.conf").writeText("default = cloud\ntimezone = UTC\n[cloud]\nurl = ${dav.base}/\nuser = me\npassword = pw\ndefault_calendar = Home\n")
        Accounts(File(dir, "caldav-accounts.conf"))
    }
    private val cal = CalendarCapability(accounts); private val tasks = TasksCapability(accounts); private val contacts = ContactsCapability(accounts)

    @AfterTest fun done() { dav.server.stop(0); dir.deleteRecursively() }

    private fun call(c: jav.dcm.Capability, verb: String, vararg args: Pair<String, String>): JsonObject =
        runBlocking { c.actions[verb]!!(JsonObject(args.associate { it.first to JsonPrimitive(it.second) })) }
    private fun JsonObject.arr(k: String) = this[k] as JsonArray
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    @Test fun discoversCollectionsThroughWellKnown() {
        val cals = call(cal, "viewcalendars").arr("calendars").map { it.jsonObject }
        assertEquals(listOf("Home"), cals.map { it.s("name") })   // Chores only takes tasks
        assertEquals("true", cals[0].s("new_events_go_here"))
        assertEquals(listOf("Home", "Chores"), call(tasks, "viewlists").arr("lists").map { it.jsonObject.s("name") })
        assertEquals(listOf("Contacts"), call(contacts, "viewlists").arr("lists").map { it.jsonObject.s("name") })
    }

    @Test fun eventsCreateViewEditDelete() {
        val day = LocalDate.now(ZoneId.of("UTC")).plusDays(2)
        call(cal, "createevent", "title" to "Dentist", "start" to "${day}T15:30", "reminders" to "1h, 10m", "location" to "Main St")
        assertTrue(dav.objects.keys.single().startsWith("/dav/cal/home/"))
        val ev = call(cal, "viewevents").arr("events").single().jsonObject
        assertEquals("${day}T15:30", ev.s("start")); assertEquals("${day}T16:30", ev.s("end"))
        assertEquals(listOf("1h before", "10m before"), ev.arr("reminders").map { it.jsonPrimitive.content })
        call(cal, "editevent", "event" to "dentist", "start" to "${day}T17:00", "remove_reminders" to "10m", "notes" to "bring the card")
        val ev2 = call(cal, "viewevent", "event" to "Dentist")["event"]!!.jsonObject
        assertEquals("${day}T17:00", ev2.s("start")); assertEquals("${day}T18:00", ev2.s("end")); assertEquals("bring the card", ev2.s("notes"))
        assertEquals(listOf("1h before"), ev2.arr("reminders").map { it.jsonPrimitive.content })
        call(cal, "createevent", "title" to "Holiday", "start" to day.plusDays(1).toString())
        assertEquals(2, call(cal, "viewevents").arr("events").size)
        assertEquals("true", call(cal, "viewevents", "search" to "holiday").arr("events").single().jsonObject.s("all_day"))
        call(cal, "deleteevent", "event" to "Dentist")
        assertEquals(listOf("Holiday"), call(cal, "viewevents").arr("events").map { it.jsonObject.s("title") })
        assertFailsWith<ActionException> { call(cal, "createevent", "title" to "x", "start" to "tomorrow") }
    }

    @Test fun repeatingEventsShowEachTime() {
        dav.objects["/dav/cal/home/bday.ics"] = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:b\r\nSUMMARY:Ana's birthday\r\nDTSTART;VALUE=DATE:19900101\r\nRRULE:FREQ=DAILY\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val evs = call(cal, "viewevents").arr("events").map { it.jsonObject }
        assertEquals(8, evs.size); assertTrue(evs.all { it.s("repeats") == "true" })
    }

    @Test fun tasksLifecycle() {
        call(tasks, "createtask", "title" to "Buy milk", "due" to "2027-01-05T18:00", "priority" to "high")
        call(tasks, "createtask", "title" to "Vacuum", "list" to "chores")
        assertTrue(dav.objects.keys.any { it.startsWith("/dav/cal/todo/") })
        val open = call(tasks, "viewtasks").arr("tasks").map { it.jsonObject }
        assertEquals(listOf("Buy milk", "Vacuum"), open.map { it.s("title") })
        assertEquals("2027-01-05T18:00", open[0].s("reminder"))   // a due time reminds at that time
        assertEquals("high", open[0].s("priority"))
        call(tasks, "edittask", "task" to "milk", "due" to "2027-01-06", "reminder" to "none")
        val milk = call(tasks, "viewtasks", "search" to "milk").arr("tasks").single().jsonObject
        assertEquals("2027-01-06", milk.s("due")); assertTrue("reminder" !in milk)
        call(tasks, "completetask", "task" to "Buy milk")
        assertEquals(listOf("Vacuum"), call(tasks, "viewtasks").arr("tasks").map { it.jsonObject.s("title") })
        assertEquals(listOf("Buy milk"), call(tasks, "viewtasks", "done" to "true").arr("tasks").map { it.jsonObject.s("title") })
        call(tasks, "completetask", "task" to "milk", "done" to "false")
        call(tasks, "edittask", "task" to "vacuum", "move_to" to "Home")
        assertEquals(listOf("Home", "Home"), call(tasks, "viewtasks").arr("tasks").map { it.jsonObject.s("list") })
        call(tasks, "deletetask", "task" to "vacuum")
        assertEquals(1, dav.objects.size)
    }

    @Test fun contactsLifecycle() {
        call(contacts, "createcontact", "name" to "Ana Popescu", "phone" to "+40 712 345 678", "email" to "ana@example.org", "birthday" to "1990-05-04")
        call(contacts, "createcontact", "name" to "Anastasia Ionescu", "email" to "stasia@example.org")
        val card = dav.objects.values.first { "Popescu" in it }
        assertTrue("N:Popescu;Ana;;;" in card && "VERSION:3.0" in card)
        val hits = call(contacts, "viewcontacts", "search" to "ana").arr("contacts").map { it.jsonObject }
        assertEquals("Ana Popescu", hits.first().s("name"))   // an exact first name first
        assertEquals(listOf("ana@example.org"), hits.first().arr("emails").map { it.jsonPrimitive.content })
        assertEquals("Ana Popescu", call(contacts, "viewcontacts", "search" to "345678").arr("contacts").single().jsonObject.s("name"))
        assertFailsWith<ActionException> { call(contacts, "editcontact", "contact" to "an", "notes" to "x") }   // which one?
        call(contacts, "editcontact", "contact" to "Ana Popescu", "add_email" to "ana@work.example", "remove_phone" to "0712345678", "organization" to "Acme")
        val now = call(contacts, "viewcontacts", "search" to "Ana Popescu").arr("contacts").single().jsonObject
        assertEquals(2, now.arr("emails").size); assertTrue("phones" !in now); assertEquals("Acme", now.s("organization")); assertEquals("1990-05-04", now.s("birthday"))
        call(contacts, "deletecontact", "contact" to "Anastasia")
        assertEquals(1, dav.objects.size)
    }

    @Test fun contactDetailsAndRelations() {
        File(dir, "caldav-accounts.conf").writeText("default = cloud\ntimezone = UTC\nme = Alex Doe\n[cloud]\nurl = ${dav.base}/\nuser = me\npassword = pw\n")
        File(dir, "caldav-accounts.conf").setLastModified(System.currentTimeMillis() + 5000)
        fun card(uid: String, vararg lines: String) { dav.objects["/dav/card/people/$uid.vcf"] =
            (listOf("BEGIN:VCARD", "VERSION:3.0", "UID:$uid") + lines + "END:VCARD").joinToString("\r\n", postfix = "\r\n") }
        card("me", "FN:Alex Doe", "item1.X-ABRELATEDNAMES:Maria Pop", "item1.X-ABLabel:_$!<Mother>!\$_",
            "item2.X-ABRELATEDNAMES:Ioana Doe", "item2.X-ABLabel:_$!<Spouse>!\$_", "RELATED;TYPE=co-worker:urn:uuid:dan")
        card("maria", "FN:Maria Pop", "NICKNAME:Mami", "TEL;TYPE=CELL:+40 711 111 111", "item1.TEL:+40 211 111 111", "item1.X-ABLabel:Gym",
            "EMAIL;TYPE=INTERNET,WORK:maria@work.example", "ADR;TYPE=HOME:;;Str. Lalelelor 5;Cluj-Napoca;;400000;Romania",
            "TITLE:Teacher", "BDAY:19650310", "item3.X-ABDATE:19880601", "item3.X-ABLabel:_$!<Anniversary>!\$_")
        card("ioana", "FN:Ioana Doe")
        card("dan", "FN:Dan Ross")
        val maria = call(contacts, "viewcontacts", "search" to "my mom").arr("contacts").single().jsonObject
        assertEquals("Maria Pop", maria.s("name"))
        assertEquals(listOf("+40 711 111 111 (mobile)", "+40 211 111 111 (gym)"), maria.arr("phones").map { it.jsonPrimitive.content })
        assertEquals(listOf("maria@work.example (work)"), maria.arr("emails").map { it.jsonPrimitive.content })
        assertEquals(listOf("home: Str. Lalelelor 5, Cluj-Napoca, 400000, Romania"), maria.arr("addresses").map { it.jsonPrimitive.content })
        assertEquals("Teacher", maria.s("job_title")); assertEquals("Mami", maria.s("nickname")); assertEquals("1965-03-10", maria.s("birthday"))
        assertEquals(listOf("anniversary: 1988-06-01"), maria.arr("dates").map { it.jsonPrimitive.content })
        assertEquals("Ioana Doe", call(contacts, "viewcontacts", "search" to "my wife").arr("contacts").single().jsonObject.s("name"))
        assertEquals("Dan Ross", call(contacts, "viewcontacts", "search" to "my colleague").arr("contacts").single().jsonObject.s("name"))
        val me = call(contacts, "viewcontacts", "search" to "Alex Doe").arr("contacts").single().jsonObject
        assertEquals(listOf("mother: Maria Pop", "spouse: Ioana Doe", "colleague: Dan Ross"), me.arr("relations").map { it.jsonPrimitive.content })
        // Search reads the rest of the card, and edits keep Apple's groups.
        assertEquals("Maria Pop", call(contacts, "viewcontacts", "search" to "cluj napoca").arr("contacts").single().jsonObject.s("name"))
        call(contacts, "editcontact", "contact" to "my mom", "notes" to "likes tulips")
        assertTrue("item1.X-ABLABEL:Gym" in dav.objects["/dav/card/people/maria.vcf"]!!)
    }

    @Test fun wrongPasswordSaysSo() {
        File(dir, "caldav-accounts.conf").writeText("[cloud]\nurl = ${dav.base}/\nuser = me\npassword = nope\n")
        File(dir, "caldav-accounts.conf").setLastModified(System.currentTimeMillis() + 5000)
        val e = assertFailsWith<ActionException> { call(cal, "viewcalendars") }
        assertTrue("password" in e.message!!)
    }
}
