package com.monroeworld.dirduo.net

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.parentPath
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

data class MediaServer(val name: String, val control: String, val udn: String)

private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followRedirects(false).build()

private fun xml(b: ByteArray): Element {
    val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }; isExpandEntityReferences = false }
    return try { f.newDocumentBuilder().parse(b.inputStream()).documentElement } catch (e: org.xml.sax.SAXException) { throw IOException("The media server sent something unreadable", e) }
}
private fun Element.all(n: String) = getElementsByTagNameNS("*", n).let { l -> (0 until l.length).map { l.item(it) as Element } }
private fun Element.text(n: String) = all(n).firstOrNull()?.textContent?.trim()

/** Asks the network which media servers are there. Blocks for about three seconds. */
fun findMediaServers(): List<MediaServer> {
    val places = LinkedHashMap<String, InetAddress>()
    DatagramSocket().use { s ->
        s.soTimeout = 500
        val ask = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n".toByteArray()
        repeat(2) { s.send(DatagramPacket(ask, ask.size, InetAddress.getByName("239.255.255.250"), 1900)) }
        val end = System.nanoTime() + 3_000_000_000
        val b = ByteArray(4096)
        while (System.nanoTime() < end && places.size < 64) {
            val p = DatagramPacket(b, b.size)
            try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
            String(b, 0, p.length).lines().firstOrNull { it.startsWith("location:", true) }?.let { places[it.substringAfter(':').trim()] = p.address }
        }
    }
    return places.mapNotNull { (l, from) -> runCatching { describe(l, from) }.getOrNull() }.distinctBy { it.udn }
}

/** A reply may only describe the machine that sent it, so nobody can point this device at someone else's address. */
internal fun describe(location: String, from: InetAddress?): MediaServer? {
    val u = location.toHttpUrlOrNull() ?: return null
    if (from != null && InetAddress.getByName(u.host) != from) return null
    val e = http.newCall(Request.Builder().url(u).build()).execute().use { r -> if (!r.isSuccessful) return null; xml(r.peekBody(1_000_000).bytes()) }
    val s = e.all("service").firstOrNull { it.text("serviceType")?.contains(":ContentDirectory:") == true } ?: return null
    val base = e.text("URLBase")?.toHttpUrlOrNull()?.takeIf { it.host == u.host } ?: u
    val c: HttpUrl = base.resolve(s.text("controlURL") ?: return null)?.takeIf { it.host == u.host } ?: return null
    return MediaServer(e.text("friendlyName")?.take(60)?.ifEmpty { null } ?: u.host, c.toString(), e.text("UDN") ?: location)
}

private class Item(val node: Node, val id: String, val url: String?)

/** A media server's library as read-only folders. */
class DlnaFileSystem(private val m: MediaServer) : FileSystem {
    override val id = "dlna:${m.udn}"
    override val label = m.name
    override val writable = false
    private val seen = ConcurrentHashMap<String, Item>().apply { put("/", Item(Node("/", true), "0", null)) }

    private fun item(path: String): Item = seen[path] ?: run { list(parentPath(path)); seen[path] ?: throw IOException("Not on this server any more") }

    override fun list(path: String): List<Node> {
        val id = item(path).id
        val out = ArrayList<Item>()
        val used = HashSet<String>()
        while (out.size < 20_000) {
            val (found, total) = browse(id, out.size)
            if (found.isEmpty()) break
            found.forEach { e ->
                val res = e.all("res").firstOrNull()
                val dir = e.localName == "container"
                val ext = if (dir) "" else extension(res?.getAttribute("protocolInfo").orEmpty(), res?.textContent.orEmpty())
                // Titles aren't file names: they repeat, and can hold slashes.
                val base = (e.text("title") ?: "Untitled").map { if (it == '/' || it == '\\' || it.isISOControl()) '-' else it }.joinToString("").trim().trim('.').ifEmpty { "Untitled" }.take(150)
                val stem = if (ext.isNotEmpty() && base.endsWith(".$ext", true)) base.dropLast(ext.length + 1) else base
                val dot = if (ext.isEmpty()) "" else ".$ext"
                var name = stem + dot
                var i = 2
                while (!used.add(name)) name = "$stem ($i)$dot".also { i++ }
                out += Item(Node(joinPath(path, name), dir, res?.getAttribute("size")?.toLongOrNull() ?: 0), e.getAttribute("id"), res?.textContent?.trim())
            }
            if (out.size >= total) break
        }
        out.forEach { seen[it.node.path] = it }
        return out.map { it.node }
    }

    private fun browse(id: String, start: Int): Pair<List<Element>, Int> {
        val safe = id.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><ObjectID>$safe</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter><StartingIndex>$start</StartingIndex><RequestedCount>500</RequestedCount><SortCriteria></SortCriteria></u:Browse></s:Body></s:Envelope>"""
        val r = Request.Builder().url(m.control).header("SOAPAction", "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"").post(body.toByteArray().toRequestBody("text/xml; charset=\"utf-8\"".toMediaType())).build()
        val e = http.newCall(r).execute().use { a -> if (!a.isSuccessful) throw IOException("${m.name} said ${a.code}"); xml(a.body!!.bytes()) }
        val inner = xml((e.text("Result") ?: throw IOException("${m.name} sent no list")).toByteArray())
        val kids = inner.childNodes
        return (0 until kids.length).mapNotNull { kids.item(it) as? Element }.filter { it.localName == "container" || it.localName == "item" } to (e.text("TotalMatches")?.toIntOrNull()?.takeIf { it > 0 } ?: Int.MAX_VALUE)
    }

    private fun extension(info: String, url: String): String = when (info.split(':').getOrElse(2) { "" }.substringBefore(';').lowercase()) {
        "audio/mpeg" -> "mp3"; "audio/flac", "audio/x-flac" -> "flac"; "audio/mp4", "audio/x-m4a" -> "m4a"; "audio/ogg" -> "ogg"; "audio/wav", "audio/x-wav" -> "wav"
        "video/mp4" -> "mp4"; "video/x-matroska" -> "mkv"; "video/webm" -> "webm"; "video/mpeg", "video/vnd.dlna.mpeg-tts" -> "ts"; "video/x-msvideo", "video/avi" -> "avi"; "video/quicktime" -> "mov"
        "image/jpeg" -> "jpg"; "image/png" -> "png"
        else -> url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) }?.lowercase() ?: ""
    }

    override fun stat(path: String) = runCatching { item(path).node }.getOrNull()?.let { n ->
        if (n.isDir || n.size > 0) n else seen[path]?.url?.let { u -> runCatching { http.newCall(Request.Builder().url(u).head().build()).execute().use { it.header("Content-Length")?.toLongOrNull() } }.getOrNull() }?.let { n.copy(size = it) } ?: n
    }
    override fun read(path: String, offset: Long): InputStream {
        val u = item(path).url?.toHttpUrlOrNull() ?: throw IOException("The server gives no file for this")
        val r = http.newCall(Request.Builder().url(u).apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()).execute()
        if (!r.isSuccessful) { r.close(); throw IOException("${m.name} said ${r.code}") }
        val i = r.body!!.byteStream()
        if (offset > 0 && r.code != 206) { var n = offset; while (n > 0) { val k = i.skip(n); if (k <= 0) break; n -= k } }
        return object : FilterInputStream(i) { override fun close() = r.close() }
    }
    private fun no(): Nothing = throw IOException("Media servers are read-only")
    override fun write(path: String): OutputStream = no()
    override fun mkdir(path: String): Unit = no()
    override fun delete(path: String): Unit = no()
    override fun rename(from: String, to: String): Unit = no()
}
