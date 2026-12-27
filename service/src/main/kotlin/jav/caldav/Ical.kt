package jav.caldav

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * iCalendar (RFC 5545) and vCard (RFC 6350 / 2426) as a tree of components with properties. Edits change properties in
 * place and keep everything else (so another app's fields survive Jav's changes).
 */
class Prop(var name: String, val params: MutableMap<String, String> = linkedMapOf(), var value: String, var group: String? = null) {
    fun param(k: String) = params[k.uppercase()]
    override fun toString() = buildString {
        group?.let { append(it).append('.') }
        append(name)
        params.forEach { (k, v) -> append(';').append(k).append('=').append(if (Regex("[:;,]").containsMatchIn(v)) "\"$v\"" else v) }
        append(':').append(value)
    }
}

class Component(var name: String, val props: MutableList<Prop> = mutableListOf(), val children: MutableList<Component> = mutableListOf()) {
    fun prop(n: String) = props.firstOrNull { it.name == n.uppercase() }
    fun all(n: String) = props.filter { it.name == n.uppercase() }
    fun text(n: String) = prop(n)?.value?.let(Ical::unescape)
    fun set(n: String, value: String?, params: Map<String, String> = emptyMap()) {
        props.removeAll { it.name == n.uppercase() }
        if (value != null) props += Prop(n.uppercase(), LinkedHashMap(params), value)
    }
    fun setText(n: String, value: String?) = set(n, value?.let(Ical::escape))
    fun child(n: String) = children.firstOrNull { it.name == n.uppercase() }
    fun childrenNamed(n: String) = children.filter { it.name == n.uppercase() }

    fun write(sb: StringBuilder) {
        sb.append(Ical.fold("BEGIN:$name"))
        props.forEach { sb.append(Ical.fold(it.toString())) }
        children.forEach { it.write(sb) }
        sb.append(Ical.fold("END:$name"))
    }
    fun serialize(): String = StringBuilder().also { write(it) }.toString()
}

object Ical {
    fun unescape(s: String) = s.replace(Regex("""\\([\\;,nN])""")) { when (it.groupValues[1]) { "n", "N" -> "\n"; else -> it.groupValues[1] } }
    fun escape(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")

    /** Lines longer than 75 octets are folded (CRLF + space), never inside a UTF-8 character. */
    fun fold(line: String): String {
        val b = line.toByteArray(Charsets.UTF_8)
        if (b.size <= 75) return "$line\r\n"
        val sb = StringBuilder(); var start = 0; var limit = 75
        while (start < b.size) {
            var end = minOf(start + limit, b.size)
            while (end < b.size && (b[end].toInt() and 0xC0) == 0x80) end--
            sb.append(String(b, start, end - start, Charsets.UTF_8)).append("\r\n")
            if (end < b.size) sb.append(' ')
            start = end; limit = 74
        }
        return sb.toString()
    }

    fun parse(text: String): Component {
        val lines = mutableListOf<String>()
        for (raw in text.replace("\r\n", "\n").replace("\r", "\n").split('\n')) {
            if ((raw.startsWith(" ") || raw.startsWith("\t")) && lines.isNotEmpty()) lines[lines.size - 1] += raw.substring(1)
            else if (raw.isNotEmpty()) lines += raw
        }
        val stack = ArrayDeque<Component>(); var root: Component? = null
        for (l in lines) {
            val p = line(l) ?: continue
            when (p.name) {
                "BEGIN" -> { val c = Component(p.value.uppercase()); stack.lastOrNull()?.children?.add(c) ?: run { root = c }; stack.addLast(c) }
                "END" -> { if (stack.isNotEmpty()) stack.removeLast() }
                else -> stack.lastOrNull()?.props?.add(p)
            }
        }
        return root ?: throw IllegalArgumentException("not iCalendar / vCard data")
    }

    private fun line(l: String): Prop? {
        // name;param=value;param="a:b":value — the first ':' outside quotes ends the name part.
        var i = 0; var q = false
        while (i < l.length) { val c = l[i]; if (c == '"') q = !q; if (c == ':' && !q) break; i++ }
        if (i >= l.length) return null
        val head = l.substring(0, i); val value = l.substring(i + 1)
        val parts = Regex(""";(?=(?:[^"]*"[^"]*")*[^"]*$)""").split(head)
        val params = linkedMapOf<String, String>()
        parts.drop(1).forEach { p -> val j = p.indexOf('='); if (j > 0) params[p.substring(0, j).uppercase()] = p.substring(j + 1).trim('"') }
        // vCard groups ("item1.TEL" + "item1.X-ABLabel": Apple's labels) are kept, and written back the same.
        return Prop(parts[0].substringAfterLast('.').uppercase(), params, value, parts[0].substringBeforeLast('.', "").ifEmpty { null })
    }

    // --- dates ---

    private val BASIC = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    private val DAY = DateTimeFormatter.BASIC_ISO_DATE

    /** A DTSTART / DUE / DTEND → (local time in [zone], all day). TZID zones, UTC and floating times all read. */
    fun time(p: Prop?, zone: ZoneId): Pair<LocalDateTime, Boolean>? {
        val v = p?.value?.trim() ?: return null
        return runCatching {
            if (p.param("VALUE") == "DATE" || v.length == 8) LocalDate.parse(v.take(8), DAY).atStartOfDay() to true
            else {
                val ldt = LocalDateTime.parse(v.removeSuffix("Z").take(15), BASIC)
                val z = when { v.endsWith("Z") -> ZoneOffset.UTC; else -> p.param("TZID")?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone }
                ldt.atZone(z).withZoneSameInstant(zone).toLocalDateTime() to false
            }
        }.getOrNull()
    }

    fun utc(t: LocalDateTime, zone: ZoneId): String = t.atZone(zone).withZoneSameInstant(ZoneOffset.UTC).format(BASIC) + "Z"
    fun day(d: LocalDate): String = d.format(DAY)
    fun now(): String = Instant.now().atZone(ZoneOffset.UTC).format(BASIC) + "Z"

    /** "-PT10M", "-P1D", "PT0S", "-P1W" → minutes before (positive = before). */
    fun triggerMinutes(v: String): Int? {
        val m = Regex("""^([+-]?)P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$""").find(v.trim()) ?: return null
        val g = m.groupValues
        val mins = (g[2].toIntOrNull() ?: 0) * 10080 + (g[3].toIntOrNull() ?: 0) * 1440 + (g[4].toIntOrNull() ?: 0) * 60 + (g[5].toIntOrNull() ?: 0)
        return if (g[1] == "-") mins else -mins
    }
    fun trigger(minutesBefore: Int): String = when {
        minutesBefore == 0 -> "PT0S"
        minutesBefore % 1440 == 0 -> "-P${minutesBefore / 1440}D"
        minutesBefore % 60 == 0 -> "-PT${minutesBefore / 60}H"
        else -> "-PT${minutesBefore}M"
    }

    /**
     * Occurrences of an event with an RRULE between [from] and [to] (local times): DAILY / WEEKLY (BYDAY) / MONTHLY /
     * YEARLY with INTERVAL, COUNT, UNTIL, EXDATE. Enough for birthdays, weekly meetings and the like.
     */
    fun occurrences(start: LocalDateTime, rrule: String, exdates: Set<LocalDateTime>, from: LocalDateTime, to: LocalDateTime, zone: ZoneId): List<LocalDateTime> {
        val r = rrule.split(';').mapNotNull { p -> p.split('=').takeIf { it.size == 2 }?.let { it[0].uppercase() to it[1] } }.toMap()
        val freq = r["FREQ"] ?: return listOf(start)
        val interval = r["INTERVAL"]?.toLongOrNull()?.coerceAtLeast(1) ?: 1
        val count = r["COUNT"]?.toIntOrNull()
        val until = r["UNTIL"]?.let { u -> time(Prop("UNTIL", value = u), zone)?.first?.let { if (u.length == 8) it.plusDays(1).minusSeconds(1) else it } }
        val days = r["BYDAY"]?.split(',')?.mapNotNull { d -> mapOf("MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY,
            "TH" to DayOfWeek.THURSDAY, "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY)[d.takeLast(2)] }.orEmpty()
        val out = mutableListOf<LocalDateTime>(); var n = 0
        // Without COUNT, whole periods before [from] can be skipped (a birthday since 1990).
        val unit = when (freq) { "DAILY" -> ChronoUnit.DAYS; "WEEKLY" -> ChronoUnit.WEEKS; "MONTHLY" -> ChronoUnit.MONTHS; else -> ChronoUnit.YEARS }
        var period = if (count == null && from.isAfter(start)) (unit.between(start, from) / interval - 1).coerceAtLeast(0) else 0L
        val last = period + 5000
        while (period < last) {
            val base = when (freq) { "DAILY" -> start.plusDays(period * interval); "WEEKLY" -> start.plusWeeks(period * interval)
                "MONTHLY" -> start.plusMonths(period * interval); "YEARLY" -> start.plusYears(period * interval); else -> return listOf(start) }
            val inPeriod = if (freq == "WEEKLY" && days.isNotEmpty()) {
                val monday = base.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                days.sorted().map { monday.with(TemporalAdjusters.nextOrSame(it)).atTime(start.toLocalTime()) }.filter { !it.isBefore(start) }
            } else listOf(base)
            for (t in inPeriod) {
                if (until != null && t.isAfter(until)) return out
                n++
                if (count != null && n > count) return out
                if (!t.isBefore(from) && t.isBefore(to) && t !in exdates) out += t
                if (!t.isBefore(to)) return out
            }
            period++
        }
        return out
    }
}
