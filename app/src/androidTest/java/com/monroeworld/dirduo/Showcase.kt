package com.monroeworld.dirduo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Environment
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.monroeworld.dirduo.pair.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import kotlin.concurrent.thread

/** Not a test: sets up a believable phone and tablet and takes the README's pictures. */
class Showcase {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val sd = Environment.getExternalStorageDirectory()
    private val shade = InstrumentationRegistry.getArguments().getString("shade", "light")
    private val app get() = ui.activity.application as App

    private fun shot(name: String) {
        ui.waitForIdle(); Thread.sleep(1500)
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        File(sd, "dirduo-shots").apply { mkdirs() }.let { d -> File(d, "readme-$name-$shade.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }
    private fun seen(i: Int, t: String) = ui.onAllNodes(hasText(t) and hasAnyAncestor(hasTestTag("pane$i"))).fetchSemanticsNodes().isNotEmpty()
    private fun tap(i: Int, t: String) { ui.waitUntil(40_000) { seen(i, t) }; ui.onNode(hasText(t) and hasAnyAncestor(hasTestTag("pane$i"))).performClick() }

    private fun landscape(f: File, sky: Int, land: Int) {
        val b = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888); val c = Canvas(b); val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, 1200f, sky, 0xFFFFE2B8.toInt(), Shader.TileMode.CLAMP); c.drawRect(0f, 0f, 1600f, 1200f, p); p.shader = null
        p.color = 0xFFFFF4D6.toInt(); c.drawCircle(1120f, 430f, 90f, p)
        p.color = land; c.drawOval(-500f, 720f, 1100f, 1900f, p); p.alpha = 190; c.drawOval(500f, 800f, 2300f, 2000f, p)
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    }

    @Test fun pictures() {
        for (d in sd.listFiles().orEmpty()) if (d.name in setOf("A day on the ridge", "AAA from", "AAA to")) d.deleteRecursively()
        val trip = File(sd, "A day on the ridge").apply { mkdirs() }
        listOf("Trailhead" to 0xFF7DB5E8, "Ridge" to 0xFF5C8FD6, "Sunset" to 0xFFE58A6B).forEach { (n, s) -> landscape(File(trip, "$n.jpg"), s.toInt(), 0xFF2E6B4F.toInt()) }
        File(trip, "Packing list.txt").writeText("Water\nMap\nHeadlamp\nSnacks\n")
        val tablet = File(app.cacheDir, "tablet").apply { deleteRecursively(); listOf("Backups", "Movies", "Photos").forEach { File(this, it).mkdirs() } }
        app.peers.paired.value.forEach { app.peers.forget(it.peer.fingerprint) }
        val server = PeerServer(app.peers.identity, object : PeerPolicy {
            override val deviceName = "Living room tablet"
            override fun roots() = mapOf("Internal storage" to tablet)
            override fun access(fingerprint: String) = Access.FULL
            override val pairingOpen = true
            override fun confirm(peer: Peer, code: String) = true
            override fun paired(peer: Peer) {}
        })
        server.use {
            server.start()
            ui.onNodeWithText("Devices").performClick()
            ui.waitUntil(40_000) { app.peers.sharing.value }
            val t = thread { app.peers.pair(InetSocketAddress("127.0.0.1", server.port)) }
            ui.waitUntil(40_000) { ui.onAllNodesWithTag("code").fetchSemanticsNodes().isNotEmpty() }
            shot("pair")
            ui.onNodeWithText("Codes match").performClick(); t.join(15_000)
            ui.onNodeWithContentDescription("Back").performClick()
            tap(0, "A day on the ridge"); ui.waitUntil(40_000) { seen(0, "Sunset.jpg") }
            // close the phone's own storage in the lower pane, so the tablet is in view there
            tap(1, storageRoots(app).keys.first()); tap(1, "Living room tablet"); tap(1, "Internal storage"); tap(1, "Photos")
            for (n in listOf("Ridge.jpg", "Sunset.jpg")) ui.onNode(hasContentDescription("Select $n") and hasAnyAncestor(hasTestTag("pane0"))).performClick()
            shot("panes")
            ui.onNodeWithText("Copy").performClick(); ui.waitUntil(40_000) { File(tablet, "Photos/Sunset.jpg").exists() }
            ui.waitUntil(40_000) { ui.onAllNodesWithText("Search").fetchSemanticsNodes().isNotEmpty() }
            tap(0, "Sunset.jpg"); ui.waitUntil(40_000) { ui.onAllNodesWithContentDescription("Sunset.jpg").fetchSemanticsNodes().isNotEmpty() }
            shot("picture")
        }
        app.peers.paired.value.forEach { app.peers.forget(it.peer.fingerprint) }; app.peers.stopSharing(); trip.deleteRecursively()
    }
}
