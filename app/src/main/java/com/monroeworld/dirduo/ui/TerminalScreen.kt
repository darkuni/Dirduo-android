package com.monroeworld.dirduo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jcraft.jsch.ChannelShell
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.net.Server
import com.monroeworld.dirduo.net.SshLink
import com.monroeworld.dirduo.term.*
import kotlinx.coroutines.*
import java.io.OutputStream

@Composable fun TerminalScreen(server: Server, back: () -> Unit) {
    val app = LocalContext.current.applicationContext as App
    val scope = rememberCoroutineScope()
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 17.sp, color = Color(0xFFE9EDF3))
    val cell = rememberTextMeasurer().let { m -> remember { m.measure("M".repeat(20), style).size.width / 20f } }
    val lineH = with(LocalDensity.current) { 17.sp.toPx() }
    var view by remember { mutableStateOf<List<AnnotatedString>>(emptyList()) }
    var note by remember { mutableStateOf<String?>("Connecting…") }
    var ctrl by remember { mutableStateOf(false) }
    val out = remember { mutableStateOf<OutputStream?>(null) }
    val outgoing = remember { kotlinx.coroutines.channels.Channel<ByteArray>(kotlinx.coroutines.channels.Channel.UNLIMITED) }
    val screen = remember { TermScreen(80, 24) { outgoing.trySend(it.toByteArray()) } }
    var channel by remember { mutableStateOf<ChannelShell?>(null) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun send(s: String) {
        val b = if (ctrl && s.length == 1 && s[0].uppercaseChar() in '@'..'_') byteArrayOf((s[0].uppercaseChar().code and 0x1f).toByte()) else s.toByteArray()
        ctrl = false
        outgoing.trySend(b)
    }
    fun arrow(c: Char) = send((if (screen.appKeys) "\u001bO" else "\u001b[") + c)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        Page(server.title, back) { pad ->
            Column(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize().background(Color(0xFF0D1219))) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clickable { focus.requestFocus(); keyboard?.show() }.padding(6.dp)) {
                    val cols = (constraints.maxWidth / cell).toInt().coerceIn(20, 400)
                    val rows = (constraints.maxHeight / lineH).toInt().coerceIn(4, 200)
                    LaunchedEffect(cols, rows, channel) {
                        synchronized(screen) { screen.resize(cols, rows) }
                        channel?.let { withContext(Dispatchers.IO) { runCatching { it.setPtySize(cols, rows, 0, 0) } } }
                    }
                    val list = rememberLazyListState()
                    LaunchedEffect(view) { if (view.isNotEmpty() && !list.isScrollInProgress && !list.canScrollForward.let { it && list.firstVisibleItemIndex < view.size - rows * 2 }) list.scrollToItem(view.size - 1) }
                    LazyColumn(Modifier.fillMaxSize().testTag("terminal"), list) { items(view.size) { Text(view[it], style = style, softWrap = false, maxLines = 1) } }
                    note?.let { Text(it, color = Color.White) }
                    // A soft keyboard edits text rather than pressing keys. A one-space box turns those edits into keystrokes.
                    val rest = TextFieldValue(" ", TextRange(1))
                    BasicTextField(rest, { v ->
                        if (v.text.isEmpty()) send("\u007f") else v.text.removePrefix(" ").takeIf { it.isNotEmpty() }?.let { send(it.replace('\n', '\r')) }
                    }, Modifier.size(1.dp).focusRequester(focus).testTag("keys").onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.DirectionUp -> arrow('A'); Key.DirectionDown -> arrow('B'); Key.DirectionRight -> arrow('C'); Key.DirectionLeft -> arrow('D')
                            Key.Enter, Key.NumPadEnter -> send("\r"); Key.Tab -> send("\t"); Key.Escape -> send("\u001b"); Key.Backspace -> send("\u007f")
                            Key.PageUp -> send("\u001b[5~"); Key.PageDown -> send("\u001b[6~"); Key.MoveHome -> arrow('H'); Key.MoveEnd -> arrow('F'); Key.Delete -> send("\u001b[3~")
                            else -> {
                                val c = e.nativeKeyEvent.getUnicodeChar(0)
                                if (e.isCtrlPressed && c in 'a'.code..'z'.code) { ctrl = true; send(c.toChar().toString()) } else return@onPreviewKeyEvent false
                            }
                        }
                        true
                    }, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.None))
                }
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).horizontalScroll(rememberScrollState())) {
                    TextButton({ send("\u001b") }) { Text("Esc") }; TextButton({ send("\t") }) { Text("Tab") }
                    TextButton({ ctrl = !ctrl }) { Text("Ctrl", fontWeight = if (ctrl) FontWeight.Black else FontWeight.Normal, textDecoration = if (ctrl) TextDecoration.Underline else null) }
                    listOf('A' to "↑", 'B' to "↓", 'D' to "←", 'C' to "→").forEach { (c, t) -> TextButton({ arrow(c) }) { Text(t) } }
                    listOf("|", "/", "-", "~").forEach { t -> TextButton({ send(t) }) { Text(t) } }
                }
            }
        }
    }

    DisposableEffect(server.id) {
        val link = SshLink(server) { app.servers.pin(server.id, it) }
        val job = scope.launch(Dispatchers.IO) {
            try {
                val c = link.shell(screen.cols, screen.rows)
                val inp = c.inputStream
                out.value = c.outputStream
                c.connect(10_000)
                withContext(Dispatchers.Main) { channel = c; note = null; focus.requestFocus() }
                launch { for (b in outgoing) out.value?.run { write(b); flush() } }
                val b = ByteArray(16 * 1024)
                var last = 0L
                while (true) {
                    val n = inp.read(b)
                    if (n < 0) break
                    val shot = synchronized(screen) {
                        screen.feed(b, n)
                        // During a flood of output, draw about 30 times a second instead of once per packet.
                        if (inp.available() > 0 && System.nanoTime() - last < 33_000_000) null else { last = System.nanoTime(); draw(screen) }
                    }
                    if (shot != null) withContext(Dispatchers.Main) { view = shot }
                }
                withContext(Dispatchers.Main) { note = "The session ended." }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { withContext(Dispatchers.Main) { note = e.message ?: "Couldn't connect" } }
        }
        onDispose { job.cancel(); kotlin.concurrent.thread { link.close() } }
    }
}

private fun draw(s: TermScreen): List<AnnotatedString> {
    val live = s.lines.mapIndexed { y, r -> line(r, if (s.cursorShown && y == s.cy) s.cx else -1) }
    return s.history.toList().takeLast(1000).map { line(it, -1) } + live
}

private fun line(r: Array<Cell>, cursor: Int): AnnotatedString = buildAnnotatedString {
    var x = 0
    while (x < r.size) {
        val c = r[x]; val from = x
        while (x < r.size && (x == from || (x != cursor && from != cursor)) && r[x].fg == c.fg && r[x].bg == c.bg && r[x].bold == c.bold && r[x].underline == c.underline) x++
        fun color(v: Int) = Color(0xFF000000 or termColor(v).toLong())
        val on = from == cursor
        withStyle(SpanStyle(color = if (on) Color(0xFF0D1219) else if (c.fg == -1) Color.Unspecified else color(c.fg), background = if (on) Color(0xFF7DB0FF) else if (c.bg == -1) Color.Unspecified else color(c.bg),
            fontWeight = if (c.bold) FontWeight.Bold else null, textDecoration = if (c.underline) TextDecoration.Underline else null)) { for (i in from until x) append(r[i].ch) }
    }
}
