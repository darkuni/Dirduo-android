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
import java.io.File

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
                    var devices by remember { mutableStateOf(false) }
                    var servers by remember { mutableStateOf(false) }
                    when {
                        !allowed -> Welcome(::request)
                        devices -> DevicesScreen { devices = false }
                        servers -> ServersScreen { servers = false }
                        else -> MainScreen(browser, { devices = true }, { servers = true }, ::open)
                    }
                    CodeDialog(application as App)
                }
            }
        }
    }

    override fun onStart() { super.onStart(); (application as App).peers.startLooking() }
    override fun onStop() { (application as App).peers.stopLooking(); super.onStop() }
    override fun onResume() { super.onResume(); check() }

    private fun check() {
        val was = allowed
        allowed = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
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

    private fun open(row: Row) {
        if (row.root.kind != RootKind.DRIVE) { browser.message = "Copy it to this device to open it"; return }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", File(row.node.path))
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(row.node.ext) ?: "*/*"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) { browser.message = "No app here opens this kind of file"
        } catch (e: IllegalArgumentException) { browser.message = "Can't hand this file to another app" }
    }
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
