package com.monroeworld.dirduo

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.Environment
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.monroeworld.dirduo.pair.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class AppTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val sd = Environment.getExternalStorageDirectory()
    private val from = File(sd, "AAA from")
    private val to = File(sd, "AAA to")
    private val app get() = ui.activity.application as App

    @Before fun up() {
        from.deleteRecursively(); to.deleteRecursively(); from.mkdirs(); to.mkdirs()
        File(from, "song 2.mp3").writeText("la"); File(from, "song 10.mp3").writeText("la la")
        File(from, "photo.jpg").writeBytes(ByteArray(40_000)); File(from, "notes.txt").writeText("hello")
        app.peers.paired.value.forEach { app.peers.forget(it.peer.fingerprint) }
    }
    @After fun down() { from.deleteRecursively(); to.deleteRecursively(); app.peers.stopSharing() }

    private fun shot(name: String) {
        ui.waitForIdle()
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(ui.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun inPane(i: Int, text: String) = ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag("pane$i")))
    private fun waitFor(what: String, check: () -> Boolean) =
        try { ui.waitUntil(15_000, check) } catch (e: ComposeTimeoutException) { shot("timeout"); throw AssertionError("Never happened: $what") }
    private fun shown(i: Int, text: String) =
        ui.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("pane$i"))).fetchSemanticsNodes().isNotEmpty()
    private fun openFolder(pane: Int, folder: String) {
        val drive = storageRoots(app).keys.first()
        waitFor("drive in pane $pane") { shown(pane, drive) }
        if (!shown(pane, folder)) inPane(pane, drive).performClick()
        waitFor("$folder in pane $pane") { shown(pane, folder) }
        inPane(pane, folder).performClick()
    }

    @Test fun copyThroughTheScreen() {
        openFolder(1, "AAA to")
        openFolder(0, "AAA from")
        waitFor("files") { shown(0, "song 10.mp3") }
        ui.onNode(hasContentDescription("Select song 2.mp3") and hasAnyAncestor(hasTestTag("pane0"))).performClick()
        ui.onNode(hasContentDescription("Select notes.txt") and hasAnyAncestor(hasTestTag("pane0"))).performClick()
        shot("1-selected")
        ui.onNodeWithText("Copy").performClick()
        waitFor("copied files on disk") { File(to, "notes.txt").exists() && File(to, "song 2.mp3").exists() }
        waitFor("target pane showing them") { shown(1, "notes.txt") }
        assertEquals("hello", File(to, "notes.txt").readText())
        shot("2-copied")
        ui.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Thread.sleep(2500)
        shot("3-landscape")
        ui.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        Thread.sleep(1500)
    }

    @Test fun archiveOpensInPlace() {
        java.util.zip.ZipOutputStream(File(from, "box.zip").outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("inner/readme.txt")); z.write("zipped".toByteArray())
        }
        openFolder(1, "AAA to")
        openFolder(0, "AAA from")
        waitFor("zip") { shown(0, "box.zip") }
        inPane(0, "box.zip").performClick()
        waitFor("folder inside zip") { shown(0, "inner") }
        inPane(0, "inner").performClick()
        waitFor("file inside zip") { shown(0, "readme.txt") }
        ui.onNode(hasContentDescription("Select readme.txt") and hasAnyAncestor(hasTestTag("pane0"))).performClick()
        shot("7-archive")
        ui.onNodeWithText("Copy").performClick()
        waitFor("extracted file") { File(to, "readme.txt").exists() }
        ui.onNodeWithText("Servers").performScrollTo().performClick()
        ui.onNodeWithText("Add server").performClick()
        shot("8-server-form")
    }

    /** Real AndroidKeyStore keys and real TLS; one emulator plays both devices. */
    @Test fun pairAndBrowseWithHardwareKeys() {
        val id = app.peers.identity
        var code = ""
        val policy = object : PeerPolicy {
            override val deviceName = "Living room tablet"
            override fun roots() = mapOf("Internal storage" to sd)
            override fun access(fingerprint: String) = Access.FULL
            override val pairingOpen = true
            override fun confirm(peer: Peer, code: String): Boolean { return true.also { this@AppTest.lastCode = code } }
            override fun paired(peer: Peer) {}
        }
        PeerServer(id, policy).use { server ->
            server.start()
            val at = InetSocketAddress("127.0.0.1", server.port)
            ui.onNodeWithText("Devices").performClick()
            waitFor("sharing on") { app.peers.sharing.value }
            shot("4-devices")
            var paired: Peer? = null
            val t = thread { paired = app.peers.pair(at) }
            waitFor("code dialog") { ui.onAllNodesWithTag("code").fetchSemanticsNodes().isNotEmpty() }
            code = app.peers.prompt.value!!.code
            shot("5-code")
            ui.onNodeWithText("Codes match").performClick()
            t.join(15_000)
            assertEquals("Living room tablet", paired?.name)
            assertEquals(lastCode, code)
            waitFor("listed as paired") { ui.onAllNodesWithText("Living room tablet").fetchSemanticsNodes().isNotEmpty() }
            shot("6-paired")
            app.peers.fileSystem(app.peers.paired.value.single()).use { fs ->
                assertEquals("hello", fs.read("/Internal storage/AAA from/notes.txt").use { it.readBytes().decodeToString() })
                fs.write("/Internal storage/AAA to/over wifi.txt").use { it.write("sent".toByteArray()) }
                assertEquals("sent", File(to, "over wifi.txt").readText())
            }
        }
    }
    @Volatile private var lastCode = ""
}
