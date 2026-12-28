package com.monroeworld.dirduo.web

import android.content.Context
import android.content.Intent
import com.monroeworld.dirduo.jobs.WorkService
import com.monroeworld.dirduo.storageRoots
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class WebInfo(val url: String?, val pin: String)

class WebAccess(private val context: Context) {
    private var server: WebServer? = null
    val info = MutableStateFlow<WebInfo?>(null)

    @Synchronized fun start() {
        if (server != null) return
        val page = context.assets.open("web.html").use { it.readBytes().decodeToString() }
        // A fixed port keeps bookmarks working; if something else has it, any free one will do.
        val s = try { WebServer({ storageRoots(context) }, page, port = 8686) } catch (e: java.io.IOException) { WebServer({ storageRoots(context) }, page) }
        s.start()
        server = s
        info.value = WebInfo(address()?.let { "http://$it:${s.port}" }, s.pin)
        runCatching { context.startForegroundService(Intent(context, WorkService::class.java)) }
    }

    @Synchronized fun stop() { server?.close(); server = null; info.value = null }

    private fun address(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("tun") }
        .sortedByDescending { it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
}
