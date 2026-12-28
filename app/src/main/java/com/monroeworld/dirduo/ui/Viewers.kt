package com.monroeworld.dirduo.ui

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.monroeworld.dirduo.vfs.*
import com.monroeworld.dirduo.view.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable fun Page(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    BackHandler(onBack = back)
    Scaffold(topBar = {
        TopAppBar({ Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } }, actions = actions)
    }, content = content)
}

/** Loads off the main thread and shows either the result, a spinner, or what went wrong. */
@Composable fun <T : Any> Loaded(key: Any?, load: suspend () -> T, content: @Composable (T) -> Unit) {
    val r by produceState<Result<T>?>(null, key) { value = withContext(Dispatchers.IO) { runCatching { load() } } }
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        val v = r
        if (v == null) CircularProgressIndicator()
        else v.fold({ content(it) }) { Text(it.message ?: "Can't open this file", Modifier.padding(24.dp)) }
    }
}

private fun decode(fs: FileSystem, n: Node): Bitmap {
    val b = fs.read(n.path).use { it.readUpTo(80 * 1024 * 1024) }
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(b, 0, b.size, o)
    if (o.outWidth <= 0) throw java.io.IOException("Not a picture this phone can show")
    var s = 1
    while (o.outWidth / s > 4096 || o.outHeight / s > 4096) s *= 2
    val m = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: throw java.io.IOException("This picture is damaged")
    val turn = runCatching { ExifInterface(b.inputStream()).rotationDegrees }.getOrDefault(0)
    return if (turn == 0) m else Bitmap.createBitmap(m, 0, 0, m.width, m.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
}

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable fun ImageScreen(fs: FileSystem, first: Node, back: () -> Unit) {
    val all by produceState(listOf(first)) {
        value = withContext(Dispatchers.IO) { runCatching { fs.list(parentPath(first.path)).filter { it.ext in imageTypes }.sortedWith(naturalOrder) }.getOrNull() }?.takeIf { l -> l.any { it.path == first.path } } ?: value
    }
    key(all) {
        val pager = rememberPagerState(all.indexOfFirst { it.path == first.path }.coerceAtLeast(0)) { all.size }
        var zoomed by remember { mutableStateOf(false) }
        LaunchedEffect(pager.currentPage) { zoomed = false }
        Page(all[pager.currentPage].name, back) { pad ->
            HorizontalPager(pager, Modifier.padding(pad).fillMaxSize().background(Color.Black).testTag("image"), userScrollEnabled = !zoomed) { i ->
                Loaded(all[i].path, { decode(fs, all[i]).asImageBitmap() }) { bmp ->
                    var scale by remember { mutableFloatStateOf(1f) }
                    var at by remember { mutableStateOf(Offset.Zero) }
                    val move = rememberTransformableState { z, pan, _ ->
                        scale = (scale * z).coerceIn(1f, 12f); at = if (scale == 1f) Offset.Zero else at + pan; zoomed = scale > 1f
                    }
                    Image(bmp, all[i].name, Modifier.fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; at = Offset.Zero } else scale = 3f; zoomed = scale > 1f }) }
                        .transformable(move, canPan = { scale > 1f })
                        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = at.x; translationY = at.y })
                }
            }
        }
    }
}

private const val TEXT_LIMIT = 1_500_000

@Composable fun TextScreen(fs: FileSystem, n: Node, onHex: () -> Unit, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var leaving by remember { mutableStateOf(false) }
    var trouble by remember { mutableStateOf<String?>(null) }
    val whole = n.size <= TEXT_LIMIT
    val changed = saved != null && saved != text
    val leave = { if (changed) leaving = true else back() }
    Page((if (changed) "• " else "") + n.name, leave, {
        TextButton(onHex, enabled = !changed) { Text("Hex") }
        if (fs.writable && whole) TextButton({
            val now = text
            scope.launch { try { withContext(Dispatchers.IO) { saveText(fs, n, now) }; saved = now } catch (e: Exception) { trouble = e.message ?: "Couldn't save" } }
        }, enabled = changed) { Text("Save") }
    }) { pad ->
        Box(Modifier.padding(pad).imePadding()) {
            Loaded(n.path, {
                val b = fs.read(n.path).use { it.readUpTo(TEXT_LIMIT) }
                decodeText(b) ?: if (whole) throw java.io.IOException("This isn't plain text. Try Hex.") else b.decodeToString()
            }) { loaded ->
                LaunchedEffect(loaded) { text = loaded; saved = loaded }
                Column(Modifier.fillMaxSize()) {
                    if (!whole) Text("Showing the first part. The file is too big to edit here.", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    BasicTextField(text, { text = it }, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("text"), readOnly = !fs.writable || !whole,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Monospace), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary))
                }
            }
        }
    }
    if (leaving) AlertDialog({ leaving = false }, { TextButton(back) { Text("Discard changes") } }, dismissButton = { TextButton({ leaving = false }) { Text("Keep editing") } }, title = { Text("Leave without saving?") })
    trouble?.let { AlertDialog({ trouble = null }, { TextButton({ trouble = null }) { Text("Close") } }, title = { Text("Not saved") }, text = { Text(it) }) }
}

private const val HEX_BLOCK = 4096

@Composable fun HexScreen(fs: FileSystem, n: Node, back: () -> Unit) = Page(n.name, back) { pad ->
    val blocks = ((n.size + HEX_BLOCK - 1) / HEX_BLOCK).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    if (blocks == 0) Text("This file is empty.", Modifier.padding(pad).padding(16.dp))
    LazyColumn(Modifier.padding(pad).fillMaxSize().padding(horizontal = 8.dp).testTag("hex")) {
        items(blocks) { i ->
            val at = i.toLong() * HEX_BLOCK
            val lines by produceState<String?>(null, i) {
                value = withContext(Dispatchers.IO) {
                    runCatching { fs.read(n.path, at).use { it.readUpTo(HEX_BLOCK) } }.map { b -> (b.indices step 8).joinToString("\n") { hexLine(at + it, b, it, minOf(8, b.size - it)) } }.getOrElse { it.message ?: "Can't read this part" }
                }
            }
            Text(lines ?: "…", Modifier.horizontalScroll(rememberScrollState()).then(if (lines == null) Modifier.height(4000.dp) else Modifier), fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp, softWrap = false)
        }
    }
}

@Composable fun PdfScreen(fs: FileSystem, n: Node, back: () -> Unit) {
    val c = LocalContext.current
    Page(n.name, back) { pad ->
        Box(Modifier.padding(pad)) {
            Loaded(n.path, { PdfRenderer(ParcelFileDescriptor.open(localCopy(c, fs, n), ParcelFileDescriptor.MODE_READ_ONLY)) }) { pdf ->
                val lock = remember { Mutex() }
                val scope = rememberCoroutineScope()
                DisposableEffect(pdf) { onDispose { kotlin.concurrent.thread { kotlinx.coroutines.runBlocking { lock.withLock { pdf.close() } } } } }
                BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
                    val w = constraints.maxWidth.coerceIn(1, 2200)
                    LazyColumn(Modifier.testTag("pdf"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(pdf.pageCount) { i ->
                            val bmp by produceState<Bitmap?>(null, i, w) {
                                value = withContext(Dispatchers.IO) { lock.withLock { runCatching { pdf.openPage(i).use { p ->
                                    Bitmap.createBitmap(w, (w.toLong() * p.height / p.width).toInt().coerceIn(1, 8000), Bitmap.Config.ARGB_8888).also { it.eraseColor(-1); p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                                } }.getOrNull() } }
                            }
                            bmp?.let { Image(it.asImageBitmap(), "Page ${i + 1}", Modifier.fillMaxWidth()) } ?: Box(Modifier.fillMaxWidth().aspectRatio(.72f).background(Color.White))
                        }
                    }
                }
            }
        }
    }
}

private class Table(val name: String, val columns: List<String>, val rows: List<List<String>>, val more: Boolean)

@Composable fun DatabaseScreen(fs: FileSystem, n: Node, back: () -> Unit) {
    val c = LocalContext.current
    var open by remember { mutableStateOf<String?>(null) }
    Page(open ?: n.name, { if (open != null) open = null else back() }) { pad ->
        Box(Modifier.padding(pad)) {
            // Always a copy: SQLite writes journal files next to anything it opens.
            fun <T> db(block: (SQLiteDatabase) -> T): T {
                val f = java.io.File(java.io.File(c.cacheDir, "open").apply { mkdirs() }, "view-${n.path.hashCode()}.db")
                fs.read(n.path).use { i -> f.outputStream().use { i.copyTo(it) } }
                try { return SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS) { throw java.io.IOException("This isn't a readable database") }.use(block) } finally { f.delete() }
            }
            val t = open
            if (t == null) Loaded(n.path, { db { d -> d.rawQuery("SELECT name FROM sqlite_master WHERE type IN ('table','view') ORDER BY name", null).use { q -> generateSequence { if (q.moveToNext()) q.getString(0) else null }.toList() } } }) { names ->
                LazyColumn(Modifier.fillMaxSize()) { items(names) { ListItem({ Text(it) }, Modifier.clickable { open = it }) } }
            } else Loaded(t, { db { d -> d.rawQuery("SELECT * FROM \"${t.replace("\"", "\"\"")}\" LIMIT 501", null).use { q ->
                val rows = generateSequence { if (q.moveToNext()) List(q.columnCount) { i -> if (q.getType(i) == android.database.Cursor.FIELD_TYPE_BLOB) "(${q.getBlob(i).size} bytes)" else q.getString(i) ?: "null" } else null }.toList()
                Table(t, q.columnNames.toList(), rows.take(500), rows.size > 500)
            } } }) { v ->
                LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    item { Row { v.columns.forEach { Text(it, Modifier.width(150.dp).padding(8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) } } }
                    items(v.rows) { r -> Row { r.forEach { Text(it, Modifier.width(150.dp).padding(8.dp), maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) } } }
                    if (v.more) item { Text("Showing the first 500 rows.", Modifier.padding(12.dp)) }
                }
            }
        }
    }
}

/** Music plays the rest of its folder; video picks up subtitle files named after it. */
@OptIn(UnstableApi::class)
@Composable fun PlayerScreen(fs: FileSystem, n: Node, back: () -> Unit) {
    val c = LocalContext.current
    val audio = n.ext in audioTypes
    var title by remember { mutableStateOf(n.name) }
    var trouble by remember { mutableStateOf<String?>(null) }
    val player = remember {
        ExoPlayer.Builder(c).setMediaSourceFactory(DefaultMediaSourceFactory(c).setDataSourceFactory(FsDataSource.Factory(fs)))
            .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(if (audio) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build().apply {
                addListener(object : androidx.media3.common.Player.Listener {
                    override fun onMediaItemTransition(i: MediaItem?, r: Int) { i?.mediaId?.let { title = it } }
                    override fun onPlayerError(e: androidx.media3.common.PlaybackException) { trouble = "Can't play this file (${e.errorCodeName.lowercase().replace('_', ' ')})" }
                })
            }
    }
    LaunchedEffect(Unit) {
        val near = withContext(Dispatchers.IO) { runCatching { fs.list(parentPath(n.path)).sortedWith(naturalOrder) }.getOrDefault(listOf(n)) }
        val queue = if (audio) near.filter { it.ext in audioTypes }.ifEmpty { listOf(n) } else listOf(n)
        // The player only accepts calls from the thread that made it.
        withContext(Dispatchers.Main.immediate) {
        player.setMediaItems(queue.map { m ->
            val stem = m.name.substringBeforeLast('.')
            val subs = if (audio) emptyList() else near.filter { it.ext in setOf("srt", "vtt", "ass", "ssa") && it.name.startsWith(stem) }.map { s ->
                val lang = s.name.removePrefix(stem).substringBeforeLast('.').trim('.').ifEmpty { null }
                MediaItem.SubtitleConfiguration.Builder(mediaUri(s.path)).setMimeType(when (s.ext) { "srt" -> MimeTypes.APPLICATION_SUBRIP; "vtt" -> MimeTypes.TEXT_VTT; else -> MimeTypes.TEXT_SSA })
                    .setLanguage(lang).setLabel(lang ?: "Subtitles").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
            }
            MediaItem.Builder().setMediaId(m.name).setUri(mediaUri(m.path)).setSubtitleConfigurations(subs).build()
        }, queue.indexOfFirst { it.path == n.path }.coerceAtLeast(0), 0)
        player.prepare(); player.play()
        }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    Page(title, back) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().background(Color.Black)) {
            trouble?.let { Text(it, Modifier.padding(16.dp), color = Color.White) }
            AndroidView({ PlayerView(it).apply { this.player = player; keepScreenOn = !audio; setShowSubtitleButton(!audio); if (audio) { controllerShowTimeoutMs = 0; controllerHideOnTouch = false } } }, Modifier.fillMaxSize().testTag("player"))
        }
    }
}
