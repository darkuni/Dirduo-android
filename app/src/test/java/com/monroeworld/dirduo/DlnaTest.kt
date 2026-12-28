package com.monroeworld.dirduo

import com.monroeworld.dirduo.net.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class DlnaTest {
    /** A made-up media server, just enough of one to browse. */
    @Test fun browsesAServer() {
        ServerSocket(0).use { s ->
            val at = "http://127.0.0.1:${s.localPort}"
            fun esc(x: String) = x.replace("&", "&amp;").replace("<", "&lt;")
            thread(isDaemon = true) {
                while (!s.isClosed) runCatching { s.accept().use { c ->
                    val i = c.getInputStream(); val sb = StringBuilder(); while (!sb.endsWith("\r\n\r\n")) sb.append(i.read().toChar())
                    val h = sb.toString(); val len = Regex("(?i)content-length: (\\d+)").find(h)?.groupValues?.get(1)?.toInt() ?: 0
                    val req = ByteArray(len).also { var n = 0; while (n < len) n += i.read(it, n, len - n) }.decodeToString()
                    val list = if (req.contains("<ObjectID>0<")) "<container id=\"m&amp;1\"><dc:title>Mu/sic</dc:title></container>"
                    else (1..2).joinToString("") { "<item id=\"t$it\"><dc:title>Song</dc:title><res protocolInfo=\"http-get:*:audio/mpeg:*\" size=\"5\">$at/t$it</res></item>" }
                    val b = when {
                        h.startsWith("GET /d.xml") -> "<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><friendlyName>Den</friendlyName><UDN>uuid:1</UDN><serviceList><service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>/ctl</controlURL></service></serviceList></device></root>"
                        h.startsWith("POST /ctl") -> "<e><Result>${esc("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\">$list</DIDL-Lite>")}</Result><TotalMatches>${if (req.contains("<ObjectID>0<")) 1 else 2}</TotalMatches></e>"
                        else -> "tune!"
                    }
                    c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${b.toByteArray().size}\r\nConnection: close\r\n\r\n$b".toByteArray())
                } }
            }
            assertNull("another machine's address", describe("$at/d.xml", InetAddress.getByName("127.0.0.2")))
            val m = describe("$at/d.xml", InetAddress.getByName("127.0.0.1"))!!
            assertEquals("Den", m.name)
            val fs = DlnaFileSystem(m)
            assertEquals(listOf("/Mu-sic"), fs.list("/").map { it.path })
            assertEquals(listOf("Song.mp3", "Song (2).mp3"), fs.list("/Mu-sic").map { it.name })
            assertEquals("tune!", DlnaFileSystem(m).read("/Mu-sic/Song (2).mp3").use { it.readBytes().decodeToString() })
        }
    }
}
