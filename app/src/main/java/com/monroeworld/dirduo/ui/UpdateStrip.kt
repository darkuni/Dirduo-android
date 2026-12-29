package com.monroeworld.dirduo.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.update.Stage
import com.monroeworld.dirduo.update.UpdateState
import com.monroeworld.dirduo.update.Version

private fun line(s: UpdateState) = when (s.stage) {
    Stage.DOWNLOADING -> "Downloading, ${s.percent}%"
    Stage.INSTALLING -> "Handing it to Android…"
    else -> "DirDuo closes while it updates."
}

private fun news(c: Context, v: Version) { runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/darkuni/dirduo-android/releases/tag/v$v"))) } }

/** A quiet line above the buttons when there's a new version. */
@Composable fun UpdateStrip(app: App) {
    val s by app.updates.state.collectAsState()
    val v = s.version ?: return
    if (s.waved) return
    val c = LocalContext.current
    Surface(Modifier.testTag("update"), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp)) {
            Text("DirDuo $v is ready", style = MaterialTheme.typography.labelLarge)
            Text(s.said ?: line(s), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (s.stage == Stage.READY) Row(Modifier.align(Alignment.End)) {
                TextButton(app.updates::notNow) { Text("Not now") }
                TextButton({ news(c, v) }) { Text("What's new") }
                TextButton(app.updates::install) { Text("Update") }
            } else LinearProgressIndicator({ s.percent / 100f }, Modifier.fillMaxWidth().padding(end = 12.dp, top = 8.dp, bottom = 10.dp))
        }
    }
}

/** The same, with its settings, on the About screen. */
@Composable fun UpdateSettings(app: App) {
    val u = app.updates
    val s by u.state.collectAsState()
    val c = LocalContext.current
    var checks by remember { mutableStateOf(u.checks) }
    var betas by remember { mutableStateOf(u.betas) }
    val v = s.version
    if (v != null) ListItem({ Text("DirDuo $v is ready") }, supportingContent = {
        Column {
            Text(s.said ?: line(s))
            if (s.stage == Stage.READY) Row { Button(u::install) { Text("Update") }; Spacer(Modifier.width(8.dp)); TextButton({ news(c, v) }) { Text("What's new") } }
        }
    }) else ListItem({ Text("Check for updates") }, Modifier.clickable(enabled = !s.checking) { u.check(true) },
        supportingContent = { Text(if (s.checking) "Looking…" else s.said ?: "New versions come from DirDuo's GitHub page.") })
    ListItem({ Text("Look for updates once a day") }, trailingContent = { Switch(checks, { checks = it; u.checks = it }) })
    ListItem({ Text("Include betas") }, trailingContent = { Switch(betas, { betas = it; u.betas = it; u.check(true) }) })
}
