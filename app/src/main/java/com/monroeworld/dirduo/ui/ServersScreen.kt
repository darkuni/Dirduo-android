package com.monroeworld.dirduo.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.net.Kind
import com.monroeworld.dirduo.net.Server
import com.monroeworld.dirduo.net.open
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ServersScreen(onTerminal: (Server) -> Unit, back: () -> Unit) {
    val store = (LocalContext.current.applicationContext as App).servers
    val servers by store.servers.collectAsState()
    var editing by remember { mutableStateOf<Server?>(null) }
    editing?.let { return ServerForm(it, servers.any { s -> s.id == it.id }, { editing = null }) }
    BackHandler(onBack = back)
    Scaffold(
        topBar = { TopAppBar({ Text("Servers") }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } }) },
        floatingActionButton = { ExtendedFloatingActionButton({ Text("Add server") }, { Icon(Icons.Rounded.Add, null) }, { editing = Server() }) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState())) {
            if (servers.isEmpty()) Text("Add a NAS, a PC or any SMB, SFTP, FTP or WebDAV server. It shows up in both panes like a drive.",
                Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            servers.forEach { s ->
                ListItem({ Text(s.title) }, Modifier.clickable { editing = s }, leadingContent = { Icon(Icons.Rounded.Dns, null) },
                    supportingContent = { Text("${s.kind.title}, ${s.host}") },
                    trailingContent = if (s.kind == Kind.SFTP) ({ TextButton({ onTerminal(s) }) { Text("Terminal") } }) else null)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable private fun ServerForm(start: Server, saved: Boolean, close: () -> Unit) {
    val store = (LocalContext.current.applicationContext as App).servers
    val scope = rememberCoroutineScope()
    var s by remember { mutableStateOf(start) }
    var port by remember { mutableStateOf(start.port.toString()) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = close)
    val number = port.toIntOrNull()?.takeIf { it in 1..65535 }
    // A key remembered for one address says nothing about another.
    fun ready() = s.copy(port = number!!, host = s.host.trim(), pin = start.pin.takeIf { s.host.trim() == start.host && number == start.port && s.kind == start.kind })
    Scaffold(topBar = {
        TopAppBar({ Text(if (saved) "Edit server" else "Add server") }, navigationIcon = { IconButton(close) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
            actions = { TextButton({ store.save(ready()); close() }, enabled = s.host.isNotBlank() && number != null) { Text("Save") } })
    }) { pad ->
        Column(Modifier.padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Kind.entries.forEach { k -> FilterChip(s.kind == k, { s = s.copy(kind = k, pin = null); port = k.port.toString() }, { Text(k.title) }) }
            }
            Field("Address", s.host, "host") { s = s.copy(host = it) }
            Field("Port", port, "port", KeyboardType.Number) { port = it }
            Field("User name", s.user, "user") { s = s.copy(user = it) }
            Field("Password", s.password, "password", KeyboardType.Password) { s = s.copy(password = it) }
            Field(if (s.kind == Kind.SMB) "Share or folder (optional)" else "Folder (optional)", s.folder, "folder") { s = s.copy(folder = it) }
            Field("Name to show (optional)", s.name, "name") { s = s.copy(name = it) }
            if (s.kind == Kind.WEBDAV) Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(s.tls, { s = s.copy(tls = it); port = if (it) "443" else "80" }); Spacer(Modifier.width(12.dp)); Text("Use HTTPS")
            }
            if (s.kind == Kind.FTP || (s.kind == Kind.WEBDAV && !s.tls))
                Text("This kind of connection isn't encrypted. Anyone on the network can read the password.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton({
                    val t = ready(); testing = true; result = null
                    scope.launch {
                        result = try {
                            val n = withContext(Dispatchers.IO) { t.open {}.use { it.list("/").size } }
                            "Connected: $n items"
                        } catch (e: Exception) { e.message ?: "Couldn't connect" }
                        testing = false
                    }
                }, enabled = !testing && s.host.isNotBlank() && number != null) { Text(if (testing) "Trying…" else "Test") }
                if (saved) TextButton({ store.remove(s.id); close() }) { Text("Remove server", color = MaterialTheme.colorScheme.error) }
            }
            result?.let { Text(it, Modifier.testTag("testResult")) }
        }
    }
}

@Composable private fun Field(label: String, value: String, tag: String, type: KeyboardType = KeyboardType.Text, change: (String) -> Unit) =
    OutlinedTextField(value, change, Modifier.fillMaxWidth().testTag(tag), label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
