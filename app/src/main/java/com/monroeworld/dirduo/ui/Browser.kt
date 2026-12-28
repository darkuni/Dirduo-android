package com.monroeworld.dirduo.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.archive.ArchiveFileSystem
import com.monroeworld.dirduo.net.DlnaFileSystem
import com.monroeworld.dirduo.net.findMediaServers
import com.monroeworld.dirduo.net.open
import com.monroeworld.dirduo.jobs.RenamePlan
import com.monroeworld.dirduo.jobs.applyRename
import com.monroeworld.dirduo.storageRoots
import com.monroeworld.dirduo.vault.VaultFileSystem
import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.LocalFileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.RootFileSystem
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.naturalOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** A place the tree can start: a drive or a paired device. */
enum class RootKind { DRIVE, DEVICE, SERVER, ARCHIVE, VAULT, FAVORITE, ROOT, MEDIA }
data class Root(val fs: FileSystem, val node: Node, val label: String, val kind: RootKind) {
    val id = if (kind == RootKind.FAVORITE) "fav:${node.path}|${fs.id}" else fs.id
    val remote get() = kind == RootKind.DEVICE || kind == RootKind.SERVER
}

data class Row(val root: Root, val node: Node, val depth: Int, val isRoot: Boolean) {
    val key get() = root.id + ":" + node.path
}

/** One tree. Folders open in place, so two distant folders can be on screen at once. */
class PaneState(private val scope: CoroutineScope, private val say: (String) -> Unit) {
    val roots = mutableStateListOf<Root>()
    private val kids = mutableStateMapOf<String, List<Node>>()
    private val open = mutableStateMapOf<String, Boolean>()
    /** Archives opened in place, by the key of the file they came from. */
    private val inside = mutableStateMapOf<String, Root>()
    val busy = mutableStateMapOf<String, Boolean>()
    val selected = mutableStateMapOf<String, Row>()
    var showHidden by mutableStateOf(false)
    /** The folder that pastes and new folders land in. */
    var here by mutableStateOf<Row?>(null)

    private fun key(r: Root, n: Node) = r.id + ":" + n.path
    fun isOpen(row: Row) = open[row.key] == true

    val rows: List<Row> get() {
        val out = ArrayList<Row>()
        fun add(r: Root, n: Node, depth: Int) {
            out += Row(r, n, depth, depth == 0)
            val k = key(r, n)
            if (open[k] != true) return
            val box = inside[k]
            val list = if (box != null) kids[key(box, box.node)] else kids[k]
            list?.forEach { if (showHidden || !it.hidden) add(box ?: r, it, depth + 1) }
        }
        roots.forEach { add(it, it.node, 0) }
        return out
    }

    fun setRoots(new: List<Root>) {
        roots.clear(); roots.addAll(new)
        val ids = new.map { key(it, it.node) }
        if (here?.let { h -> new.none { it.id == h.root.id } } != false)
            new.firstOrNull()?.let { r -> Row(r, r.node, 0, true).let { here = it; if (!isOpen(it)) toggle(it) } } ?: run { here = null }
        selected.keys.retainAll { k -> ids.any { k.startsWith(it) } }
    }

    fun toggle(row: Row) {
        if (row.node.isDir) here = row
        if (open.remove(row.key) != null) { inside.remove(row.key)?.let { box -> selected.values.filter { it.root === box }.forEach { selected.remove(it.key) } }; return }
        if (!row.node.isDir) return openArchive(row)
        load(row.root, row.node) { open[row.key] = true }
    }

    private fun openArchive(row: Row) {
        busy[row.key] = true
        scope.launch {
            try {
                val box = withContext(Dispatchers.IO) { ArchiveFileSystem(File(row.node.path)) }
                val r = Root(box, Node("/", true), row.node.name, RootKind.ARCHIVE)
                kids[key(r, r.node)] = box.list("/").sortedWith(naturalOrder)
                inside[row.key] = r
                open[row.key] = true
            } catch (e: Exception) { say("Can't open ${row.node.name}: ${e.message ?: "it may be damaged"}") } finally { busy.remove(row.key) }
        }
    }

    private fun load(r: Root, n: Node, then: () -> Unit = {}) {
        val k = key(r, n)
        busy[k] = true
        scope.launch {
            try {
                kids[k] = withContext(Dispatchers.IO) { r.fs.list(n.path).sortedWith(naturalOrder) }
                then()
            } catch (e: IOException) { open.remove(k); say(e.message ?: "Can't open ${n.name}") } finally { busy.remove(k) }
        }
    }

    fun refresh() {
        roots.toList().forEach { r ->
            open.keys.filter { it.startsWith(r.id + ":") && it !in inside && (it.removePrefix(r.id + ":").trimEnd('/') + "/").startsWith(r.node.path.trimEnd('/') + "/") }.forEach { k ->
                val path = k.removePrefix(r.id + ":")
                load(r, Node(path, true)) {
                    val now = kids[k].orEmpty().map { r.id + ":" + it.path }.toSet()
                    val prefix = path.trimEnd('/') + "/"
                    selected.values.filter { it.root.id == r.id && it.node.path.startsWith(prefix) &&
                        !it.node.path.removePrefix(prefix).contains('/') && it.key !in now }.forEach { selected.remove(it.key) }
                }
            }
        }
    }

    /** Folders on this device that are open right now, for watching. */
    val openLocal: Set<String> get() = roots.filter { it.fs is LocalFileSystem }.flatMap { r ->
        open.keys.filter { it.startsWith(r.id + ":") && it !in inside }.map { it.removePrefix(r.id + ":") }
    }.toSet()

    fun mark(row: Row) { if (selected.remove(row.key) == null && !row.isRoot) selected[row.key] = row }
}

class Browser(app: Application) : AndroidViewModel(app) {
    private val duo = app as App
    var message by mutableStateOf<String?>(null)
    val panes = List(2) { PaneState(viewModelScope) { message = it } }
    var active by mutableIntStateOf(0)
    var single by mutableStateOf(false)
    val source get() = panes[active]
    val dest get() = panes[1 - active]
    private val prefs = app.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE)
    val rootPossible = RootFileSystem.available()
    var rootOn by mutableStateOf(rootPossible && prefs.getBoolean("root", false))
        private set

    private var media = listOf<Root>()
    private val watchers = HashMap<String, android.os.FileObserver>()
    private var pending: kotlinx.coroutines.Job? = null
    private val remotes = HashMap<String, FileSystem>()

    init {
        viewModelScope.launch { androidx.compose.runtime.snapshotFlow { panes.flatMap { it.openLocal }.toSet() }.collect(::watch) }
        viewModelScope.launch { duo.peers.paired.collect { reloadRoots() } }
        viewModelScope.launch { duo.servers.servers.drop(1).collect { reloadRoots() } }
        viewModelScope.launch { duo.vault.open.drop(1).collect { reloadRoots() } }
        viewModelScope.launch { duo.jobs.finished.drop(1).collect { panes.forEach(PaneState::refresh) } }
        if (duo.peers.sharingWanted) io { duo.peers.startSharing() }
    }


    /** Re-reads open folders shortly after another app changes one. Bursts, like a long copy, count as one change. */
    private fun watch(paths: Set<String>) {
        (watchers.keys - paths).toList().forEach { watchers.remove(it)?.stopWatching() }
        (paths - watchers.keys).take(200 - watchers.size.coerceAtMost(200)).forEach { p ->
            val mask = android.os.FileObserver.CREATE or android.os.FileObserver.DELETE or android.os.FileObserver.MOVED_FROM or
                android.os.FileObserver.MOVED_TO or android.os.FileObserver.CLOSE_WRITE
            @Suppress("DEPRECATION")
            watchers[p] = object : android.os.FileObserver(p, mask) {
                override fun onEvent(event: Int, name: String?) {
                    if (name == null || name.endsWith(".ddpart")) return
                    viewModelScope.launch {
                        if (pending?.isActive == true) return@launch
                        pending = launch { kotlinx.coroutines.delay(700); panes.forEach(PaneState::refresh) }
                    }
                }
            }.also { it.startWatching() }
        }
    }

    /** Coming back from another app: drives and files may both have changed. */
    fun lookAgain() { reloadRoots(); panes.forEach(PaneState::refresh) }

    fun reloadRoots() {
        val local = LocalFileSystem()
        // A paired PC only visits; it never announces files of its own, so there's nothing to show for it.
        val paired = duo.peers.paired.value.filter { it.lastHost != null }
        val servers = duo.servers.servers.value
        val list = storageRoots(duo).map { (n, f) -> Root(local, Node(f.path, true), n, RootKind.DRIVE) } + paired.map { d ->
            val fs = remotes.getOrPut(d.peer.fingerprint) { duo.peers.fileSystem(d) }
            Root(fs, Node("/", true), d.peer.name, RootKind.DEVICE)
        } + servers.map { s ->
            // Edited settings make a new connection; a newly learned key doesn't.
            val k = "server:" + s.copy(pin = null).hashCode() + s.id
            Root(remotes.getOrPut(k) { s.open { pin -> duo.servers.pin(s.id, pin) } }, Node("/", true), s.title, RootKind.SERVER)
        }
        val withVault = duo.vault.open.value?.let { list + Root(VaultFileSystem(it), Node("/", true), "Vault", RootKind.VAULT) } ?: list
        val stars = favorites().filter { File(it).isDirectory }.map { Root(local, Node(it, true), it.substringAfterLast('/'), RootKind.FAVORITE) }
        val live = paired.map { it.peer.fingerprint } + servers.map { "server:" + it.copy(pin = null).hashCode() + it.id }
        (remotes.keys - live.toSet()).forEach { fp -> remotes.remove(fp)?.let { io { it.close() } } }
        panes.forEach { it.setRoots(withVault + media + stars + if (rootOn) listOf(Root(RootFileSystem(), Node("/", true), "Root", RootKind.ROOT)) else emptyList()) }
    }

    private fun favorites() = prefs.getStringSet("favorites", emptySet())!!.sortedBy { it.substringAfterLast('/').lowercase() }

    fun favorite(paths: List<String>, on: Boolean) {
        val now = favorites().toSet()
        prefs.edit().putStringSet("favorites", if (on) now + paths else now - paths.toSet()).apply()
        reloadRoots()
        source.selected.clear()
    }

    fun useRoot(on: Boolean) {
        viewModelScope.launch {
            // Asking for a listing is what makes the root manager show its own prompt.
            if (on) try { withContext(Dispatchers.IO) { RootFileSystem().list("/") } } catch (e: IOException) { message = e.message; return@launch }
            rootOn = on
            prefs.edit().putBoolean("root", on).apply()
            reloadRoots()
        }
    }

    var lookingForMedia by mutableStateOf(false)
        private set

    fun findMedia() {
        if (lookingForMedia) return
        lookingForMedia = true
        viewModelScope.launch {
            // Android drops multicast replies unless an app says it's listening.
            val lock = duo.getSystemService(android.net.wifi.WifiManager::class.java).createMulticastLock("dirduo-dlna")
            try {
                lock.acquire()
                val found = withContext(Dispatchers.IO) { findMediaServers() }
                media = found.map { Root(DlnaFileSystem(it), Node("/", true), it.name, RootKind.MEDIA) }
                message = if (found.isEmpty()) "No media servers answered on this network" else "Found ${found.size}: ${found.joinToString { it.name }}"
                reloadRoots()
            } catch (e: IOException) { message = "Can't search this network: ${e.message}" } finally { if (lock.isHeld) lock.release(); lookingForMedia = false }
        }
    }

    fun compress() {
        val to = dest.here ?: return
        if (to.root.kind == RootKind.DEVICE && to.node.path == "/") { message = "Open a storage on ${to.root.label} first"; return }
        picked().groupBy { it.root.fs }.forEach { (fs, rows) -> duo.jobs.zip(fs, rows.map { it.node }, to.root.fs, to.node.path) }
        source.selected.clear()
    }

    private fun io(block: () -> Unit) {
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { block() } } catch (e: Exception) { message = e.message ?: "That didn't work" }
        }
    }

    /** Selected rows, minus anything already inside a selected folder. */
    fun picked(): List<Row> {
        val all = source.selected.values.toList()
        return all.distinctBy { it.root.fs.id + it.node.path }.filter { r -> all.none { it !== r && it.root.fs.id == r.root.fs.id && it.node.path != r.node.path && r.node.path.startsWith(it.node.path.trimEnd('/') + "/") } }
    }

    fun transfer(move: Boolean) {
        val to = dest.here ?: return
        val dir = if (to.node.isDir) to.node.path else return
        if (to.root.kind == RootKind.DEVICE && dir == "/") { message = "Open a storage on ${to.root.label} first"; return }
        picked().groupBy { it.root.fs }.forEach { (fs, rows) -> duo.jobs.copy(fs, rows.map { it.node }, to.root.fs, dir, move) }
        source.selected.clear()
    }

    /** An app's APKs into their own folder in the target pane, since split apps need every piece. */
    fun backUp(apks: List<Node>, name: String) {
        val to = dest.here ?: return
        val folder = name.map { if (it in "/\\:*?\"<>|" || it.isISOControl()) '-' else it }.joinToString("").trim().ifEmpty { "App" }
        viewModelScope.launch {
            try {
                val dir = withContext(Dispatchers.IO) { com.monroeworld.dirduo.jobs.freeName(to.root.fs, to.node.path, Node(joinPath(to.node.path, folder), true)).also(to.root.fs::mkdir) }
                duo.jobs.copy(LocalFileSystem(), apks, to.root.fs, dir, false)
            } catch (e: IOException) { message = e.message }
        }
    }

    fun delete() {
        picked().groupBy { it.root.fs }.forEach { (fs, rows) -> duo.jobs.delete(fs, rows.map { it.node }) }
        source.selected.clear()
    }

    fun newFolder(name: String) {
        val at = source.here ?: return
        if (!isSafeName(name)) { message = "Not a usable name"; return }
        val pane = source
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { at.root.fs.mkdir(joinPath(at.node.path, name)) }
                if (!pane.isOpen(at)) pane.toggle(at) else pane.refresh()
            } catch (e: IOException) { message = e.message }
        }
    }

    suspend fun siblings(row: Row): Set<String> = withContext(Dispatchers.IO) {
        runCatching { row.root.fs.list(com.monroeworld.dirduo.vfs.parentPath(row.node.path)).map { it.name }.toSet() }.getOrDefault(emptySet())
    }

    fun renamePlan(rows: List<Row>, plan: List<RenamePlan>) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { applyRename(rows[0].root.fs, plan) }
                source.selected.clear()
            } catch (e: Exception) { message = e.message }
            panes.forEach(PaneState::refresh)
        }
    }

    override fun onCleared() { watchers.values.forEach { it.stopWatching() }; remotes.values.toList().forEach { fs -> kotlin.concurrent.thread { fs.close() } } }
}
