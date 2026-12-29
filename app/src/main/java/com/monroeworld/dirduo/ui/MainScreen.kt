package com.monroeworld.dirduo.ui

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.archive.ArchiveFileSystem
import com.monroeworld.dirduo.jobs.RenameRule
import com.monroeworld.dirduo.jobs.planRename
import com.monroeworld.dirduo.vfs.Node

private enum class Ask { NONE, DELETE, FOLDER, RENAME }

@Composable fun MainScreen(b: Browser, go: Go) {
    val app = LocalContext.current.applicationContext as App
    val snack = remember { SnackbarHostState() }
    var ask by remember { mutableStateOf(Ask.NONE) }
    LaunchedEffect(b.message) { b.message?.let { b.message = null; snack.showSnackbar(it) } }
    val keys = Modifier.onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown || ask != Ask.NONE) return@onPreviewKeyEvent false
        val some = b.source.selected.isNotEmpty()
        val editable = some && b.source.selected.values.all { it.root.fs.writable }
        when {
            e.key == Key.Tab && !e.isShiftPressed && !e.isCtrlPressed -> b.active = 1 - b.active
            some && (e.key == Key.F5 || (e.isCtrlPressed && e.key == Key.C)) -> b.transfer(false)
            editable && (e.key == Key.F6 || (e.isCtrlPressed && e.key == Key.X)) -> b.transfer(true)
            editable && e.key == Key.F2 -> ask = Ask.RENAME
            editable && e.key == Key.Delete -> ask = Ask.DELETE
            e.key == Key.F7 && b.source.here?.root?.fs?.writable == true -> ask = Ask.FOLDER
            e.isCtrlPressed && e.key == Key.F -> b.source.here?.let(go.search)
            else -> return@onPreviewKeyEvent false
        }
        true
    }
    Scaffold(
        modifier = keys,
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            Column {
                UpdateStrip(app)
                JobStrip(app)
                Actions(b, go) { ask = it }
            }
        },
    ) { pad ->
        BoxWithConstraints(Modifier.padding(pad).fillMaxSize().padding(8.dp)) {
            val wide = maxWidth > maxHeight
            if (b.single) Pane(b, b.active, Modifier.fillMaxSize(), go.open)
            else if (wide) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(2) { Pane(b, it, Modifier.weight(1f).fillMaxHeight(), go.open) }
            } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(2) { Pane(b, it, Modifier.weight(if (it == b.active) 1.35f else 1f).fillMaxWidth(), go.open) }
            }
        }
    }
    when (ask) {
        Ask.DELETE -> {
            val rows = b.picked()
            AlertDialog(
                onDismissRequest = { ask = Ask.NONE },
                title = { Text(if (rows.size == 1) "Delete ${rows[0].node.name}?" else "Delete ${rows.size} items?") },
                text = { Text("This is permanent. Folders are deleted with everything in them.") },
                confirmButton = { TextButton({ b.delete(); ask = Ask.NONE }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton({ ask = Ask.NONE }) { Text("Keep") } },
            )
        }
        Ask.FOLDER -> {
            var name by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { ask = Ask.NONE },
                title = { Text("New folder in ${b.source.here?.let(::title) ?: ""}") },
                text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.testTag("folderName")) },
                confirmButton = { TextButton({ b.newFolder(name.trim()); ask = Ask.NONE }, enabled = name.isNotBlank()) { Text("Create") } },
                dismissButton = { TextButton({ ask = Ask.NONE }) { Text("Cancel") } },
            )
        }
        Ask.RENAME -> RenameDialog(b) { ask = Ask.NONE }
        Ask.NONE -> {}
    }
}

/** Only archives on this device open in place; an APK is something to install, not a folder. */
val Row.isArchive get() = (root.kind == RootKind.DRIVE || root.kind == RootKind.FAVORITE) && node.ext != "apk" && ArchiveFileSystem.kindOf(node.name) != null

fun title(r: Row) = if (r.isRoot) r.root.label else r.node.name

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun Pane(b: Browser, i: Int, modifier: Modifier, onOpen: (Row) -> Unit) {
    val pane = b.panes[i]
    val isSource = b.active == i
    val duo = LocalDuo.current
    val tone by animateColorAsState(if (isSource) duo.source else duo.dest, label = "pane")
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(if (isSource) 2.dp else 1.dp, if (isSource) tone else MaterialTheme.colorScheme.outlineVariant, shape),
    ) {
        Row(
            Modifier.fillMaxWidth().combinedClickable(role = Role.Button) { b.active = i }.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (isSource) "FROM" else "TO", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.background(tone, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(pane.here?.let(::title) ?: "", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (pane.selected.isNotEmpty()) Text("${pane.selected.size} selected", style = MaterialTheme.typography.labelMedium, color = tone)
        }
        val rows = pane.rows
        LazyColumn(Modifier.fillMaxSize().testTag("pane$i"), contentPadding = PaddingValues(bottom = 8.dp)) {
            items(rows, key = { it.key }) { row ->
                val on = row.key in pane.selected
                Row(
                    Modifier.fillMaxWidth()
                        .background(when {
                            on -> tone.copy(alpha = .24f)
                            pane.here?.key == row.key -> MaterialTheme.colorScheme.surfaceContainerHigh
                            else -> Color.Transparent
                        })
                        .combinedClickable(
                            onLongClick = { b.active = i; pane.mark(row) },
                            onClick = {
                                b.active = i
                                if (pane.selected.isNotEmpty() && !row.isRoot && !row.node.isDir) pane.mark(row)
                                else if (row.node.isDir || row.isArchive) pane.toggle(row) else onOpen(row)
                            },
                        )
                        .heightIn(min = 48.dp).padding(start = 8.dp + 16.dp * minOf(row.depth, 8), end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (pane.busy[row.key] == true) CircularProgressIndicator(Modifier.size(22.dp).padding(2.dp), strokeWidth = 2.dp)
                    else Icon(iconFor(row, pane.isOpen(row)), null, Modifier.size(22.dp), tint = tintFor(row))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(title(row), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontWeight = if (row.isRoot) FontWeight.SemiBold else FontWeight.Normal)
                        detail(row)?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
                    }
                    if (!row.isRoot) Checkbox(on, { b.active = i; pane.mark(row) },
                        Modifier.semantics { contentDescription = "Select ${row.node.name}" }, colors = CheckboxDefaults.colors(checkedColor = tone))
                }
            }
        }
    }
}

@Composable private fun detail(row: Row): String? {
    if (row.isRoot && row.root.kind == RootKind.DRIVE) {
        val c = LocalContext.current
        val (free, all) = remember(row.key) { runCatching { android.os.StatFs(row.node.path).let { it.availableBytes to it.totalBytes } }.getOrDefault(0L to 0L) }
        return if (all > 0) "${Formatter.formatShortFileSize(c, free)} free of ${Formatter.formatShortFileSize(c, all)}" else null
    }
    if (row.isRoot) return when (row.root.kind) { RootKind.DEVICE -> "Paired device"; RootKind.SERVER -> "Server"; RootKind.VAULT -> "Unlocked"; RootKind.MEDIA -> "Media server, read-only"; RootKind.ROOT -> "The whole system. Changes here can break the device"; RootKind.FAVORITE -> row.node.path.substringBeforeLast('/'); else -> null }
    val c = LocalContext.current
    val day = if (row.node.modified > 0) DateUtils.formatDateTime(c, row.node.modified, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL or DateUtils.FORMAT_SHOW_YEAR) else null
    return listOfNotNull(if (row.node.isDir) null else Formatter.formatShortFileSize(c, row.node.size), day).joinToString("  ").ifEmpty { null }
}

val imageTypes = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
val audioTypes = setOf("mp3", "flac", "ogg", "opus", "m4a", "aac", "wav", "mid")
val videoTypes = setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "ts", "m4v")
val archiveTypes = setOf("zip", "7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "jar", "cbz")

private fun iconFor(row: Row, open: Boolean): ImageVector = when {
    row.isRoot && row.root.kind == RootKind.DEVICE -> Icons.Rounded.Devices
    row.isRoot && row.root.kind == RootKind.SERVER -> Icons.Rounded.Dns
    row.isRoot && row.root.kind == RootKind.VAULT -> Icons.Rounded.LockOpen
    row.isRoot && row.root.kind == RootKind.FAVORITE -> Icons.Rounded.Star
    row.isRoot && row.root.kind == RootKind.MEDIA -> Icons.Rounded.Dns
    row.isRoot -> Icons.Rounded.SdStorage
    row.node.isDir -> if (open) Icons.Rounded.FolderOpen else Icons.Rounded.Folder
    row.node.ext in imageTypes -> Icons.Rounded.Image
    row.node.ext in audioTypes -> Icons.Rounded.MusicNote
    row.node.ext in videoTypes -> Icons.Rounded.Movie
    row.node.ext in archiveTypes -> Icons.Rounded.Archive
    row.node.ext == "apk" -> Icons.Rounded.Android
    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

@Composable private fun tintFor(row: Row): Color = when {
    row.isRoot -> MaterialTheme.colorScheme.primary
    row.node.isDir -> LocalDuo.current.folder
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Five buttons that always fit: file actions while something is selected, places to go when nothing is. */
@Composable private fun Actions(b: Browser, go: Go, ask: (Ask) -> Unit) {
    val rows = b.source.selected.values
    var more by remember { mutableStateOf(false) }
    @Composable fun item(t: String, on: Boolean = true, f: () -> Unit) = DropdownMenuItem({ Text(t) }, { more = false; f() }, enabled = on)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.navigationBarsPadding().fillMaxWidth().padding(vertical = 4.dp)) {
            if (rows.isNotEmpty()) {
                val editable = rows.all { it.root.fs.writable }
                Action("Copy", Icons.Rounded.ContentCopy) { b.transfer(false) }
                Action("Move", Icons.AutoMirrored.Rounded.DriveFileMove, editable) { b.transfer(true) }
                Action("Rename", Icons.Rounded.DriveFileRenameOutline, editable) { ask(Ask.RENAME) }
                Action("Delete", Icons.Rounded.DeleteOutline, editable) { ask(Ask.DELETE) }
            } else {
                Action("Folder", Icons.Rounded.CreateNewFolder, b.source.here?.root?.fs?.writable == true) { ask(Ask.FOLDER) }
                Action("Search", Icons.Rounded.Search, b.source.here != null) { b.source.here?.let(go.search) }
                Action("Devices", Icons.Rounded.Devices, onClick = go.devices)
                Action("Servers", Icons.Rounded.Dns, onClick = go.servers)
            }
            Box(Modifier.weight(1f)) {
                Row { Action("More", Icons.Rounded.MoreHoriz) { more = true } }
                DropdownMenu(more, { more = false }) {
                    if (rows.isNotEmpty()) {
                        val files = rows.all { !it.node.isDir }
                        item("Share", files) { go.share(rows.toList()) }
                        item("Compress to the other pane") { b.compress() }
                        item("Open in another app", rows.size == 1 && files) { go.openWith(rows.first()) }
                        item("View as hex", rows.size == 1 && files) { go.hex(rows.first()) }
                        item("Add to favorites", rows.all { it.node.isDir && (it.root.kind == RootKind.DRIVE || it.root.kind == RootKind.FAVORITE) }) { b.favorite(rows.map { it.node.path }, true) }
                        item("Select none") { b.source.selected.clear() }
                    } else {
                        val at = b.source.here
                        item("What's using space", at != null) { go.sizes(at!!) }
                        item("Find media servers (DLNA)", !b.lookingForMedia) { b.findMedia() }
                        item("Browser access", f = go.web)
                        item("Vault", f = go.vault)
                        item("Apps", f = go.apps)
                        if (at?.root?.kind == RootKind.FAVORITE && at.isRoot) item("Remove from favorites") { b.favorite(listOf(at.node.path), false) }
                        HorizontalDivider()
                        item(if (b.single) "Two panes" else "One pane") { b.single = !b.single }
                        item(if (b.source.showHidden) "Hide hidden files" else "Show hidden files") { val to = !b.source.showHidden; b.panes.forEach { it.showHidden = to } }
                        if (b.rootPossible) item(if (b.rootOn) "Stop using root" else "Use root") { b.useRoot(!b.rootOn) }
                        item("About DirDuo", f = go.about)
                        item("Refresh") { b.reloadRoots(); b.panes.forEach(PaneState::refresh) }
                    }
                }
            }
        }
    }
}

class Go(val devices: () -> Unit, val servers: () -> Unit, val search: (Row) -> Unit, val sizes: (Row) -> Unit, val web: () -> Unit, val vault: () -> Unit,
    val apps: () -> Unit, val hex: (Row) -> Unit, val share: (List<Row>) -> Unit, val openWith: (Row) -> Unit, val open: (Row) -> Unit, val about: () -> Unit)

@Composable private fun RowScope.Action(label: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, Modifier.weight(1f), enabled = enabled, contentPadding = PaddingValues(vertical = 6.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null)
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable private fun RenameDialog(b: Browser, close: () -> Unit) {
    val rows = remember { b.picked() }
    if (rows.isEmpty()) return close()
    val parents = rows.map { it.root.fs.id + com.monroeworld.dirduo.vfs.parentPath(it.node.path) }.toSet()
    var taken by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(Unit) { taken = b.siblings(rows[0]) }
    val one = rows.size == 1
    val first: Node = rows[0].node
    // For a single item the box holds its whole name; braces are typed literally there.
    var text by remember { mutableStateOf(if (one) first.name else "{name}") }
    var find by remember { mutableStateOf("") }
    var with by remember { mutableStateOf("") }
    val plan = remember(text, find, with, taken) {
        val t = taken ?: return@remember null
        if (one) listOf(com.monroeworld.dirduo.jobs.RenamePlan(first, text, when {
            !com.monroeworld.dirduo.vfs.isSafeName(text) -> "Not a usable name"
            t.any { it.equals(text, true) && !it.equals(first.name, true) } -> "Already in this folder"
            else -> null
        })) else runCatching { planRename(rows.map { it.node }, t, RenameRule(text, find, with)) }.getOrNull()
    }
    val problem = if (parents.size > 1) "Pick items from one folder to rename together" else plan?.firstNotNullOfOrNull { it.problem }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (one) "Rename" else "Rename ${rows.size} items") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, singleLine = true, label = { Text(if (one) "Name" else "Pattern") },
                    supportingText = { if (!one) Text("{name}  {n}  {n:3}  {date}  {ext}") }, modifier = Modifier.testTag("renameText"))
                if (!one) {
                    OutlinedTextField(find, { find = it }, singleLine = true, label = { Text("Find in name") })
                    OutlinedTextField(with, { with = it }, singleLine = true, label = { Text("Replace with") })
                    plan?.take(3)?.forEach { Text("${it.from.name}  →  ${it.to}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton({ b.renamePlan(rows, plan!!); close() }, enabled = plan != null && problem == null) { Text("Rename") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}
