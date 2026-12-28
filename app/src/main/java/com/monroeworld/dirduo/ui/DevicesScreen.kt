package com.monroeworld.dirduo.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.pair.Access
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable fun DevicesScreen(back: () -> Unit) {
    val peers = (LocalContext.current.applicationContext as App).peers
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val sharing by peers.sharing.collectAsState()
    val paired by peers.paired.collectAsState()
    val nearby by peers.nearby.collectAsState()
    var connecting by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = back)
    fun io(block: () -> Unit) = scope.launch {
        try { withContext(Dispatchers.IO) { block() } } catch (e: Exception) { snack.showSnackbar(e.message ?: "That didn't work") }
    }
    // New devices can only ask to pair while this screen is up.
    DisposableEffect(Unit) {
        peers.pairingOpen = true
        io { peers.startSharing() }
        onDispose { peers.pairingOpen = false }
    }
    Scaffold(
        topBar = { TopAppBar({ Text("Devices") }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } }) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            ListItem({ Text("Share this device") },
                supportingContent = { Text("Paired devices can reach your files over Wi-Fi. No account, nothing leaves your network.") },
                trailingContent = { Switch(sharing, { on -> io { if (on) peers.startSharing() else peers.stopSharing() } }) })
            val typed = remember(sharing, paired) { if (sharing) peers.typedAddress else null }
            if (typed != null) Note("On a PC, use DirDuo Drive. If it can't find this device, type $typed")
            Heading("Paired")
            if (paired.isEmpty()) Note("Nothing paired yet. Open this screen on both devices, then pick one below.")
            paired.forEach { d ->
                var sure by remember { mutableStateOf(false) }
                ListItem({ Text(d.peer.name) }, leadingContent = { Icon(Icons.Rounded.Devices, null) },
                    supportingContent = {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(d.access == Access.FULL, { peers.setAccess(d.peer.fingerprint, Access.FULL) }, { Text("Full access") })
                            FilterChip(d.access == Access.READ, { peers.setAccess(d.peer.fingerprint, Access.READ) }, { Text("Read only") })
                        }
                    },
                    trailingContent = { TextButton({ sure = true }) { Text("Unpair") } })
                if (sure) AlertDialog({ sure = false }, { TextButton({ peers.forget(d.peer.fingerprint); sure = false }) { Text("Unpair") } },
                    dismissButton = { TextButton({ sure = false }) { Text("Keep") } },
                    title = { Text("Unpair ${d.peer.name}?") }, text = { Text("It loses access to this device right away, even in the middle of a transfer.") })
            }
            Heading("On this network")
            val fresh = nearby.filter { n -> paired.none { it.peer.fingerprint == n.fingerprint } }
            if (fresh.isEmpty()) Note("Looking for devices with DirDuo's Devices screen open…")
            fresh.forEach { n ->
                ListItem({ Text(n.name) }, leadingContent = { Icon(Icons.Rounded.Devices, null) },
                    supportingContent = { Text(n.address.address?.hostAddress ?: "") },
                    trailingContent = {
                        Button({
                            connecting = n.fingerprint
                            scope.launch {
                                val said = try {
                                    val p = withContext(Dispatchers.IO) { peers.pair(n.address) }
                                    if (p != null) "Paired with ${p.name}" else "Not paired: one side said no"
                                } catch (e: Exception) { e.message ?: "Couldn't pair" }
                                connecting = null
                                snack.showSnackbar(said)
                            }
                        }, enabled = connecting == null) { Text(if (connecting == n.fingerprint) "Pairing…" else "Pair") }
                    })
            }
        }
    }
}

/** Shown over any screen: the other device may be the one that started it. */
@Composable fun CodeDialog(app: App) {
    val prompt by app.peers.prompt.collectAsState()
    prompt?.let { p ->
        AlertDialog({ p.answer.complete(false) },
            title = { Text("Pair with ${p.peer.name}?") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text(p.code.chunked(3).joinToString(" "), fontSize = 44.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 12.dp).testTag("code"))
                    Text("Check that the other device shows the same code. Pairing gives it full access to your files; you can cut it back to read only afterwards.")
                }
            },
            confirmButton = { Button({ p.answer.complete(true) }) { Text("Codes match") } },
            dismissButton = { TextButton({ p.answer.complete(false) }) { Text("Cancel") } })
    }
}

@Composable private fun Heading(t: String) =
    Text(t, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp, 20.dp, 16.dp, 4.dp))

@Composable private fun Note(t: String) =
    Text(t, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp, 8.dp))
