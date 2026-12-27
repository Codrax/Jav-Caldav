package jav.caldav

import jav.dcm.ActionException
import jav.dcm.Capability
import jav.dcm.act
import jav.dcm.intOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** What the three capabilities share: names, dates, reminders, which collection. */
abstract class DavCapability(id: String, title: String, description: String, protected val accounts: Accounts, private val kind: Collection.Kind,
                             private val component: String?) : Capability(id, title, description) {
    protected val zone: ZoneId get() = accounts.zone

    override fun unavailableReason(): String? = if (accounts.all.isEmpty()) "no accounts in ${accounts.file.name}" else null

    /** Names compared the forgiving way (owner: case, spaces, symbols, accents, "&" / "and" don't matter): jav.dcm.SearchText. */
    protected fun norm(s: String) = jav.dcm.SearchText.key(s)
    protected fun given(a: JsonObject, k: String) = a.strOrNull(k)?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("none", "all", "any") }
    /** A value to set: null = not given (unchanged), "" = clear ("none"). */
    protected fun change(a: JsonObject, k: String): String? = a.strOrNull(k)?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.lowercase() == "none") "" else it }

    /** The collections of this kind (for calendars: those that take [component]) of the named account, else all accounts. */
    protected fun collections(a: JsonObject): List<Collection> {
        val errs = mutableListOf<String>()
        val cs = accounts.collections(accounts.pick(given(a, "account")), errs)
            .filter { it.kind == kind && (component == null || component in it.components) }
        if (cs.isEmpty()) throw ActionException(errs.joinToString("; ").ifEmpty { "no ${listWord()}s on the server" + if (component == "VTODO") " (it may not support tasks)" else "" })
        return cs
    }

    protected abstract fun listWord(): String
    protected abstract fun defaultName(acc: Account): String

    protected fun named(cs: List<Collection>, n: String): Collection {
        val w = norm(n)
        return cs.firstOrNull { norm(it.name) == w } ?: cs.firstOrNull { norm(it.name).contains(w) || w.contains(norm(it.name)) && norm(it.name).isNotEmpty() }
            ?: throw ActionException("no ${listWord()} called \"$n\" (${listWord()}s: ${cs.joinToString { it.name }})")
    }

    /** Where new ones go: the named one, else the default account's default (set in caldav-accounts.conf), else its first. */
    protected fun target(a: JsonObject, key: String): Collection {
        val cs = collections(a)
        given(a, key)?.let { return named(cs, it) }
        val acc = given(a, "account")?.let { accounts.pick(it).first() } ?: accounts.default!!
        val mine = cs.filter { it.account == acc.id }.ifEmpty { cs }
        return defaultName(acc).takeIf { it.isNotBlank() }?.let { d -> mine.firstOrNull { norm(it.name) == norm(d) } } ?: mine.first()
    }

    protected fun isDefault(c: Collection): Boolean {
        val acc = accounts.default ?: return false
        if (c.account != acc.id) return false
        val d = defaultName(acc)
        val mine = accounts.collections(listOf(acc)).filter { it.kind == kind && (component == null || component in it.components) }
        return (d.isNotBlank() && norm(c.name) == norm(d)) || (mine.none { norm(it.name) == norm(d) } && mine.firstOrNull() == c)
    }

    protected fun dav(c: Collection) = accounts.all.first { it.id == c.account }.dav

    // --- dates ---
    private val minute = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

    protected fun parse(s: String): Pair<LocalDateTime, Boolean> {
        val t = s.trim().replace(' ', 'T')
        // Lenient (owner's log: a brain asked for 2026-12-33): days past the month's end roll over.
        runCatching { return LocalDate.parse(t, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(java.time.format.ResolverStyle.LENIENT)).atStartOfDay() to true }
        runCatching { return LocalDateTime.parse(if (t.count { it == ':' } == 1) "$t:00" else t, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.withResolverStyle(java.time.format.ResolverStyle.LENIENT)) to false }
        throw ActionException("can't read the date \"$s\": use YYYY-MM-DD or YYYY-MM-DDTHH:MM")
    }
    protected fun fmt(t: LocalDateTime, allDay: Boolean): String = if (allDay) t.toLocalDate().toString() else t.format(minute)

    /** Sets a DTSTART / DTEND / DUE: a DATE for all day, UTC otherwise. */
    protected fun setTime(c: Component, name: String, t: LocalDateTime, allDay: Boolean) =
        if (allDay) c.set(name, Ical.day(t.toLocalDate()), mapOf("VALUE" to "DATE")) else c.set(name, Ical.utc(t, zone))

    /** "10m", "1 hour", "2d", "1 week", "at start" → minutes before. */
    protected fun minutes(s: String): Int {
        val t = s.trim().lowercase()
        if (t in setOf("0", "at start", "when it starts", "at the start", "on time")) return 0
        val m = Regex("""^(\d+(?:\.\d+)?)\s*([a-z]*)""").find(t) ?: throw ActionException("can't read the reminder \"$s\": use 10m, 1h, 1d")
        val per = when (m.groupValues[2].trimEnd('s')) { "", "m", "min", "minute", "mins" -> 1; "h", "hr", "hour" -> 60; "d", "day" -> 1440; "w", "week" -> 10080
            else -> throw ActionException("can't read the reminder \"$s\": use 10m, 1h, 1d") }
        return (m.groupValues[1].toDouble() * per).toInt()
    }
    protected fun minutesList(s: String?) = s?.split(Regex("[,;]| and ")).orEmpty().map { it.trim() }.filter { it.isNotEmpty() && it.lowercase() != "none" }.map(::minutes).distinct()
    protected fun label(min: Int) = when { min == 0 -> "at start"; min % 10080 == 0 -> "${min / 10080}w"; min % 1440 == 0 -> "${min / 1440}d"
        min % 60 == 0 -> "${min / 60}h"; else -> "${min}m" } + if (min == 0) "" else " before"

    protected fun alarm(trigger: String, params: Map<String, String> = emptyMap(), text: String = "Reminder") =
        Component("VALARM", mutableListOf(Prop("ACTION", value = "DISPLAY"), Prop("DESCRIPTION", value = Ical.escape(text)), Prop("TRIGGER", LinkedHashMap(params), trigger)))

    protected fun newCalendar(child: Component) = Component("VCALENDAR", mutableListOf(Prop("VERSION", value = "2.0"), Prop("PRODID", value = "-//Jav//Jav-Caldav//EN")), mutableListOf(child))

    protected fun stamp(c: Component) { c.set("DTSTAMP", Ical.now()); c.set("LAST-MODIFIED", Ical.now())
        c.set("SEQUENCE", ((c.prop("SEQUENCE")?.value?.toIntOrNull() ?: -1) + 1).toString()) }

    protected fun newUrl(c: Collection, uid: String, ext: String) = c.url.trimEnd('/') + "/" + uid.filter { it.isLetterOrDigit() || it == '-' } + ext

    protected suspend fun <T> io(f: () -> T): T = withContext(Dispatchers.IO) {
        try { f() } catch (e: DavException) { throw ActionException(e.message ?: "the server said no") }
        catch (e: java.io.IOException) { throw ActionException("can't reach the server: ${e.message ?: e.javaClass.simpleName}") }
    }
}

/** The "calendar" capability, as on the phone: viewcalendars, viewevents, viewevent, createevent, editevent, deleteevent. */
class CalendarCapability(accounts: Accounts) : DavCapability("calendar", "Calendar (CalDAV)", "The owner's calendars on their CalDAV server", accounts, Collection.Kind.CALENDAR, "VEVENT") {
    override fun listWord() = "calendar"
    override fun defaultName(acc: Account) = acc.defaultCalendar

    /** One occurrence of an event. [comp] is the VEVENT to change (the series' master for a repeating one). */
    private class Ev(val obj: DavObject, val cal: Collection, val root: Component, val comp: Component, val start: LocalDateTime, val end: LocalDateTime,
                     val allDay: Boolean, val recurring: Boolean) {
        val title get() = comp.text("SUMMARY").orEmpty()
    }

    private fun events(cs: List<Collection>, from: LocalDateTime, to: LocalDateTime): List<Ev> = cs.flatMap { c ->
        dav(c).calendarObjects(c, "VEVENT", Ical.utc(from, zone), Ical.utc(to, zone)).flatMap { o -> runCatching { expand(o, c, from, to) }.getOrDefault(emptyList()) }
    }.sortedBy { it.start }

    private fun expand(o: DavObject, c: Collection, from: LocalDateTime, to: LocalDateTime): List<Ev> {
        val root = Ical.parse(o.data)
        val vevents = root.childrenNamed("VEVENT")
        val overrides = vevents.filter { it.prop("RECURRENCE-ID") != null }
        val out = mutableListOf<Ev>()
        for (v in vevents) {
            val (start, allDay) = Ical.time(v.prop("DTSTART"), zone) ?: continue
            val end = Ical.time(v.prop("DTEND"), zone)?.first
                ?: v.prop("DURATION")?.let { d -> Ical.triggerMinutes(d.value)?.let { start.plusMinutes(-it.toLong()) } }
                ?: if (allDay) start.plusDays(1) else start
            val len = java.time.Duration.between(start, end)
            val rrule = v.prop("RRULE")?.value
            if (v.prop("RECURRENCE-ID") != null || rrule == null) {
                if (end.isAfter(from) && start.isBefore(to) || start == from) out += Ev(o, c, root, v, start, end, allDay, v.prop("RECURRENCE-ID") != null || rrule != null)
                continue
            }
            val skip = (v.all("EXDATE").flatMap { p -> p.value.split(',').mapNotNull { x -> Ical.time(Prop("EXDATE", p.params, x), zone)?.first } } +
                overrides.mapNotNull { Ical.time(it.prop("RECURRENCE-ID"), zone)?.first }).toSet()
            Ical.occurrences(start, rrule, skip, from.minus(len), to, zone).filter { it.plus(len).isAfter(from) || it == from }
                .forEach { s -> out += Ev(o, c, root, v, s, s.plus(len), allDay, true) }
        }
        return out
    }

    private fun matches(e: Ev, q: String): Boolean {
        return jav.dcm.SearchText.matches(e.title + " " + e.comp.text("LOCATION").orEmpty() + " " + e.comp.text("DESCRIPTION").orEmpty(), q)
    }

    /** The event by title: the next one from now, else the latest past one (a year each way). */
    private fun resolve(a: JsonObject, which: String): Ev {
        val cs = collections(a).let { cs -> given(a, "calendar")?.let { listOf(named(cs, it)) } ?: cs }
        val now = LocalDateTime.now(zone)
        val all = events(cs, now.minusYears(1), now.plusYears(1))
        val exact = all.filter { norm(it.title) == norm(which) }
        val pool = exact.ifEmpty { all.filter { matches(it, which) } }
        val pick = pool.filter { !it.end.isBefore(now) }.minByOrNull { it.start } ?: pool.maxByOrNull { it.start }
        return when {
            pick == null -> throw ActionException("no event matches \"$which\"")
            pool.map { norm(it.title) }.distinct().size > 1 && exact.isEmpty() ->
                throw ActionException("several events match \"$which\": ${pool.take(6).joinToString { "\"${it.title}\" (${fmt(it.start, it.allDay)})" }}. Which one?")
            else -> pick
        }
    }

    private fun reminders(v: Component) = v.childrenNamed("VALARM").mapNotNull { al -> al.prop("TRIGGER")?.takeIf { it.param("VALUE") != "DATE-TIME" }?.value?.let(Ical::triggerMinutes) }

    private fun Ev.map(full: Boolean = false) = buildMap<String, Any?> {
        put("title", title); put("start", fmt(start, allDay))
        if (!allDay) put("end", fmt(end, false)) else if (end.isAfter(start.plusDays(1))) put("end", fmt(end.minusDays(1), true))
        if (allDay) put("all_day", true)
        comp.text("LOCATION")?.takeIf { it.isNotBlank() }?.let { put("location", it) }
        comp.text("DESCRIPTION")?.takeIf { it.isNotBlank() }?.let { put("notes", if (full) it.take(3000) else it.take(300)) }
        put("calendar", cal.name)
        if (accounts.all.size > 1) put("account", cal.account)
        reminders(comp).map(::label).takeIf { it.isNotEmpty() }?.let { put("reminders", it) }
        if (recurring) put("repeats", true)
    }

    private fun setAlarms(v: Component, mins: List<Int>) {
        v.children.removeAll { it.name == "VALARM" }
        mins.forEach { v.children += alarm(Ical.trigger(it), text = v.text("SUMMARY") ?: "Reminder") }
    }

    override val actions = mapOf(
        "viewcalendars" to act { a ->
            val cs = io { collections(a) }
            result("calendars" to cs.map { c -> buildMap<String, Any?> {
                put("name", c.name); put("account", c.account)
                if (isDefault(c)) put("new_events_go_here", true)
            } })
        },
        "viewevents" to act { a ->
            val from = given(a, "from")?.let { parse(it).first.toLocalDate().atStartOfDay() } ?: LocalDate.now(zone).atStartOfDay()
            val to = given(a, "to")?.let { parse(it).first.toLocalDate().plusDays(1).atStartOfDay() } ?: from.plusDays(8)
            val q = given(a, "search")
            val evs = io {
                val cs = collections(a).let { cs -> given(a, "calendar")?.let { listOf(named(cs, it)) } ?: cs }
                events(cs, from, to).filter { q == null || matches(it, q) }
            }
            result("events" to evs.take(a.intOr("limit", 40).coerceIn(1, 100)).map { it.map() }, "from" to from.toLocalDate().toString(), "to" to to.toLocalDate().minusDays(1).toString())
        },
        "viewevent" to act { a -> result("event" to io { resolve(a, a.str("event")) }.map(full = true)) },
        "createevent" to act { a ->
            val title = a.str("title").trim().ifEmpty { throw ActionException("the event needs a title") }
            val (start, allDay) = parse(a.str("start"))
            val end = given(a, "end")?.let { e -> parse(e).let { (t, d) -> if (d) t.plusDays(1) else t } } ?: if (allDay) start.plusDays(1) else start.plusHours(1)
            if (end.isBefore(start)) throw ActionException("it ends before it starts")
            val mins = minutesList(a.strOrNull("reminders"))
            val uid = UUID.randomUUID().toString()
            val v = Component("VEVENT")
            v.set("UID", uid); v.setText("SUMMARY", title)
            setTime(v, "DTSTART", start, allDay); setTime(v, "DTEND", end, allDay)
            given(a, "location")?.let { v.setText("LOCATION", it) }; given(a, "notes")?.let { v.setText("DESCRIPTION", it) }
            stamp(v); v.set("CREATED", Ical.now()); setAlarms(v, mins)
            val cal = io {
                val cal = target(a, "calendar")
                dav(cal).put(newUrl(cal, uid, ".ics"), newCalendar(v).serialize(), "text/calendar; charset=utf-8", null); cal
            }
            result("created" to title, "start" to fmt(start, allDay), "calendar" to cal.name, "reminders" to mins.map(::label))
        },
        "editevent" to act { a ->
            val r = io {
                val ev = resolve(a, a.str("event"))
                val v = ev.comp
                val changed = mutableListOf<String>()
                change(a, "title")?.takeIf { it.isNotEmpty() }?.let { v.setText("SUMMARY", it); changed += "title" }
                change(a, "location")?.let { v.setText("LOCATION", it.ifEmpty { null }); changed += "location" }
                change(a, "notes")?.let { v.setText("DESCRIPTION", it.ifEmpty { null }); changed += "notes" }
                val masterStart = Ical.time(v.prop("DTSTART"), zone)
                val newStart = given(a, "start")?.let(::parse)
                val newEnd = given(a, "end")?.let(::parse)
                if (newStart != null || newEnd != null) {
                    val (s0, allDay0) = masterStart ?: (ev.start to ev.allDay)
                    val len = java.time.Duration.between(ev.start, ev.end)
                    val (s, allDay) = newStart ?: (s0 to allDay0)
                    val e = newEnd?.let { (t, d) -> if (d) t.plusDays(1) else t } ?: s.plus(if (allDay != allDay0) (if (allDay) java.time.Duration.ofDays(1) else java.time.Duration.ofHours(1)) else len)
                    if (e.isBefore(s)) throw ActionException("it would end before it starts")
                    setTime(v, "DTSTART", s, allDay); v.set("DURATION", null); setTime(v, "DTEND", e, allDay)
                    changed += "time"
                }
                var mins = reminders(v)
                a.strOrNull("reminders")?.trim()?.takeIf { it.isNotEmpty() }?.let { mins = minutesList(it); changed += "reminders" }
                a.strOrNull("add_reminders")?.trim()?.takeIf { it.isNotEmpty() }?.let { mins = (mins + minutesList(it)).distinct(); changed += "reminders" }
                a.strOrNull("remove_reminders")?.trim()?.takeIf { it.isNotEmpty() }?.let { rm ->
                    mins = if (rm.lowercase() in setOf("all", "none", "every")) emptyList() else mins - minutesList(rm).toSet(); changed += "reminders" }
                if ("reminders" in changed) setAlarms(v, mins)
                stamp(v)
                val moveTo = given(a, "move_to")?.let { named(collections(a), it) }?.takeIf { it.url != ev.cal.url }
                if (moveTo != null) {
                    val uid = v.text("UID") ?: UUID.randomUUID().toString()
                    dav(moveTo).put(newUrl(moveTo, uid, ".ics"), ev.root.serialize(), "text/calendar; charset=utf-8", null)
                    dav(ev.cal).delete(ev.obj.url, ev.obj.etag); changed += "calendar"
                } else if (changed.isNotEmpty()) dav(ev.cal).put(ev.obj.url, ev.root.serialize(), "text/calendar; charset=utf-8", ev.obj.etag)
                if (changed.isEmpty()) throw ActionException("nothing to change")
                mapOf("changed" to ev.title, "what" to changed.distinct(), "repeats" to ev.recurring, "reminders" to mins.map(::label), "calendar" to (moveTo ?: ev.cal).name)
            }
            result(*r.toList().toTypedArray())
        },
        "deleteevent" to act { a ->
            val ev = io { resolve(a, a.str("event")).also { e ->
                val v = e.comp
                if (v.prop("RECURRENCE-ID") != null && e.root.childrenNamed("VEVENT").size > 1) {
                    // One changed occurrence of a series: that occurrence goes (EXDATE on the master).
                    val master = e.root.childrenNamed("VEVENT").first { it.prop("RECURRENCE-ID") == null }
                    master.props += Prop("EXDATE", LinkedHashMap(v.prop("RECURRENCE-ID")!!.params), v.prop("RECURRENCE-ID")!!.value)
                    e.root.children.remove(v); stamp(master)
                    dav(e.cal).put(e.obj.url, e.root.serialize(), "text/calendar; charset=utf-8", e.obj.etag)
                } else dav(e.cal).delete(e.obj.url, e.obj.etag)
            } }
            result("deleted" to ev.title, "start" to fmt(ev.start, ev.allDay), "repeats" to ev.recurring)
        },
    )
}

/** The "tasks" capability (VTODO), when the server keeps tasks: viewlists, viewtasks, createtask, edittask, completetask, deletetask. */
class TasksCapability(accounts: Accounts) : DavCapability("tasks", "Tasks (CalDAV)", "The owner's task lists on their CalDAV server", accounts, Collection.Kind.CALENDAR, "VTODO") {
    override fun listWord() = "task list"
    override fun defaultName(acc: Account) = acc.defaultTasks

    private class Task(val obj: DavObject, val list: Collection, val root: Component, val comp: Component) {
        val title get() = comp.text("SUMMARY").orEmpty()
        val done get() = comp.prop("STATUS")?.value.equals("COMPLETED", true) || comp.prop("COMPLETED") != null
    }

    private fun tasks(cs: List<Collection>) = cs.flatMap { c -> dav(c).calendarObjects(c, "VTODO").mapNotNull { o ->
        runCatching { Ical.parse(o.data).let { r -> r.child("VTODO")?.let { Task(o, c, r, it) } } }.getOrNull() } }

    private fun lists(a: JsonObject) = collections(a).let { cs -> given(a, "list")?.let { listOf(named(cs, it)) } ?: cs }

    private fun resolve(a: JsonObject, which: String, open: Boolean? = null): Task {
        val all = tasks(lists(a)).filter { open == null || it.done != open }
        val exact = all.filter { norm(it.title) == norm(which) }
        val pool = exact.ifEmpty { all.filter { t -> jav.dcm.SearchText.matches(t.title, which) } }
        return when {
            pool.isEmpty() -> throw ActionException("no task matches \"$which\"")
            pool.size > 1 && exact.size != 1 && pool.map { norm(it.title) }.distinct().size > 1 ->
                throw ActionException("several tasks match \"$which\": ${pool.take(6).joinToString { "\"${it.title}\"" }}. Which one?")
            else -> pool.sortedBy { it.done }.first()
        }
    }

    private fun due(t: Component) = Ical.time(t.prop("DUE"), zone)
    private fun priority(s: String): Int? = when (s.trim().lowercase()) {
        "", "none", "0" -> 0; "high", "urgent", "important", "1", "2", "3" -> 1; "medium", "normal", "4", "5", "6" -> 5; "low", "7", "8", "9" -> 9
        else -> throw ActionException("priority: high, medium, low or none")
    }
    private fun priorityName(p: Int?) = when (p) { null, 0 -> null; in 1..4 -> "high"; 5 -> "medium"; else -> "low" }

    private fun Task.map() = buildMap<String, Any?> {
        put("title", title)
        due(comp)?.let { (t, d) -> put("due", fmt(t, d)) }
        if (done) put("done", true)
        priorityName(comp.prop("PRIORITY")?.value?.toIntOrNull())?.let { put("priority", it) }
        comp.text("DESCRIPTION")?.takeIf { it.isNotBlank() }?.let { put("notes", it.take(300)) }
        reminderAt(comp)?.let { put("reminder", fmt(it, false)) }
        put("list", list.name)
        if (accounts.all.size > 1) put("account", list.account)
    }

    /** The task's reminder: an absolute VALARM (a relative one counts from the due time). */
    private fun reminderAt(t: Component): LocalDateTime? = t.childrenNamed("VALARM").firstNotNullOfOrNull { al ->
        val tr = al.prop("TRIGGER") ?: return@firstNotNullOfOrNull null
        if (tr.param("VALUE") == "DATE-TIME") Ical.time(tr, zone)?.first
        else Ical.triggerMinutes(tr.value)?.let { m -> due(t)?.takeIf { !it.second }?.first?.minusMinutes(m.toLong()) }
    }

    /** Reminder rules as on the phone: a given time (or day = 09:00), "none" removes it, else a due time reminds at that time. */
    private fun setReminder(t: Component, given: String?, dueChanged: Boolean) {
        val at = when {
            given == "" -> null
            given != null -> parse(given).let { (x, d) -> if (d) x.plusHours(9) else x }
            dueChanged || reminderAt(t) == null -> due(t)?.takeIf { !it.second }?.first
            else -> return
        }
        if (given == null && at == null && !dueChanged) return
        t.children.removeAll { it.name == "VALARM" }
        at?.let { t.children += alarm(Ical.utc(it, zone), mapOf("VALUE" to "DATE-TIME"), t.text("SUMMARY") ?: "Reminder") }
    }

    private fun fill(t: Component, a: JsonObject) {
        change(a, "title")?.takeIf { it.isNotEmpty() }?.let { t.setText("SUMMARY", it) }
        change(a, "notes")?.let { t.setText("DESCRIPTION", it.ifEmpty { null }) }
        change(a, "priority")?.let { p -> priority(p)?.let { t.set("PRIORITY", if (it == 0) null else it.toString()) } }
        val dueText = change(a, "due")
        dueText?.let { d -> if (d.isEmpty()) t.set("DUE", null) else parse(d).let { (x, all) -> setTime(t, "DUE", x, all) }
            t.prop("DTSTART")?.let { s -> if (Ical.time(s, zone)?.let { st -> due(t)?.first?.isBefore(st.first) } == true) t.set("DTSTART", null) } }
        setReminder(t, change(a, "reminder"), dueText != null)
        stamp(t)
    }

    override val actions = mapOf(
        "viewlists" to act { a ->
            val (cs, open) = io { collections(a).let { cs -> cs to tasks(cs).filter { !it.done }.groupingBy { it.list.url }.eachCount() } }
            result("lists" to cs.map { c -> buildMap<String, Any?> {
                put("name", c.name); put("account", c.account); put("open", open[c.url] ?: 0)
                if (isDefault(c)) put("new_tasks_go_here", true)
            } })
        },
        "viewtasks" to act { a ->
            val q = given(a, "search")
            val wantDone = a.strOrNull("done")?.trim()?.lowercase() == "true"
            val ts = io { tasks(lists(a)) }.filter { it.done == wantDone && (q == null || jav.dcm.SearchText.matches(it.title + " " + it.comp.text("DESCRIPTION").orEmpty(), q)) }
                .sortedWith(compareBy({ due(it.comp)?.first ?: LocalDateTime.MAX }, { it.title }))
            result("tasks" to ts.take(a.intOr("limit", 40).coerceIn(1, 100)).map { it.map() }, "total" to ts.size)
        },
        "createtask" to act { a ->
            val title = a.str("title").trim().ifEmpty { throw ActionException("the task needs a title") }
            val uid = UUID.randomUUID().toString()
            val t = Component("VTODO")
            t.set("UID", uid); t.setText("SUMMARY", title); t.set("STATUS", "NEEDS-ACTION"); t.set("CREATED", Ical.now())
            fill(t, a)
            val list = io { target(a, "list").also { l -> dav(l).put(newUrl(l, uid, ".ics"), newCalendar(t).serialize(), "text/calendar; charset=utf-8", null) } }
            result("created" to title, "list" to list.name, "due" to due(t)?.let { (x, d) -> fmt(x, d) }, "reminder" to reminderAt(t)?.let { fmt(it, false) })
        },
        "edittask" to act { a ->
            val r = io {
                val t = resolve(a, a.str("task"))
                fill(t.comp, a)
                val moveTo = given(a, "move_to")?.let { named(collections(a), it) }?.takeIf { it.url != t.list.url }
                if (moveTo != null) {
                    dav(moveTo).put(newUrl(moveTo, t.comp.text("UID") ?: UUID.randomUUID().toString(), ".ics"), t.root.serialize(), "text/calendar; charset=utf-8", null)
                    dav(t.list).delete(t.obj.url, t.obj.etag)
                } else dav(t.list).put(t.obj.url, t.root.serialize(), "text/calendar; charset=utf-8", t.obj.etag)
                Task(t.obj, moveTo ?: t.list, t.root, t.comp).map()
            }
            result("changed" to r)
        },
        "completetask" to act { a ->
            val done = a.strOrNull("done")?.trim()?.lowercase() != "false"
            val t = io {
                val t = resolve(a, a.str("task"), open = done)
                if (done) { t.comp.set("STATUS", "COMPLETED"); t.comp.set("COMPLETED", Ical.now()); t.comp.set("PERCENT-COMPLETE", "100") }
                else { t.comp.set("STATUS", "NEEDS-ACTION"); t.comp.set("COMPLETED", null); t.comp.set("PERCENT-COMPLETE", null) }
                stamp(t.comp)
                dav(t.list).put(t.obj.url, t.root.serialize(), "text/calendar; charset=utf-8", t.obj.etag); t
            }
            result(if (done) "completed" to t.title else "reopened" to t.title, "list" to t.list.name)
        },
        "deletetask" to act { a ->
            val t = io { resolve(a, a.str("task")).also { dav(it.list).delete(it.obj.url, it.obj.etag) } }
            result("deleted" to t.title, "list" to t.list.name)
        },
    )
}

/** The "contacts" capability (CardDAV), as on the phone: viewlists, viewcontacts, createcontact, editcontact, deletecontact. */
/** The card properties a contacts search reads, besides the name. */
private val TEXT_PROPS = setOf("ORG", "EMAIL", "NICKNAME", "TITLE", "ADR", "NOTE", "RELATED", "X-ABRELATEDNAMES", "URL", "IMPP", "CATEGORIES")

class ContactsCapability(accounts: Accounts) : DavCapability("contacts", "Contacts (CardDAV)", "The owner's address books on their CardDAV server", accounts, Collection.Kind.ADDRESSBOOK, null) {
    override fun listWord() = "contact list"
    override fun defaultName(acc: Account) = acc.defaultContacts

    private class Card(val obj: DavObject, val list: Collection, val card: Component) {
        val name get() = card.text("FN")?.takeIf { it.isNotBlank() }
            ?: card.prop("N")?.value?.split(';')?.let { n -> listOf(n.getOrNull(1), n.getOrNull(0)).filter { !it.isNullOrBlank() }.joinToString(" ") }.orEmpty()
        val phones get() = card.all("TEL").map { Ical.unescape(it.value).removePrefix("tel:") }.filter { it.isNotBlank() }
        val emails get() = card.all("EMAIL").map { Ical.unescape(it.value).removePrefix("mailto:") }.filter { it.isNotBlank() }
        val org get() = card.prop("ORG")?.value?.split(';')?.firstOrNull()?.let(Ical::unescape)?.takeIf { it.isNotBlank() }
        val nickname get() = card.prop("NICKNAME")?.value?.split(Regex("(?<!\\\\),"))?.firstOrNull()?.let(Ical::unescape)?.trim()?.takeIf { it.isNotBlank() }

        /** A property's label: Apple's X-ABLabel in the same group ("_$!<Mother>!\$_", "Gym"), else its TYPE ("cell" → "mobile"). */
        fun label(p: Prop): String? {
            p.group?.let { g -> card.props.firstOrNull { it.group.equals(g, true) && it.name == "X-ABLABEL" }?.value }
                ?.let { return Ical.unescape(it).removePrefix("_$!<").removeSuffix(">!\$_").trim().lowercase().takeIf { it.isNotEmpty() } }
            val types = p.params.filterKeys { it == "TYPE" }.values.flatMap { it.split(',') }.map { it.trim().lowercase() }
                .filter { it.isNotEmpty() && it !in setOf("pref", "voice", "internet", "x400", "text", "uri") }
            return types.firstOrNull()?.let { when (it) { "cell" -> "mobile"; "x-mobile" -> "mobile"; else -> it.removePrefix("x-") } }
        }

        /** The relations on this card ("mother" to "Maria Pop"): vCard 4 RELATED and Apple's X-ABRELATEDNAMES. */
        val relations: List<Pair<String, String>> get() = card.props.filter { it.name == "RELATED" || it.name == "X-ABRELATEDNAMES" }.mapNotNull { p ->
            val v = Ical.unescape(p.value).trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            (label(p)?.let { jav.dcm.Relations.label(it) } ?: "related") to v
        }

        /** Every word on the card, for search (addresses, titles, nicknames and relations too). */
        val text get() = card.props.filter { it.name in TEXT_PROPS }.joinToString(" ") { Ical.unescape(it.value).replace(';', ' ') }
    }

    private fun cards(cs: List<Collection>) = cs.flatMap { c -> dav(c).cards(c).mapNotNull { o ->
        runCatching { Card(o, c, Ical.parse(o.data)) }.getOrNull()?.takeIf { it.card.name == "VCARD" && it.name.isNotBlank() } }
    }.also { all -> cardNames = cardNames + all.mapNotNull { c -> c.card.text("UID")?.let { it to c.name } } }

    private fun lists(a: JsonObject) = collections(a).let { cs -> given(a, "list")?.let { listOf(named(cs, it)) } ?: cs }
    private fun digits(s: String) = s.filter { it.isDigit() }

    private fun hit(c: Card, q: String): Boolean {
        val d = digits(q)
        return jav.dcm.SearchText.matches(c.name + " " + c.text, q) ||
            (d.length >= 4 && c.phones.any { digits(it).endsWith(d.takeLast(9)) })
    }

    /**
     * The people [phrase] means when it's a relation ("my mom", "my wife", "boss"; null when it isn't one): the relations on
     * the owner's own card (`me =` in caldav-accounts.conf) that fit, else cards whose nickname or name is that word ("Mom").
     */
    private fun byRelation(all: List<Card>, everyone: List<Card>, phrase: String): List<Card>? {
        if (jav.dcm.Relations.kinds(phrase) == null) return null
        val me = accounts.me.takeIf { it.isNotBlank() }?.let { m -> everyone.firstOrNull { jav.dcm.SearchText.same(it.name, m) } }
        val names = me?.relations.orEmpty().filter { (kind, _) -> jav.dcm.Relations.fits(phrase, kind) }.map { it.second }
        // vCard 4 may point at the other card ("urn:uuid:…") instead of naming them.
        val named = names.flatMap { n -> all.filter { c -> jav.dcm.SearchText.same(c.name, n) || n.removePrefix("urn:uuid:") == c.card.text("UID") } }
        if (named.isNotEmpty()) return named.distinctBy { it.obj.url }
        val word = jav.dcm.SearchText.words(phrase).filter { it != "my" }.joinToString(" ")
        return all.filter { c -> jav.dcm.SearchText.same(c.name, word) || c.nickname?.let { jav.dcm.SearchText.same(it, word) || jav.dcm.Relations.fits(phrase, it) } == true }
    }

    private fun resolve(a: JsonObject, who: String): Card {
        val all = cards(lists(a))
        val exact = all.filter { norm(it.name) == norm(who) }
        val pool = exact.ifEmpty { byRelation(all, cards(collections(JsonObject(emptyMap()))), who).orEmpty() }.ifEmpty { all.filter { hit(it, who) } }
        return when {
            pool.isEmpty() -> throw ActionException("no contact matches \"$who\"")
            pool.size > 1 && exact.size != 1 -> throw ActionException("several contacts match \"$who\": ${pool.take(6).joinToString { it.name }}. Which one?")
            else -> pool.first()
        }
    }

    /**
     * Everything a card holds (owner: "info like email, multiple phones, birthdays, relations between each other and
     * such"): phones and emails with their labels, company and job title, nickname, birthday and other dates, addresses,
     * relations ("mother: Maria Pop"), websites, chat handles, notes. Empty fields are left out.
     */
    private fun Card.map() = buildMap<String, Any?> {
        fun labelled(p: Prop, v: String) = label(p)?.let { "$v ($it)" } ?: v
        fun list(key: String, items: List<String>) = items.filter { it.isNotBlank() }.distinct().takeIf { it.isNotEmpty() }?.let { put(key, it) }
        put("name", name)
        nickname?.let { put("nickname", it) }
        list("phones", card.all("TEL").map { labelled(it, Ical.unescape(it.value).removePrefix("tel:")) })
        list("emails", card.all("EMAIL").map { labelled(it, Ical.unescape(it.value).removePrefix("mailto:")) })
        org?.let { put("organization", it) }
        card.text("TITLE")?.takeIf { it.isNotBlank() }?.let { put("job_title", it) }
        card.prop("BDAY")?.value?.let { put("birthday", date(it)) }
        list("dates", card.props.filter { it.name in setOf("ANNIVERSARY", "X-ANNIVERSARY", "X-ABDATE") }.map { p ->
            "${label(p) ?: if (p.name == "X-ABDATE") "date" else "anniversary"}: ${date(p.value)}" })
        list("addresses", card.all("ADR").map { p ->
            val parts = p.value.split(Regex("(?<!\\\\);")).map { Ical.unescape(it).replace('\n', ' ').trim() }.filter { it.isNotEmpty() }
            "${label(p) ?: "other"}: ${parts.joinToString(", ")}" })
        list("relations", relations.map { (k, v) -> "$k: ${v.removePrefix("urn:uuid:").let { u -> cardNames[u] ?: v }}" })
        list("websites", card.all("URL").map { Ical.unescape(it.value) })
        list("chat", card.all("IMPP").map { Ical.unescape(it.value) })
        card.text("NOTE")?.takeIf { it.isNotBlank() }?.let { put("notes", it.take(300)) }
        put("list", list.name)
    }

    /** UID → name of the cards last read, for relations that point at a card. */
    @Volatile private var cardNames: Map<String, String> = emptyMap()

    /** "19900315", "1990-03-15", "--0315" (no year) → "1990-03-15" / "--03-15". */
    private fun date(v: String): String {
        val b = v.trim().substringBefore('T')
        return when {
            b.length == 8 && b.all(Char::isDigit) -> "${b.take(4)}-${b.substring(4, 6)}-${b.takeLast(2)}"
            b.length == 6 && b.startsWith("--") -> "--${b.substring(2, 4)}-${b.takeLast(2)}"
            else -> b
        }
    }

    private fun split(s: String) = s.split(Regex("[,;]| and ")).map { it.trim() }.filter { it.isNotEmpty() }

    private fun setName(c: Component, name: String) {
        c.setText("FN", name)
        val parts = name.trim().split(Regex("\\s+"))
        c.set("N", if (parts.size == 1) Ical.escape(parts[0]) + ";;;;" else Ical.escape(parts.last()) + ";" + Ical.escape(parts.dropLast(1).joinToString(" ")) + ";;;")
    }

    private fun replace(c: Component, prop: String, values: List<String>, type: String) {
        c.props.removeAll { it.name == prop }
        values.forEach { c.props += Prop(prop, linkedMapOf("TYPE" to type), Ical.escape(it)) }
    }

    private fun fill(c: Component, a: JsonObject): List<String> {
        val changed = mutableListOf<String>()
        change(a, "name")?.takeIf { it.isNotEmpty() }?.let { setName(c, it); changed += "name" }
        change(a, "phone")?.let { replace(c, "TEL", split(it), "CELL"); changed += "phone" }
        change(a, "email")?.let { replace(c, "EMAIL", split(it), "INTERNET"); changed += "email" }
        given(a, "add_phone")?.let { split(it).forEach { p -> c.props += Prop("TEL", linkedMapOf("TYPE" to "CELL"), Ical.escape(p)) }; changed += "phone" }
        given(a, "add_email")?.let { split(it).forEach { e -> c.props += Prop("EMAIL", linkedMapOf("TYPE" to "INTERNET"), Ical.escape(e)) }; changed += "email" }
        given(a, "remove_phone")?.let { rm -> val ds = split(rm).map(::digits).filter { it.length >= 3 }
            c.props.removeAll { p -> p.name == "TEL" && ds.any { d -> digits(p.value).endsWith(d.takeLast(9)) } }; changed += "phone" }
        given(a, "remove_email")?.let { rm -> val es = split(rm).map { it.lowercase() }
            c.props.removeAll { p -> p.name == "EMAIL" && Ical.unescape(p.value).lowercase().removePrefix("mailto:") in es }; changed += "email" }
        change(a, "organization")?.let { c.set("ORG", it.ifEmpty { null }?.let(Ical::escape)); changed += "organization" }
        change(a, "notes")?.let { c.setText("NOTE", it.ifEmpty { null }); changed += "notes" }
        change(a, "birthday")?.let { b ->
            c.set("BDAY", b.ifEmpty { null }?.let { runCatching { LocalDate.parse(it.trim()) }.getOrElse { throw ActionException("birthday: use YYYY-MM-DD") }.toString() })
            changed += "birthday" }
        c.set("REV", Ical.now())
        return changed
    }

    override val actions = mapOf(
        "viewlists" to act { a ->
            val (cs, counts) = io { collections(a).let { cs -> cs to cards(cs).groupingBy { it.list.url }.eachCount() } }
            result("lists" to cs.map { c -> buildMap<String, Any?> {
                put("name", c.name); put("account", c.account); put("contacts", counts[c.url] ?: 0)
                if (isDefault(c)) put("new_contacts_go_here", true)
            } })
        },
        "viewcontacts" to act { a ->
            val q = given(a, "search")
            // "my mom", "my boss": the people the owner's own card names (else ones nicknamed so), before plain words.
            val found = io { cards(lists(a)).let { all ->
                q?.let { byRelation(all, if (given(a, "list") == null && given(a, "account") == null) all else cards(collections(JsonObject(emptyMap()))), it) }
                    ?.takeIf { it.isNotEmpty() } ?: all.filter { q == null || hit(it, q) } } }.sortedBy { it.name.lowercase() }
            // An exact name first (so "Ana" finds Ana before Anastasia).
            val ordered = q?.let { w -> found.sortedByDescending { jav.dcm.SearchText.same(it.name, w) || jav.dcm.SearchText.words(it.name).contains(jav.dcm.SearchText.key(w)) } } ?: found
            result("contacts" to ordered.take(a.intOr("limit", 30).coerceIn(1, 200)).map { it.map() }, "total" to found.size)
        },
        "createcontact" to act { a ->
            val name = a.str("name").trim().ifEmpty { throw ActionException("the contact needs a name") }
            val uid = UUID.randomUUID().toString()
            val c = Component("VCARD", mutableListOf(Prop("VERSION", value = "3.0"), Prop("UID", value = uid), Prop("PRODID", value = "-//Jav//Jav-Caldav//EN")))
            fill(c, a); setName(c, name)
            val list = io { target(a, "list").also { l -> dav(l).put(newUrl(l, uid, ".vcf"), c.serialize(), "text/vcard; charset=utf-8", null) } }
            val card = Card(DavObject("", null, ""), list, c)
            result("created" to name, "list" to list.name, "phones" to card.phones, "emails" to card.emails)
        },
        "editcontact" to act { a ->
            val (card, what) = io {
                val card = resolve(a, a.str("contact"))
                val what = fill(card.card, a).ifEmpty { throw ActionException("nothing to change") }
                dav(card.list).put(card.obj.url, card.card.serialize(), "text/vcard; charset=utf-8", card.obj.etag)
                card to what
            }
            result("changed" to card.name, "what" to what.distinct(), "now" to card.map())
        },
        "deletecontact" to act { a ->
            val card = io { resolve(a, a.str("contact")).also { dav(it.list).delete(it.obj.url, it.obj.etag) } }
            result("deleted" to card.name, "list" to card.list.name)
        },
    )
}
