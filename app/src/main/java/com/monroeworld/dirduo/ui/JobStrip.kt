package com.monroeworld.dirduo.ui

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.jobs.*
import com.monroeworld.dirduo.vfs.Node

@Composable fun JobStrip(app: App) {
    val jobs by app.jobs.jobs.collectAsState()
    Column { jobs.takeLast(3).forEach { key(it.id) { JobCard(app, it) } } }
}

@Composable private fun JobCard(app: App, job: Job) {
    val p by job.progress.collectAsState()
    val state by job.state.collectAsState()
    val failures by job.failures.collectAsState()
    val question by job.question.collectAsState()
    val c = LocalContext.current
    var details by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(job.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            failures.isNotEmpty() -> "${failures.size} didn't work"
                            state == JobState.CANCELLED -> "Stopped"
                            else -> "${p.filesDone} of ${p.filesTotal}  ·  ${Formatter.formatShortFileSize(c, p.bytesDone)} of ${Formatter.formatShortFileSize(c, p.bytesTotal)}"
                        },
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (failures.isNotEmpty()) TextButton({ details = true }) { Text("See why") }
                if (job.active) {
                    IconButton(job::togglePause) {
                        if (state == JobState.PAUSED) Icon(Icons.Rounded.PlayArrow, "Resume") else Icon(Icons.Rounded.Pause, "Pause")
                    }
                    IconButton(job::cancel) { Icon(Icons.Rounded.Close, "Stop") }
                } else IconButton({ app.jobs.dismiss(job) }) { Icon(Icons.Rounded.Close, "Dismiss") }
            }
            if (job.active) LinearProgressIndicator({ if (p.bytesTotal > 0) (p.bytesDone.toFloat() / p.bytesTotal).coerceIn(0f, 1f) else 0f }, Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 4.dp))
        }
    }
    if (details) AlertDialog({ details = false }, { TextButton({ details = false }) { Text("Close") } },
        title = { Text("These didn't work") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            failures.take(12).forEach { Text("${it.path.substringAfterLast('/')}: ${it.reason}", style = MaterialTheme.typography.bodySmall) }
            if (failures.size > 12) Text("and ${failures.size - 12} more")
        } })
    question?.let { q ->
        var all by remember(q) { mutableStateOf(false) }
        fun reply(k: Clash) = job.answer(ClashAnswer(k, all))
        AlertDialog({}, confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton({ reply(Clash.REPLACE) }) { Text("Replace") }
                TextButton({ reply(Clash.REPLACE_IF_NEWER) }) { Text("Replace if newer") }
                TextButton({ reply(Clash.KEEP_BOTH) }) { Text("Keep both") }
                TextButton({ reply(Clash.SKIP) }) { Text("Skip") }
                TextButton(job::cancel) { Text("Stop the job") }
            }
        }, title = { Text("${q.incoming.name} is already there") }, text = {
            Column {
                Side("Arriving", q.incoming); Side("Already there", q.existing)
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(all, { all = it }); Text("Do this for the rest") }
            }
        })
    }
}

@Composable private fun Side(label: String, n: Node) {
    val c = LocalContext.current
    Text("$label: ${Formatter.formatFileSize(c, n.size)}, " +
        DateUtils.formatDateTime(c, n.modified, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL))
}
