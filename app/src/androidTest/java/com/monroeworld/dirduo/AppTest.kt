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
        // The screen shows a frame or two after Compose says it's done, longer on a slow emulator.
        Thread.sleep(900)
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(sd, "dirduo-shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun inPane(i: Int, text: String) = ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag("pane$i")))
    private fun waitFor(what: String, check: () -> Boolean) =
        try { ui.waitUntil(45_000, check) } catch (e: ComposeTimeoutException) { shot("timeout"); throw AssertionError("Never happened: $what") }
    private fun shown(i: Int, text: String) =
        ui.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("pane$i"))).fetchSemanticsNodes().isNotEmpty()
    private fun openFolder(pane: Int, folder: String) {
        val drive = storageRoots(app).keys.first()
        waitFor("drive in pane $pane") { shown(pane, drive) }
        // Storage is already open, and these folders were made after the app listed it, so this also proves it notices.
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
        ui.onNodeWithText("Servers").performClick()
        ui.onNodeWithText("Add server", useUnmergedTree = true).performClick()
        shot("8-server-form")
    }

    @Test fun aboutShowsLicenses() {
        ui.onNodeWithText("More").performClick(); ui.onNodeWithText("About DirDuo").performClick()
        ui.onNodeWithText("Open-source licenses").performClick()
        waitFor("licenses") { ui.onAllNodesWithText("jcifs-ng", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Devices").assertExists()
    }

    @Test fun vaultAndBrowserAccess() {
        app.vault.dir.deleteRecursively()
        ui.onNodeWithText("More").performClick(); shot("9-more"); ui.onNodeWithText("Vault").performClick()
        ui.onNodeWithTag("newPass").performTextInput("correct horse"); ui.onNodeWithTag("newPass2").performTextInput("correct horse")
        ui.onNodeWithText("Create vault").performClick()
        waitFor("vault open") { app.vault.open.value != null }
        ui.onNodeWithText("Lock now").performClick()
        assertNull(app.vault.open.value)
        ui.onNodeWithText("More").performClick(); ui.onNodeWithText("Vault").performClick()
        ui.onNodeWithTag("pass").performTextInput("wrong"); ui.onNodeWithText("Unlock").performClick()
        waitFor("wrong password message") { ui.onAllNodesWithText("Wrong password").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("pass").performTextInput("correct horse"); ui.onNodeWithText("Unlock").performClick()
        waitFor("unlocked") { app.vault.open.value != null }
        shot("10-vault")
        app.vault.lock(); app.vault.dir.deleteRecursively()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("More").performClick(); ui.onNodeWithText("Browser access").performClick()
        ui.onNode(isToggleable()).performClick()
        waitFor("PIN") { ui.onAllNodesWithTag("pin").fetchSemanticsNodes().isNotEmpty() }
        shot("11-web")
        app.web.stop()
    }

    @Test fun viewersOpen() {
        val pic = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2E8B57.toInt()) }
        File(from, "photo.jpg").outputStream().use { pic.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        File(from, "tone.wav").writeBytes(wav())
        openFolder(0, "AAA from")
        waitFor("files") { shown(0, "notes.txt") }
        inPane(0, "notes.txt").performClick()
        waitFor("text") { ui.onAllNodesWithText("hello").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("text").performTextReplacement("hello again"); ui.onNodeWithText("Save").performClick()
        waitFor("saved") { runCatching { File(from, "notes.txt").readText() }.getOrNull() == "hello again" }
        shot("12-text")
        ui.onNodeWithContentDescription("Back").performClick()
        inPane(0, "photo.jpg").performClick(); waitFor("picture") { ui.onAllNodesWithContentDescription("photo.jpg").fetchSemanticsNodes().isNotEmpty() }
        shot("13-picture")
        val seen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().copy(Bitmap.Config.ARGB_8888, false)
        val mid = seen.getPixel(seen.width / 2, seen.height / 2)
        assertTrue("picture not drawn, middle is ${Integer.toHexString(mid)}", android.graphics.Color.green(mid) > 110 && android.graphics.Color.red(mid) < 80)
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNode(hasScrollAction() and hasTestTag("pane0")).performScrollToNode(hasText("tone.wav"))
        inPane(0, "tone.wav").performClick(); Thread.sleep(3000)
        assertTrue(ui.onAllNodesWithText("Can't play", substring = true).fetchSemanticsNodes().isEmpty())
        shot("14-player"); ui.onNodeWithContentDescription("Back").performClick()
    }

    private fun wav(): ByteArray {
        val n = 8000 * 5
        return java.nio.ByteBuffer.allocate(44 + n).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + n).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(8000).putShort(1).putShort(8).put("data".toByteArray()).putInt(n).put(ByteArray(n) { (128 + 40 * Math.sin(it / 3.0)).toInt().toByte() }).array()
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
