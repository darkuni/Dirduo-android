package com.monroeworld.dirduo.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo

import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.vault.Vault
import com.monroeworld.dirduo.vfs.LocalFileSystem
import com.monroeworld.dirduo.vfs.Node
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable fun AboutScreen(onLicenses: () -> Unit, back: () -> Unit) {
    val c = LocalContext.current
    val version = remember { c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "" }
    Page("About DirDuo", back) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            ListItem({ Text("DirDuo for Android") }, supportingContent = { Text("Version $version\nFrom MonroeWorld LLC. Free and open source, under the MIT license.") })
            UpdateSettings(c.applicationContext as App)
            ListItem({ Text("Source code and all versions") }, Modifier.clickable {
                runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/darkuni/dirduo-android"))) }
            }, supportingContent = { Text("github.com/darkuni/dirduo-android") })
            ListItem({ Text("Open-source licenses") }, Modifier.clickable(onClick = onLicenses), supportingContent = { Text("The software DirDuo is made with") })
        }
    }
}

@Composable fun LicensesScreen(back: () -> Unit) {
    val c = LocalContext.current
    Page("Open-source licenses", back) { pad ->
        Box(Modifier.padding(pad)) {
            Loaded(Unit, { c.assets.open("licenses.txt").use { it.readBytes().decodeToString() }.split("\n\n") }) { parts ->
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) { items(parts) { Text(it + "\n", style = MaterialTheme.typography.bodySmall) } }
            }
        }
    }
}

@Composable fun WebScreen(back: () -> Unit) {
    val web = (LocalContext.current.applicationContext as App).web
    val info by web.info.collectAsState()
    val scope = rememberCoroutineScope()
    var trouble by remember { mutableStateOf<String?>(null) }
    Page("Browser access", back) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            ListItem({ Text("Allow browsers on this network") }, supportingContent = { Text("Stays on until you turn it off here. Each start makes a new PIN.") },
                trailingContent = { Switch(info != null, { on -> scope.launch { trouble = runCatching { withContext(Dispatchers.IO) { if (on) web.start() else web.stop() } }.exceptionOrNull()?.message } }) })
            trouble?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
            info?.let { i ->
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (i.url == null) Text("This device isn't on Wi-Fi. Connect it, then turn this off and on again.")
                    else {
                        Text("Type this in the PC's browser", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SelectionContainer { Text(i.url, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace) }
                        Spacer(Modifier.height(12.dp)); Text("PIN", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(i.pin.chunked(3).joinToString(" "), fontSize = 40.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("pin"))
                        Text("Browsers can't check a device like this one, so the connection isn't encrypted. Use it on your own network, not a public one.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable fun VaultScreen(back: () -> Unit) {
    val c = LocalContext.current
    val m = (c.applicationContext as App).vault
    val open by m.open.collectAsState()
    val scope = rememberCoroutineScope()
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var say by remember { mutableStateOf<String?>(null) }
    var finger by remember { mutableStateOf(m.fingerprintReady) }
    val there = remember(open) { Vault.exists(m.dir) }
    fun run(done: String?, f: () -> Unit) { busy = true; say = null; scope.launch { say = withContext(Dispatchers.Default) { runCatching(f).fold({ done }) { it.message ?: "That didn't work" } }; busy = false; a = ""; b = "" } }
    Page("Vault", back) { pad ->
        Column(Modifier.padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            when {
                open != null -> {
                    Text("The vault is open. It's in both panes like a drive; copy things in and out as usual.")
                    Button({ m.lock(); back() }) { Text("Lock now") }
                    HorizontalDivider()
                    OutlinedButton({ if (finger) { m.forgetFingerprint(); finger = false } else m.enableFingerprint(c as Activity) { e -> say = e; finger = m.fingerprintReady } }) { Text(if (finger) "Stop using fingerprint" else "Use fingerprint") }
                    Secret("New password", a, "newPass") { a = it }; Secret("New password again", b, "newPass2") { b = it }
                    OutlinedButton({ val p = a.toCharArray(); val v = open!!; run("Password changed") { v.changePassword(p) } }, enabled = !busy && a.length >= 8 && a == b) { Text("Change password") }
                }
                there -> {
                    if (finger) Button({ m.unlockWithFingerprint(c as Activity) { e -> say = e; finger = m.fingerprintReady } }) { Icon(Icons.Rounded.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Unlock with fingerprint") }
                    Secret("Password", a, "pass") { a = it }
                    Button({ val p = a.toCharArray(); run(null) { m.unlock(p) } }, enabled = !busy && a.isNotEmpty()) { Text(if (busy) "Unlocking…" else "Unlock") }
                }
                else -> {
                    Text("Files and their names are encrypted with your password. If you forget it, nobody can get them back, DirDuo included.")
                    Secret("Password, 8 characters or more", a, "newPass") { a = it }; Secret("Password again", b, "newPass2") { b = it }
                    if (b.isNotEmpty() && a != b) Text("These don't match yet.", style = MaterialTheme.typography.bodySmall)
                    Button({ val p = a.toCharArray(); run(null) { m.create(p) } }, enabled = !busy && a.length >= 8 && a == b) { Text(if (busy) "Creating…" else "Create vault") }
                }
            }
            say?.let { Text(it, Modifier.testTag("vaultSay"), color = MaterialTheme.colorScheme.primary) }
        }
    }
}

@Composable private fun Secret(label: String, v: String, tag: String, change: (String) -> Unit) = OutlinedTextField(v, change, Modifier.fillMaxWidth().testTag(tag), label = { Text(label) }, singleLine = true,
    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))

private class Installed(val name: String, val info: ApplicationInfo, val version: String, val system: Boolean) {
    val apks = listOf(File(info.sourceDir)) + info.splitSourceDirs.orEmpty().map(::File)
}

@Composable fun AppsScreen(b: Browser, back: () -> Unit) {
    val c = LocalContext.current
    val app = c.applicationContext as App
    var system by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Installed?>(null) }
    val to = b.dest.here
    Page("Apps", back, { TextButton({ system = !system }) { Text(if (system) "Hide system" else "Show system") } }) { pad ->
        Box(Modifier.padding(pad)) {
            Loaded(Unit, { val pm = c.packageManager; pm.getInstalledPackages(0).mapNotNull { p -> p.applicationInfo?.let { Installed(it.loadLabel(pm).toString(), it, p.versionName ?: "", it.flags and ApplicationInfo.FLAG_SYSTEM != 0) } }.sortedBy { it.name.lowercase() } }) { all ->
                LazyColumn(Modifier.fillMaxSize().testTag("apps")) {
                    items(all.filter { system || !it.system }, key = { it.info.packageName }) { a ->
                        val icon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, a) { value = withContext(Dispatchers.IO) { runCatching { a.info.loadIcon(c.packageManager).toBitmap(96, 96).asImageBitmap() }.getOrNull() } }
                        ListItem({ Text(a.name) }, Modifier.clickable { picked = a }, supportingContent = { Text("${a.version}  ·  ${android.text.format.Formatter.formatShortFileSize(c, a.apks.sumOf { it.length() })}") },
                            leadingContent = { Box(Modifier.size(40.dp)) { icon?.let { Image(it, null, Modifier.fillMaxSize()) } } })
                    }
                }
            }
        }
    }
    picked?.let { a ->
        fun close() { picked = null }
        AlertDialog({ close() }, { TextButton({ close() }) { Text("Close") } }, title = { Text(a.name) }, text = {
            Column(horizontalAlignment = Alignment.Start) {
                Text(a.info.packageName, style = MaterialTheme.typography.bodySmall)
                c.packageManager.getLaunchIntentForPackage(a.info.packageName)?.let { i -> TextButton({ c.startActivity(i); close() }) { Text("Open") } }
                if (to != null && to.root.fs.writable && !(to.root.kind == RootKind.DEVICE && to.node.path == "/")) TextButton({
                    b.backUp(a.apks.map { Node(it.path, false, it.length(), it.lastModified()) }, "${a.name} ${a.version}"); close()
                }) { Text("Save ${if (a.apks.size > 1) "APKs" else "APK"} to ${title(to)}") }
                TextButton({ c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.info.packageName))); close() }) { Text("Android's app settings") }
                if (!a.system) TextButton({ c.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:" + a.info.packageName))); close() }) { Text("Uninstall", color = MaterialTheme.colorScheme.error) }
            }
        })
    }
}
