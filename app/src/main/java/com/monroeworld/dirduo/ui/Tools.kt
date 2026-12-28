package com.monroeworld.dirduo.ui

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.view.*
import kotlinx.coroutines.*

/** Where the space went: each bar is that item's share of the folder. Tap a folder to go in. */
@Composable fun DiskMapScreen(start: Row, back: () -> Unit) {
    val c = LocalContext.current
    val trail = remember { mutableStateListOf(start.node) }
    val here = trail.last()
    val known = remember { mutableStateMapOf<String, List<Sized>>() }
    LaunchedEffect(here.path) {
        if (here.path !in known) known[here.path] = withContext(Dispatchers.IO) { val job = coroutineContext.job; runCatching { measureFolder(start.root.fs, here.path) { !job.isActive } }.getOrDefault(emptyList()) }
    }
    Page(if (trail.size == 1) title(start) else here.name, { if (trail.size > 1) trail.removeAt(trail.lastIndex) else back() }) { pad ->
        val list = known[here.path]
        if (list == null) Box(Modifier.padding(pad).fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        else {
            val total = list.sumOf { it.bytes }.coerceAtLeast(1)
            LazyColumn(Modifier.padding(pad).fillMaxSize().testTag("diskmap"), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { Text("${Formatter.formatFileSize(c, list.sumOf { it.bytes })} in ${list.sumOf { it.files }} files", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(4.dp, 4.dp, 4.dp, 8.dp)) }
                items(list, key = { it.node.path }) { s ->
                    val share = s.bytes.toFloat() / total
                    Box(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).clickable(s.node.isDir) { trail.add(s.node) }) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(share.coerceIn(0f, 1f)).background((if (s.node.isDir) LocalDuo.current.source else LocalDuo.current.dest).copy(alpha = .35f)))
                        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (s.node.isDir) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile, null, Modifier.size(20.dp))
                            Text(s.node.name, Modifier.weight(1f).padding(horizontal = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(Formatter.formatShortFileSize(c, s.bytes), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable fun SearchScreen(at: Row, onOpen: (Row) -> Unit, back: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val hits = remember { mutableStateListOf<Node>() }
    var running by remember { mutableStateOf<Job?>(null) }
    var asked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun go() {
        running?.cancel(); hits.clear(); asked = true
        val match = nameMatcher(q.trim())
        running = scope.launch {
            withContext(Dispatchers.IO) {
                val me = coroutineContext.job
                var n = 0
                searchTree(at.root.fs, at.node.path, match, { !me.isActive || n >= 2000 }) { hit -> n++; scope.launch { if (me.isActive) hits.add(hit) } }
            }
            running = null
        }
    }
    Page("Search ${title(at)}", back) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(12.dp).testTag("query"), singleLine = true, label = { Text("Part of a name, or *.jpg") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { if (q.isNotBlank()) go() },
                trailingIcon = { TextButton({ go() }, enabled = q.isNotBlank()) { Text("Search") } })
            if (running != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (asked && hits.isEmpty()) Text("Nothing with that name here.", Modifier.padding(16.dp))
            LazyColumn(Modifier.testTag("hits")) {
                items(hits, key = { it.path }) { n ->
                    ListItem({ Text(n.name) }, Modifier.clickable(!n.isDir) { onOpen(Row(at.root, n, 1, false)) }, supportingContent = { Text(n.path.removePrefix(at.node.path).trim('/').substringBeforeLast('/', "").ifEmpty { "Right here" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingContent = { Icon(if (n.isDir) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile, null) })
                }
            }
        }
    }
}
