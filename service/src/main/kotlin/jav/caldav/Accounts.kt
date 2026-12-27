package jav.caldav

import jav.dcm.ActionException
import java.io.File

data class Account(val id: String, val url: String, val user: String, val password: String, val contactsUrl: String = "",
                   val defaultCalendar: String = "", val defaultTasks: String = "", val defaultContacts: String = "") {
    val dav by lazy { Dav(user, password) }
}

/**
 * caldav-accounts.conf (private: passwords), one [section] per account, `default =` on top: the account new events,
 * tasks and contacts go to when none is named.
 *   [nextcloud]
 *   url = https://cloud.example.com/remote.php/dav
 *   user = me
 *   password = an app password
 *   # contacts_url = …   (CardDAV elsewhere, e.g. iCloud's contacts.icloud.com)
 *   # default_calendar = Personal · default_tasks = Tasks · default_contacts = Contacts
 */
class Accounts(val file: File) {
    @Volatile var all: List<Account> = emptyList(); private set
    @Volatile var defaultId = ""; private set
    /** The owner's time zone (`timezone =` on top; else this machine's): dates said to Jav are read in it. */
    @Volatile var zone: java.time.ZoneId = java.time.ZoneId.systemDefault(); private set
    @Volatile var problems: List<String> = emptyList(); private set
    /** The owner's own contact card (`me =` on top): its relations make "call my mom" work. */
    @Volatile var me = ""; private set
    private var stamp = -1L
    /** Collections per account, found once (and again with [refresh]). */
    private val found = java.util.concurrent.ConcurrentHashMap<String, List<Collection>>()

    init {
        if (!file.exists()) {
            file.writeText(TEMPLATE)
            runCatching { java.nio.file.Files.setPosixFilePermissions(file.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        }
        reload()
    }

    @Synchronized fun reload() {
        if (file.lastModified() == stamp) return
        stamp = file.lastModified()
        val top = mutableMapOf<String, String>(); val sections = linkedMapOf<String, MutableMap<String, String>>()
        var cur: MutableMap<String, String> = top
        for (raw in file.readLines()) {
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            if (l.startsWith("[") && l.endsWith("]")) { cur = sections.getOrPut(l.drop(1).dropLast(1).trim().lowercase()) { mutableMapOf() }; continue }
            val i = l.indexOf('='); if (i > 0) cur[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val bad = mutableListOf<String>()
        all = sections.mapNotNull { (id, m) ->
            val url = m["url"]?.takeIf { it.startsWith("http") } ?: run { bad += "[$id]: no url (https://…)"; return@mapNotNull null }
            val user = m["user"] ?: run { bad += "[$id]: no user"; return@mapNotNull null }
            val pw = m["password"] ?: run { bad += "[$id]: no password"; return@mapNotNull null }
            Account(id, url, user, pw, m["contacts_url"].orEmpty(), m["default_calendar"].orEmpty(), m["default_tasks"].orEmpty(), m["default_contacts"].orEmpty())
        }
        defaultId = top["default"]?.lowercase().orEmpty()
        me = top["me"].orEmpty()
        zone = top["timezone"]?.let { z -> runCatching { java.time.ZoneId.of(z) }.getOrElse { bad += "timezone \"$z\" unknown (use e.g. Europe/Bucharest)"; null } }
            ?: java.time.ZoneId.systemDefault()
        problems = bad
        found.clear()
    }

    val default get() = all.firstOrNull { it.id == defaultId } ?: all.firstOrNull()

    fun pick(named: String?): List<Account> {
        reload()
        if (all.isEmpty()) throw ActionException("no CalDAV accounts yet: add one to ${file.name}")
        val n = named?.trim()?.lowercase()?.removePrefix("my ")?.removeSuffix(" account")?.takeIf { it.isNotEmpty() && it !in setOf("all", "any", "every") } ?: return all
        return listOfNotNull(all.firstOrNull { it.id == n } ?: all.firstOrNull { it.id.contains(n) || n.contains(it.id) })
            .ifEmpty { throw ActionException("no CalDAV account called \"$named\" (accounts: ${all.joinToString { it.id }})") }
    }

    /** Every collection of [list]'s accounts; an account that fails is left out and its error kept. */
    fun collections(list: List<Account> = all, errors: MutableList<String>? = null): List<Collection> = list.flatMap { a ->
        found[a.id] ?: runCatching { a.dav.discover(a.id, a.url, a.contactsUrl.ifBlank { null }) }
            .onFailure { errors?.add("${a.id}: ${it.message}") }.getOrNull()?.also { found[a.id] = it }.orEmpty()
    }

    fun refresh(a: Account) { found.remove(a.id) }

    companion object {
        const val TEMPLATE = """# Jav's CalDAV / CardDAV accounts (private: passwords; never share or commit this file).
# One [section] per account; its name is what you call it. Calendars, task lists and address books are found on the
# server. Use an app password where the server has them (Nextcloud, iCloud, Fastmail…).
#
# default = nextcloud      the account new events, tasks and contacts go to when you don't name one
# timezone = Europe/Bucharest   (optional: yours, when this machine's is different)
# me = Your Name           (optional: your own contact card; its relations (mother, wife, manager…) let Jav find
#                          "my mom", "my boss")
#
# [nextcloud]
# url = https://cloud.example.com/remote.php/dav
# user = you
# password = an app password
# contacts_url = …         (optional: CardDAV somewhere else, e.g. https://contacts.icloud.com)
# default_calendar = Personal
# default_tasks = Tasks
# default_contacts = Contacts
"""
    }
}
