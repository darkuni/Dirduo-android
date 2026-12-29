package com.monroeworld.dirduo

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.monroeworld.dirduo.ui.*
import androidx.lifecycle.lifecycleScope
import com.monroeworld.dirduo.view.localCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val browser: Browser by viewModels()
    private var allowed by mutableStateOf(false)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { check() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DuoTheme {
                Surface(Modifier.fillMaxSize()) {
                    val stack = remember { mutableStateListOf<Screen>() }
                    val back = { stack.removeLastOrNull(); Unit }
                    val show: (Row) -> Unit = { row -> screenFor(row)?.let(stack::add) ?: hand(row) }
                    if (!allowed) Welcome(::request)
                    else when (val s = stack.lastOrNull()) {
                        null -> MainScreen(browser, Go({ stack.add(Screen.Devices) }, { stack.add(Screen.Servers) }, { stack.add(Screen.Search(it)) }, { stack.add(Screen.Sizes(it)) },
                            { stack.add(Screen.Web) }, { stack.add(Screen.Vault) }, { stack.add(Screen.Apps) }, { stack.add(Screen.Hex(it)) }, ::share, ::hand, show, { stack.add(Screen.About) }))
                        Screen.About -> AboutScreen({ stack.add(Screen.Licenses) }, back)
                        Screen.Licenses -> LicensesScreen(back)
                        Screen.Web -> WebScreen(back)
                        Screen.Vault -> VaultScreen(back)
                        Screen.Apps -> AppsScreen(browser, back)
                        Screen.Devices -> DevicesScreen(back)
                        Screen.Servers -> ServersScreen({ stack.add(Screen.Terminal(it)) }, back)
                        is Screen.Terminal -> TerminalScreen(s.server, back)
                        is Screen.Search -> SearchScreen(s.at, show, back)
                        is Screen.Sizes -> DiskMapScreen(s.at, back)
                        is Screen.Picture -> ImageScreen(s.row.root.fs, s.row.node, back)
                        is Screen.Words -> TextScreen(s.row.root.fs, s.row.node, { stack.add(Screen.Hex(s.row)) }, back)
                        is Screen.Hex -> HexScreen(s.row.root.fs, s.row.node, back)
                        is Screen.Pdf -> PdfScreen(s.row.root.fs, s.row.node, back)
                        is Screen.Database -> DatabaseScreen(s.row.root.fs, s.row.node, back)
                        is Screen.Play -> PlayerScreen(s.row.root.fs, s.row.node, back)
                    }
                    CodeDialog(application as App)
                }
            }
        }
    }

    override fun onStart() { super.onStart(); (application as App).peers.startLooking() }
    override fun onStop() { (application as App).peers.stopLooking(); super.onStop() }
    override fun onResume() { super.onResume(); check(); (application as App).updates.run { resumed(); if (allowed) maybeCheck() } }

    private fun check() {
        val was = allowed
        allowed = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (allowed && was) browser.lookAgain()
        if (allowed && !was) {
            browser.reloadRoots()
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                ask.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun request() {
        if (Build.VERSION.SDK_INT < 30) return ask.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }

    private fun screenFor(row: Row): Screen? = when (row.node.ext) {
        in imageTypes -> Screen.Picture(row)
        in audioTypes, in videoTypes -> Screen.Play(row)
        in textTypes -> Screen.Words(row)
        "pdf" -> Screen.Pdf(row)
        "db", "sqlite", "sqlite3" -> Screen.Database(row)
        else -> null
    }

    private fun share(rows: List<Row>) {
        lifecycleScope.launch {
            try {
                val uris = withContext(Dispatchers.IO) { rows.map { FileProvider.getUriForFile(this@MainActivity, "$packageName.files", localCopy(applicationContext, it.root.fs, it.node)) } }
                val type = rows.map { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.node.ext) ?: "*/*" }.distinct().singleOrNull() ?: "*/*"
                val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                i.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                i.clipData = android.content.ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
                startActivity(Intent.createChooser(i, null))
            } catch (e: IOException) { browser.message = e.message ?: "Can't share this" } catch (e: IllegalArgumentException) { browser.message = "Can't share files from here" }
        }
    }

    /** Anything DirDuo has no viewer for goes to another app, as a cached copy if it lives elsewhere. */
    private fun hand(row: Row) {
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { localCopy(applicationContext, row.root.fs, row.node) }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(row.node.ext) ?: "*/*"
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (e: ActivityNotFoundException) { browser.message = "No app here opens this kind of file"
            } catch (e: IllegalArgumentException) { browser.message = "Can't hand this file to another app"
            } catch (e: IOException) { browser.message = e.message ?: "Can't open this file" }
        }
    }
}

private val textTypes = setOf("txt", "md", "log", "json", "xml", "html", "css", "js", "kt", "java", "py", "sh", "ini", "cfg", "conf", "csv", "yml", "yaml", "toml", "nfo", "srt", "bas", "c", "h", "cpp", "go", "rs", "ps1", "bat")

private sealed interface Screen {
    data object Devices : Screen
    data object Servers : Screen
    data object Web : Screen
    data object About : Screen
    data object Licenses : Screen
    data object Vault : Screen
    data object Apps : Screen
    data class Terminal(val server: com.monroeworld.dirduo.net.Server) : Screen
    data class Search(val at: Row) : Screen
    data class Sizes(val at: Row) : Screen
    data class Picture(val row: Row) : Screen
    data class Words(val row: Row) : Screen
    data class Hex(val row: Row) : Screen
    data class Pdf(val row: Row) : Screen
    data class Database(val row: Row) : Screen
    data class Play(val row: Row) : Screen
}

@Composable private fun Welcome(onAllow: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.Start) {
        Text("DirDuo", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(12.dp))
        Text("Two panes: one your files come from, one they go to. To show your files, DirDuo needs Android's All files access.", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(24.dp))
        Button(onAllow) { Text("Allow file access") }
    }
}
