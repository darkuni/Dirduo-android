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
import com.monroeworld.dirduo.jobs.RenamePlan
import com.monroeworld.dirduo.jobs.applyRename
import com.monroeworld.dirduo.storageRoots
import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.LocalFileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.naturalOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** A place the tree can start: a drive or a paired device. */
data class Root(val fs: FileSystem, val node: Node, val label: String, val remote: Boolean)

data class Row(val root: Root, val node: Node, val depth: Int, val isRoot: Boolean) {
    val key get() = root.fs.id + ":" + node.path
}

/** One tree. Folders open in place, so two distant folders can be on screen at once. */
class PaneState(private val scope: CoroutineScope, private val say: (String) -> Unit) {
    val roots = mutableStateListOf<Root>()
    private val kids = mutableStateMapOf<String, List<Node>>()
    private val open = mutableStateMapOf<String, Boolean>()
    val busy = mutableStateMapOf<String, Boolean>()
    val selected = mutableStateMapOf<String, Row>()
    var showHidden by mutableStateOf(false)
    /** The folder that pastes and new folders land in. */
    var here by mutableStateOf<Row?>(null)

    private fun key(r: Root, n: Node) = r.fs.id + ":" + n.path
    fun isOpen(row: Row) = open[row.key] == true

    val rows: List<Row> get() {
        val out = ArrayList<Row>()
        fun add(r: Root, n: Node, depth: Int) {
            out += Row(r, n, depth, depth == 0)
            if (open[key(r, n)] == true) kids[key(r, n)]?.forEach { if (showHidden || !it.hidden) add(r, it, depth + 1) }
        }
        roots.forEach { add(it, it.node, 0) }
        return out
    }

    fun setRoots(new: List<Root>) {
        roots.clear(); roots.addAll(new)
        val ids = new.map { key(it, it.node) }
        if (here?.let { h -> new.none { it.fs.id == h.root.fs.id } } != false)
            here = new.firstOrNull()?.let { Row(it, it.node, 0, true) }
        selected.keys.retainAll { k -> ids.any { k.startsWith(it) } }
    }

    fun toggle(row: Row) {
        here = row
        if (open.remove(row.key) != null) return
        load(row.root, row.node) { open[row.key] = true }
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
            open.keys.filter { it.startsWith(r.fs.id + ":") }.forEach { k ->
                val path = k.removePrefix(r.fs.id + ":")
                load(r, Node(path, true)) {
                    val now = kids[k].orEmpty().map { r.fs.id + ":" + it.path }.toSet()
                    val prefix = path.trimEnd('/') + "/"
                    selected.values.filter { it.root.fs.id == r.fs.id && it.node.path.startsWith(prefix) &&
                        !it.node.path.removePrefix(prefix).contains('/') && it.key !in now }.forEach { selected.remove(it.key) }
                }
            }
        }
    }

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
    private val remotes = HashMap<String, FileSystem>()

    init {
        viewModelScope.launch { duo.peers.paired.collect { reloadRoots() } }
        viewModelScope.launch { duo.jobs.finished.drop(1).collect { panes.forEach(PaneState::refresh) } }
        if (duo.peers.sharingWanted) io { duo.peers.startSharing() }
    }

    fun reloadRoots() {
        val local = LocalFileSystem()
        val paired = duo.peers.paired.value
        val list = storageRoots(duo).map { (n, f) -> Root(local, Node(f.path, true), n, false) } + paired.map { d ->
            val fs = remotes.getOrPut(d.peer.fingerprint) { duo.peers.fileSystem(d) }
            Root(fs, Node("/", true), d.peer.name, true)
        }
        (remotes.keys - paired.map { it.peer.fingerprint }.toSet()).forEach { fp -> remotes.remove(fp)?.let { io { it.close() } } }
        panes.forEach { it.setRoots(list) }
    }

    private fun io(block: () -> Unit) {
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { block() } } catch (e: Exception) { message = e.message ?: "That didn't work" }
        }
    }

    /** Selected rows, minus anything already inside a selected folder. */
    fun picked(): List<Row> {
        val all = source.selected.values.toList()
        return all.filter { r -> all.none { it !== r && it.root.fs.id == r.root.fs.id && r.node.path.startsWith(it.node.path.trimEnd('/') + "/") } }
    }

    fun transfer(move: Boolean) {
        val to = dest.here ?: return
        val dir = if (to.node.isDir) to.node.path else return
        if (to.root.remote && dir == "/") { message = "Open a storage on ${to.root.label} first"; return }
        picked().groupBy { it.root.fs }.forEach { (fs, rows) -> duo.jobs.copy(fs, rows.map { it.node }, to.root.fs, dir, move) }
        source.selected.clear()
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

    override fun onCleared() { remotes.values.toList().forEach { fs -> kotlin.concurrent.thread { fs.close() } } }
}
