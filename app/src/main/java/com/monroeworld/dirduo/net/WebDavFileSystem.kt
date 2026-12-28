package com.monroeworld.dirduo.net

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread

class WebDavFileSystem(private val s: Server) : FileSystem {
    override val id = "dav:${s.id}"
    override val label = s.title
    override val writable = true
    // Redirects stay off so the password can't be carried to another host.
    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followRedirects(false).build()

    private fun url(path: String, dir: Boolean = false): HttpUrl {
        val b = HttpUrl.Builder().scheme(if (s.tls) "https" else "http").host(s.host).port(s.port)
        (s.folder.split('/') + path.split('/')).filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
        if (dir) b.addPathSegment("")
        return b.build()
    }

    private fun send(method: String, u: HttpUrl, body: RequestBody? = null, vararg headers: Pair<String, String>): Response {
        val r = Request.Builder().url(u).method(method, body)
        if (s.user.isNotEmpty()) r.header("Authorization", Credentials.basic(s.user, s.password, Charsets.UTF_8))
        headers.forEach { (k, v) -> r.header(k, v) }
        return http.newCall(r.build()).execute()
    }

    private fun Response.must(): Response {
        if (isSuccessful) return this
        close()
        throw IOException(when (code) {
            401, 403 -> "${s.title} didn't allow that"
            404 -> "Not found"
            405, 409, 412 -> "Already there, or its folder is missing"
            507 -> "${s.title} is full"
            in 300..399 -> "The server moved this address. Check the folder in its settings."
            else -> "Server said $code"
        })
    }

    private fun find(path: String, depth: String, dir: Boolean): List<Pair<String, Node>>? {
        val ask = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""
        val r = send("PROPFIND", url(path, dir), ask.toRequestBody("application/xml".toMediaType()), "Depth" to depth)
        if (r.code == 404) { r.close(); return null }
        return r.must().use { parseDav(it.body!!.byteStream(), path) }
    }

    override fun list(path: String): List<Node> {
        val me = url(path).pathSegments.filter { it.isNotEmpty() }
        return (find(path, "1", true) ?: throw IOException("Not found")).filter { (href, _) ->
            URI(href).rawPath.trim('/').split('/').filter { it.isNotEmpty() }.size == me.size + 1
        }.map { it.second }
    }
    override fun stat(path: String): Node? = if (path == "/") Node("/", true) else find(path, "0", false)?.firstOrNull()?.second?.copy(path = path)
    override fun read(path: String, offset: Long): InputStream {
        val r = send("GET", url(path), null, *(if (offset > 0) arrayOf("Range" to "bytes=$offset-") else emptyArray())).must()
        val i = r.body!!.byteStream()
        if (offset > 0 && r.code != 206) { var n = offset; while (n > 0) { val k = i.skip(n); if (k <= 0) break; n -= k } }
        return object : FilterInputStream(i) { override fun close() = r.close() }
    }

    override fun write(path: String): OutputStream {
        val pipe = PipedInputStream(256 * 1024)
        val out = PipedOutputStream(pipe)
        val result = CompletableFuture<Unit>()
        thread(name = "dav-put") {
            try {
                send("PUT", url(path), object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) {
                        val b = ByteArray(64 * 1024)
                        while (true) { val n = pipe.read(b); if (n < 0) break; sink.write(b, 0, n) }
                    }
                }).must().close()
                result.complete(Unit)
            } catch (e: Throwable) { result.completeExceptionally(e) } finally { pipe.close() }
        }
        return object : OutputStream() {
            private var shut = false
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) =
                try { out.write(b, off, len) } catch (e: IOException) { throw if (result.isCompletedExceptionally) cause() else e }
            override fun close() { if (shut) return; shut = true; runCatching { out.close() }; try { result.get() } catch (e: ExecutionException) { throw cause() } }
            private fun cause(): IOException = try { result.get(); IOException("Upload stopped") } catch (e: ExecutionException) { e.cause as? IOException ?: IOException(e.cause) }
        }
    }
    override fun mkdir(path: String) { send("MKCOL", url(path, true)).must().close() }
    override fun delete(path: String) {
        val dir = stat(path)?.isDir ?: throw IOException("Already gone")
        // WebDAV deletes whole trees; the job engine must have emptied it first.
        if (dir && list(path).isNotEmpty()) throw IOException("Folder isn't empty")
        send("DELETE", url(path, dir)).must().close()
    }
    override fun rename(from: String, to: String) { val dir = stat(from)?.isDir == true; send("MOVE", url(from, dir), null, "Destination" to url(to, dir).toString(), "Overwrite" to "F").must().close() }
}

/** Pairs of href and node, with the node placed under [dir]. */
internal fun parseDav(xml: InputStream, dir: String): List<Pair<String, Node>> {
    val f = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        // A server has no business sending a DTD, and entity tricks live there. Android's parser lacks the switch and ignores external entities.
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        isExpandEntityReferences = false
    }
    val doc = try { f.newDocumentBuilder().parse(xml) } catch (e: org.xml.sax.SAXException) { throw IOException("That address isn't a WebDAV server", e) }
    fun Element.first(n: String) = getElementsByTagNameNS("DAV:", n).item(0) as? Element
    val day = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
    val all = doc.getElementsByTagNameNS("DAV:", "response")
    return (0 until all.length).mapNotNull { i ->
        val e = all.item(i) as Element
        val href = e.first("href")?.textContent?.trim() ?: return@mapNotNull null
        val path = runCatching { URI(href).path }.getOrNull() ?: return@mapNotNull null
        val name = path.trimEnd('/').substringAfterLast('/')
        if (name.isNotEmpty() && !isSafeName(name)) return@mapNotNull null
        val isDir = e.first("collection") != null
        href to Node(if (name.isEmpty()) dir else joinPath(dir, name), isDir, if (isDir) 0 else e.first("getcontentlength")?.textContent?.trim()?.toLongOrNull() ?: 0,
            e.first("getlastmodified")?.textContent?.let { t -> runCatching { day.parse(t.trim())!!.time }.getOrNull() } ?: 0)
    }
}
