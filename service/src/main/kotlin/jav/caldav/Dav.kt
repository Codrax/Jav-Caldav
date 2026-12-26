package jav.caldav

import org.w3c.dom.Element
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

class DavException(val status: Int, message: String) : IOException(message)

/** A calendar, task list or address book on the server. [components]: VEVENT / VTODO (empty for address books). */
data class Collection(val account: String, val url: String, val name: String, val kind: Kind, val components: Set<String>, val color: String? = null) {
    enum class Kind { CALENDAR, ADDRESSBOOK }
}

/** One object (an .ics or .vcf) with its ETag, for changes that don't overwrite someone else's. */
data class DavObject(val url: String, val etag: String?, val data: String)

/**
 * WebDAV for CalDAV (RFC 4791) and CardDAV (RFC 6352) on the JDK's HTTP client, Basic auth (an app password where the
 * server has them). Redirects are followed by hand so PROPFIND / REPORT stay PROPFIND / REPORT (.well-known answers 301).
 */
class Dav(private val user: String, password: String, private val timeoutS: Long = 30) {
    private val auth = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build()

    fun request(method: String, url: String, body: String? = null, headers: Map<String, String> = emptyMap(), depth: String? = null): HttpResponse<String> {
        var u = url
        repeat(6) {
            val b = HttpRequest.newBuilder(URI.create(u)).timeout(Duration.ofSeconds(timeoutS)).header("Authorization", auth).header("User-Agent", "Jav/0.1 (voice assistant)")
            depth?.let { b.header("Depth", it) }
            headers.forEach { (k, v) -> b.header(k, v) }
            if (body != null && "Content-Type" !in headers) b.header("Content-Type", "application/xml; charset=utf-8")
            b.method(method, if (body != null) HttpRequest.BodyPublishers.ofString(body) else HttpRequest.BodyPublishers.noBody())
            val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
            if (r.statusCode() in 300..399) { u = URI.create(u).resolve(r.headers().firstValue("Location").orElse(u)).toString(); return@repeat }
            if (r.statusCode() == 401) throw DavException(401, "login refused (user or password wrong; some servers need an app password)")
            if (r.statusCode() !in 200..299) throw DavException(r.statusCode(), "$method ${URI.create(u).path}: HTTP ${r.statusCode()}")
            return r
        }
        throw DavException(0, "too many redirects from $url")
    }

    /** A multistatus answer as (href → the first OK propstat's prop element). */
    fun multistatus(xml: String): List<Pair<String, Element>> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            .newDocumentBuilder().parse(xml.byteInputStream())
        val out = mutableListOf<Pair<String, Element>>()
        val rs = doc.getElementsByTagNameNS(DAV, "response")
        for (i in 0 until rs.length) {
            val r = rs.item(i) as Element
            val href = r.first(DAV, "href")?.textContent?.trim() ?: continue
            val stats = r.childElements().filter { it.localName == "propstat" }
            val ok = stats.firstOrNull { (it.first(DAV, "status")?.textContent ?: "200").contains(" 200") } ?: stats.firstOrNull() ?: continue
            ok.first(DAV, "prop")?.let { out += href to it }
        }
        return out
    }

    fun propfind(url: String, depth: String, props: String): List<Pair<String, Element>> {
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="$CALDAV" xmlns:cr="$CARDDAV" xmlns:a="http://apple.com/ns/ical/"><d:prop>$props</d:prop></d:propfind>"""
        val r = request("PROPFIND", url, body, depth = depth)
        return multistatus(r.body()).map { (h, p) -> URI.create(r.uri().toString()).resolve(h).toString() to p }
    }

    fun report(url: String, body: String): List<DavObject> {
        val r = request("REPORT", url, body, depth = "1")
        return multistatus(r.body()).mapNotNull { (h, p) ->
            val data = (p.first(CALDAV, "calendar-data") ?: p.first(CARDDAV, "address-data"))?.textContent ?: return@mapNotNull null
            DavObject(URI.create(r.uri().toString()).resolve(h).toString(), p.first(DAV, "getetag")?.textContent?.trim(), data)
        }
    }

    /** Finds the calendars, task lists and address books under [base] (and [contactsBase] for CardDAV, when apart). */
    fun discover(account: String, base: String, contactsBase: String?): List<Collection> {
        val out = mutableListOf<Collection>()
        fun principal(start: String, wellKnown: String): String? {
            val tries = listOf(start, URI.create(start).resolve("/.well-known/$wellKnown").toString()).distinct()
            for (t in tries) runCatching {
                propfind(t, "0", "<d:current-user-principal/>").firstOrNull()?.second?.first(DAV, "current-user-principal")?.first(DAV, "href")?.textContent?.trim()
                    ?.let { return URI.create(t).resolve(it).toString() }
            }.onFailure { if (it is DavException && it.status == 401) throw it }
            return null
        }
        fun homes(p: String, prop: String, ns: String): List<String> = runCatching {
            val name = prop.substringAfter(':').substringBefore('/').trim()
            propfind(p, "0", prop).firstOrNull()?.second?.first(ns, name)?.childElements()?.filter { it.localName == "href" && it.namespaceURI == DAV }
                ?.map { URI.create(p).resolve(it.textContent.trim()).toString() }.orEmpty()
        }.getOrDefault(emptyList())

        val calPrincipal = principal(base, "caldav")
        val cardPrincipal = if (contactsBase.isNullOrBlank()) calPrincipal ?: principal(base, "carddav") else principal(contactsBase, "carddav")
        val props = "<d:resourcetype/><d:displayname/><c:supported-calendar-component-set/><a:calendar-color/>"
        for (home in calPrincipal?.let { homes(it, "<c:calendar-home-set/>", CALDAV) }.orEmpty()) {
            for ((href, p) in propfind(home, "1", props)) {
                val types = p.first(DAV, "resourcetype")?.childElements()?.map { it.localName }.orEmpty()
                if ("calendar" !in types) continue
                val comps = p.first(CALDAV, "supported-calendar-component-set")?.childElements()?.mapNotNull { it.getAttribute("name").takeIf { n -> n.isNotEmpty() } }?.toSet()
                    ?: setOf("VEVENT", "VTODO")
                out += Collection(account, href, p.first(DAV, "displayname")?.textContent?.trim().orEmpty().ifEmpty { href.trimEnd('/').substringAfterLast('/') },
                    Collection.Kind.CALENDAR, comps.ifEmpty { setOf("VEVENT", "VTODO") }, p.first("http://apple.com/ns/ical/", "calendar-color")?.textContent)
            }
        }
        for (home in cardPrincipal?.let { homes(it, "<cr:addressbook-home-set/>", CARDDAV) }.orEmpty()) {
            for ((href, p) in propfind(home, "1", "<d:resourcetype/><d:displayname/>")) {
                if (p.first(DAV, "resourcetype")?.childElements()?.none { it.localName == "addressbook" } != false) continue
                out += Collection(account, href, p.first(DAV, "displayname")?.textContent?.trim().orEmpty().ifEmpty { href.trimEnd('/').substringAfterLast('/') },
                    Collection.Kind.ADDRESSBOOK, emptySet())
            }
        }
        if (calPrincipal == null && cardPrincipal == null) throw DavException(404, "no CalDAV / CardDAV account found at $base")
        return out
    }

    /** Every VEVENT / VTODO in a calendar, optionally only those touching [from]..[to] (UTC "yyyyMMddTHHmmssZ"). */
    fun calendarObjects(c: Collection, component: String, from: String? = null, to: String? = null): List<DavObject> {
        val range = if (from != null && to != null) """<c:time-range start="$from" end="$to"/>""" else ""
        return report(c.url, """<?xml version="1.0" encoding="utf-8"?><c:calendar-query xmlns:d="DAV:" xmlns:c="$CALDAV"><d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="$component">$range</c:comp-filter></c:comp-filter></c:filter></c:calendar-query>""")
    }

    fun cards(c: Collection): List<DavObject> = report(c.url,
        """<?xml version="1.0" encoding="utf-8"?><cr:addressbook-query xmlns:d="DAV:" xmlns:cr="$CARDDAV"><d:prop><d:getetag/><cr:address-data/></d:prop></cr:addressbook-query>""")

    fun put(url: String, data: String, contentType: String, etag: String?) =
        request("PUT", url, data, mapOf("Content-Type" to contentType) + if (etag != null) mapOf("If-Match" to etag) else mapOf("If-None-Match" to "*"))

    fun delete(url: String, etag: String?) = request("DELETE", url, null, if (etag != null) mapOf("If-Match" to etag) else emptyMap())

    companion object {
        const val DAV = "DAV:"
        const val CALDAV = "urn:ietf:params:xml:ns:caldav"
        const val CARDDAV = "urn:ietf:params:xml:ns:carddav"
    }
}

internal fun Element.childElements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
internal fun Element.first(ns: String, name: String): Element? {
    val l = getElementsByTagNameNS(ns, name)
    return if (l.length > 0) l.item(0) as Element else null
}
