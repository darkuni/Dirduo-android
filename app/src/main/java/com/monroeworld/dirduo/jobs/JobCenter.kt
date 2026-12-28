package com.monroeworld.dirduo.jobs

import android.content.Context
import android.content.Intent
import com.monroeworld.dirduo.vfs.FileSystem
import com.monroeworld.dirduo.vfs.Node
import com.monroeworld.dirduo.vfs.joinPath
import com.monroeworld.dirduo.vfs.parentPath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

enum class JobState { RUNNING, PAUSED, DONE, CANCELLED }

data class ClashQuestion(val incoming: Node, val existing: Node)

class Job(val id: Int, val title: String) : JobHost {
    val state = MutableStateFlow(JobState.RUNNING)
    val progress = MutableStateFlow(Progress())
    val question = MutableStateFlow<ClashQuestion?>(null)
    val failures = MutableStateFlow<List<Failure>>(emptyList())
    private val lock = Object()
    private var reply: CompletableFuture<ClashAnswer>? = null
    private var lastShown = 0L

    override fun checkpoint() = synchronized(lock) {
        while (state.value == JobState.PAUSED) lock.wait()
        if (state.value == JobState.CANCELLED) throw CancellationException()
    }

    override fun progress(p: Progress) {
        val now = System.nanoTime()
        if (now - lastShown > 80_000_000 || p.filesDone == p.filesTotal) { lastShown = now; progress.value = p }
    }

    override fun clash(incoming: Node, existing: Node): ClashAnswer {
        val f = CompletableFuture<ClashAnswer>()
        synchronized(lock) {
            if (state.value == JobState.CANCELLED) throw CancellationException()
            reply = f
        }
        question.value = ClashQuestion(incoming, existing)
        try { return f.get() } finally { question.value = null }
    }

    fun answer(a: ClashAnswer) { reply?.complete(a) }

    fun togglePause() = synchronized(lock) {
        when (state.value) {
            JobState.RUNNING -> state.value = JobState.PAUSED
            JobState.PAUSED -> state.value = JobState.RUNNING
            else -> {}
        }
        lock.notifyAll()
    }

    fun cancel() = synchronized(lock) {
        if (state.value == JobState.RUNNING || state.value == JobState.PAUSED) state.value = JobState.CANCELLED
        reply?.cancel(true)
        lock.notifyAll()
    }

    internal fun finish() = synchronized(lock) { if (state.value != JobState.CANCELLED) state.value = JobState.DONE }
}

/** Runs jobs on their own threads, outside any screen, and keeps the process alive while they work. */
class JobCenter(private val context: Context) {
    private val ids = AtomicInteger()
    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs
    /** Goes up whenever a job ends, so open panes know to look again. */
    val finished = MutableStateFlow(0)

    private fun run(title: String, work: (Transfer) -> Unit) {
        val job = Job(ids.incrementAndGet(), title)
        _jobs.update { it + job }
        runCatching { context.startForegroundService(Intent(context, WorkService::class.java)) }
        thread(name = "job-${job.id}") {
            val t = Transfer(job)
            try { work(t) } catch (_: CancellationException) {
            } catch (e: Exception) { t.failures += Failure(title, e.message ?: "Failed") }
            job.failures.value = t.failures.toList()
            job.finish()
            if (t.failures.isEmpty()) dismiss(job)
            finished.update { it + 1 }
        }
    }

    fun copy(from: FileSystem, items: List<Node>, to: FileSystem, dir: String, move: Boolean) =
        run((if (move) "Moving " else "Copying ") + count(items)) { it.copy(from, items, to, dir, move) }

    fun delete(fs: FileSystem, items: List<Node>) = run("Deleting " + count(items)) { it.delete(fs, items) }

    fun zip(from: FileSystem, items: List<Node>, to: FileSystem, dir: String) = run("Compressing " + count(items)) { t ->
        val stem = if (items.size == 1) items[0].name else parentPath(items[0].path).substringAfterLast('/').ifEmpty { "Archive" }
        t.zip(from, items, to, freeName(to, dir, Node(joinPath(dir, "$stem.zip"), false)))
    }

    fun dismiss(job: Job) = _jobs.update { it - job }

    private fun count(items: List<Node>) = if (items.size == 1) items[0].name else "${items.size} items"
}

val Job.active get() = state.value == JobState.RUNNING || state.value == JobState.PAUSED
