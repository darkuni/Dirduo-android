package com.monroeworld.dirduo.jobs

import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.isSafeName
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.parentPath
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pattern tokens: {name} {ext} {n} {n:3} (zero-padded) {date}. Find/replace runs on the name first.
 */
data class RenameRule(
    val pattern: String = "{name}",
    val find: String = "",
    val replace: String = "",
    val regex: Boolean = false,
    val start: Int = 1,
)

data class RenamePlan(val from: Node, val to: String, val problem: String?)

fun planRename(items: List<Node>, taken: Set<String>, rule: RenameRule): List<RenamePlan> {
    val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val names = items.mapIndexed { i, n ->
        val dot = if (n.isDir) -1 else n.name.lastIndexOf('.').takeIf { it > 0 } ?: -1
        var stem = if (dot < 0) n.name else n.name.substring(0, dot)
        val ext = if (dot < 0) "" else n.name.substring(dot + 1)
        if (rule.find.isNotEmpty())
            stem = if (rule.regex) stem.replace(Regex(rule.find), rule.replace) else stem.replace(rule.find, rule.replace)
        val number = rule.start + i
        val made = Regex("\\{(name|ext|date|n)(?::(\\d{1,2}))?\\}").replace(rule.pattern) { m ->
            when (m.groupValues[1]) {
                "name" -> stem
                "ext" -> ext
                "date" -> day.format(Date(n.modified))
                else -> number.toString().padStart(m.groupValues[2].toIntOrNull() ?: 1, '0')
            }
        }
        if (ext.isEmpty() || rule.pattern.contains("{ext}")) made else "$made.$ext"
    }
    // Android's shared storage ignores case, so "A" and "a" collide.
    val counts = names.groupingBy { it.lowercase() }.eachCount()
    val leaving = items.map { it.name.lowercase() }.toSet()
    val staying = taken.map { it.lowercase() }.toSet() - leaving
    return items.mapIndexed { i, n ->
        val name = names[i]
        RenamePlan(n, name, when {
            !isSafeName(name) -> "Not a usable name"
            counts.getValue(name.lowercase()) > 1 -> "Two items would get this name"
            name.lowercase() in staying -> "Already in this folder"
            else -> null
        })
    }
}

/** Goes through temporary names, so swaps like a->b, b->a work. If a step fails, everything is put back. */
fun applyRename(fs: FileSystem, plan: List<RenamePlan>) {
    plan.firstOrNull { it.problem != null }?.let { throw IOException("${it.from.name}: ${it.problem}") }
    val todo = plan.filter { it.to != it.from.name }
    val undo = ArrayDeque<Pair<String, String>>()
    try {
        val temps = todo.mapIndexed { i, r ->
            val t = joinPath(parentPath(r.from.path), ".ddrename-${System.nanoTime()}-$i")
            fs.rename(r.from.path, t)
            undo.addLast(t to r.from.path)
            t
        }
        todo.forEachIndexed { i, r ->
            val to = joinPath(parentPath(r.from.path), r.to)
            fs.rename(temps[i], to)
            undo.addLast(to to temps[i])
        }
    } catch (e: IOException) {
        while (undo.isNotEmpty()) undo.removeLast().let { (now, was) -> runCatching { fs.rename(now, was) } }
        throw e
    }
}
