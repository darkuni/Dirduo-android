package com.monroeworld.dirduo.web

import com.monroeworld.dirduo.vfs.Jail
import com.monroeworld.dirduo.vfs.naturalCompare
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * Files in a PC's browser. Every start makes a new PIN, and only a browser that typed it gets a session.
 * This is plain HTTP, because browsers reject certificates made at home, so it's meant for networks you trust.
 */
class WebServer(roots: () -> Map<String, File>, private val page: String, val pin: String = newPin(), port: Int = 0) : Closeable {
    private val jail = Jail(roots)
    private val roots = roots
    private val socket = ServerSocket(port)
    val port: Int get() = socket.localPort
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val slots = Semaphore(24)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val misses = ConcurrentHashMap<InetAddress, Int>()
    @Volatile var locked = false
        private set

    companion object { fun newPin() = "%06d".format(SecureRandom().nextInt(1_000_000)) }

    private class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: InputStream, val length: Long)
    private class Refused(val code: Int, message: String) : IOException(message)

    fun start() = thread(isDaemon = true, name = "web") {
        while (!socket.isClosed) {
            val s = try { socket.accept() } catch (e: IOException) { continue }
            if (!slots.tryAcquire()) { s.close(); continue }
            clients += s
            thread(isDaemon = true, name = "web-conn") {
                try { s.soTimeout = 30_000; s.use(::serve) } catch (_: Exception) { } finally { clients -= s; slots.release() }
            }
        }
    }

    override fun close() { socket.close(); clients.forEach { runCatching { it.close() } } }

    private fun line(i: InputStream): String {
        val b = java.io.ByteArrayOutputStream()
        while (true) { val c = i.read(); if (c < 0) throw IOException("Closed"); if (c == '\n'.code) break; if (c != '\r'.code) b.write(c); if (b.size() > 16_384) throw IOException("Too long") }
        return b.toString("UTF-8")
    }

    private fun serve(s: Socket) {
        val inp = BufferedInputStream(s.getInputStream(), 64 * 1024)
        val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
        val (method, target) = line(inp).split(' ').also { if (it.size != 3) throw IOException("Bad request") }
        val headers = HashMap<String, String>()
        while (true) { val l = line(inp); if (l.isEmpty()) break; if (headers.size > 100) throw IOException("Too many headers"); headers[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
        fun dec(x: String) = URLDecoder.decode(x, "UTF-8")
        try {
            val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { dec(it.substringBefore('=')) to dec(it.substringAfter('=', "")) }
            val r = Request(method, target.substringBefore('?'), query, headers, inp, headers["content-length"]?.toLongOrNull() ?: 0)
            // A web page elsewhere can point its own name at this address. Only a bare IP is what the person typed.
            val host = headers["host"].orEmpty().substringBeforeLast(':')
            if (!host.matches(Regex("[0-9.]+")) && !host.startsWith("[") && host != "localhost") throw Refused(403, "Use the address shown on the device")
            route(r, s.inetAddress, out)
        } catch (e: Refused) { text(out, e.code, e.message!!) } catch (e: IllegalArgumentException) { text(out, 400, "Bad request") } catch (e: IOException) { text(out, 400, e.message ?: "Failed") }
        out.flush()
    }

    private fun head(o: OutputStream, code: Int, type: String, length: Long, vararg more: String) {
        val h = StringBuilder("HTTP/1.1 $code ${if (code < 400) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: $length\r\nConnection: close\r\nCache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n")
        more.forEach { h.append(it).append("\r\n") }
        o.write(h.append("\r\n").toString().toByteArray())
    }
    private fun text(o: OutputStream, code: Int, t: String, type: String = "text/plain; charset=utf-8", vararg more: String) = t.toByteArray().let { head(o, code, type, it.size.toLong(), *more); o.write(it) }

    private fun route(r: Request, from: InetAddress, o: OutputStream) {
        if (r.path == "/" && r.method == "GET") return text(o, 200, page, "text/html; charset=utf-8",
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src 'self'; form-action 'none'; frame-ancestors 'none'")
        // Other sites can't add this header without permission they never get, so they can't act through a signed-in browser.
        val mine = r.headers["x-dirduo"] == "1"
        if (r.path == "/login" && r.method == "POST" && mine) return login(r, from, o)
        val cookie = r.headers["cookie"].orEmpty().split(';').map { it.trim() }.firstOrNull { it.startsWith("dd=") }?.removePrefix("dd=")
        if (cookie == null || cookie !in sessions) throw Refused(401, "Enter the PIN")
        val path = r.query["path"].orEmpty()
        if (r.method == "GET") return when (r.path) { "/list" -> list(path, o); "/file" -> file(r, path, o); else -> throw Refused(404, "Not here") }
        if (r.method != "POST" || !mine) throw Refused(403, "Not allowed")
        when (r.path) {
            "/upload" -> upload(r, jail.item(path))
            "/mkdir" -> if (!jail.item(path).mkdir()) throw IOException("Can't create that folder")
            "/rename" -> { val t = jail.item(r.query["to"].orEmpty()); if (t.exists()) throw IOException("That name is taken"); if (!jail.item(path).renameTo(t)) throw IOException("Can't rename that") }
            "/delete" -> wipe(jail.item(path))
            else -> throw Refused(404, "Not here")
        }
        text(o, 200, "ok")
    }

    private fun login(r: Request, from: InetAddress, o: OutputStream) {
        val total = misses.values.sum()
        if (locked || total >= 30 || (misses[from] ?: 0) >= 8) { locked = locked || total >= 30; throw Refused(429, "Too many tries. Turn browser access off and on again for a new PIN.") }
        val given = ByteArray(r.length.coerceIn(0, 32).toInt()).also { var n = 0; while (n < it.size) { val k = r.body.read(it, n, it.size - n); if (k < 0) break; n += k } }
        if (!MessageDigest.isEqual(given, pin.toByteArray())) { misses.merge(from, 1, Int::plus); throw Refused(401, "That's not the PIN") }
        val id = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        sessions += id
        text(o, 200, "ok", "text/plain; charset=utf-8", "Set-Cookie: dd=$id; HttpOnly; SameSite=Strict; Path=/")
    }

    private fun quote(s: String) = buildString { append('"'); s.forEach { c -> if (c == '"' || c == '\\') append('\\').append(c) else if (c < ' ' || c == '\u2028' || c == '\u2029') append("\\u%04x".format(c.code)) else append(c) }; append('"') }

    private fun list(path: String, o: OutputStream) {
        val d = jail.resolve(path)
        val kids = if (d == null) roots().toList() else (d.listFiles() ?: throw IOException("Can't open that folder")).map { it.name to it }
        text(o, 200, kids.sortedWith(compareByDescending<Pair<String, File>> { it.second.isDirectory }.then { a, b -> naturalCompare(a.first, b.first) })
            .joinToString(",", "[", "]") { (n, f) -> "{\"name\":${quote(n)},\"dir\":${f.isDirectory},\"size\":${if (f.isDirectory) 0 else f.length()},\"time\":${f.lastModified()}}" }, "application/json")
    }

    private fun file(r: Request, path: String, o: OutputStream) {
        val f = jail.item(path)
        if (!f.isFile) throw Refused(404, "Not a file")
        val size = f.length()
        val range = Regex("bytes=(\\d+)-(\\d*)").matchEntire(r.headers["range"].orEmpty())
        val start = range?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val end = minOf(range?.groupValues?.get(2)?.toLongOrNull() ?: (size - 1), size - 1)
        if (range != null && (start >= size || end < start)) throw Refused(416, "Past the end of the file")
        // Always a download: a saved web page must not run with this site's session.
        val more = arrayOf("Accept-Ranges: bytes", "Content-Disposition: attachment; filename*=UTF-8''" + URLEncoder.encode(f.name, "UTF-8").replace("+", "%20"))
        head(o, if (range != null) 206 else 200, "application/octet-stream", if (size == 0L) 0 else end - start + 1, *more, *(if (range != null) arrayOf("Content-Range: bytes $start-$end/$size") else emptyArray()))
        f.inputStream().use { i ->
            i.channel.position(start)
            val b = ByteArray(128 * 1024); var left = if (size == 0L) 0 else end - start + 1
            while (left > 0) { val n = i.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (n < 0) break; o.write(b, 0, n); left -= n }
        }
    }

    private fun upload(r: Request, f: File) {
        if (f.exists()) throw Refused(409, "${f.name} is already there")
        val part = File(f.parentFile, ".${UUID.randomUUID()}.ddpart")
        try {
            part.outputStream().use { o ->
                val b = ByteArray(128 * 1024); var left = r.length
                while (left > 0) { val n = r.body.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (n < 0) throw IOException("The upload was cut short"); o.write(b, 0, n); left -= n }
            }
            if (!part.renameTo(f)) throw IOException("Can't save ${f.name}")
        } finally { part.delete() }
    }

    private fun wipe(f: File) {
        if (f.isDirectory && !java.nio.file.Files.isSymbolicLink(f.toPath())) f.listFiles()?.forEach(::wipe)
        if (!f.delete()) throw IOException("Can't delete ${f.name}")
    }
}
