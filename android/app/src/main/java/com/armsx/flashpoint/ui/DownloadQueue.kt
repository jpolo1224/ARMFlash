package com.armsx.flashpoint.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coil.imageLoader
import com.armsx.flashpoint.FpApp
import com.armsx.flashpoint.core.FpCore
import com.armsx.flashpoint.data.Library
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * The download queue of Flashpoint 14.2's launcher (its back/Downloader.ts): games from a
 * playlist's Download Playlist Entries or the grid's Download Results, fetched by a few workers
 * at once (Download Workers, 1 to 12, 4 by default) under one speed limit. Each game gets its
 * logo, its screenshot, then its game data, one connection per game as on the desktop.
 * Like the desktop's, the queue lives while ARMFlash runs and is empty again after a restart.
 */
object DownloadQueue {
    enum class State { WAITING, ACTIVE, DONE, FAILED }

    class Task(val id: String, val title: String, val gen: Int) {
        var state by mutableStateOf(State.WAITING)
        /** What was found or skipped ("Already downloaded"), or why it failed. */
        var note by mutableStateOf("")
    }

    /** One worker: the game it is on and the step it is at (the desktop's worker rows). */
    class Worker(val n: Int) {
        var task by mutableStateOf<Task?>(null)
        var step by mutableStateOf("")
        var done by mutableLongStateOf(0L)
        var total by mutableLongStateOf(0L)
        @Volatile var busy = false
    }

    /** Every task since the last Clear, in the order added. */
    val tasks = mutableStateListOf<Task>()
    val workers = mutableStateListOf<Worker>()
    /** Game id -> its data download's progress; the grid and details show it, as for Play. */
    val progress = mutableStateMapOf<String, Download>()
    var running by mutableStateOf(false)
        private set
    var done by mutableIntStateOf(0)
        private set
    var failures by mutableIntStateOf(0)
        private set
    /** Bytes a second over the last few seconds, all workers together. */
    var speed by mutableLongStateOf(0L)
        private set

    /** Waiting or under way: the queue has work left. */
    val busy: Boolean get() = done + failures < tasks.size

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val waiting = ArrayDeque<Task>()
    private var gen = 0
    private val bytes = AtomicLong(0)
    @Volatile private var rateLimit = 0L
    private var ticking = false

    fun init(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
    }

    private val prefs get() = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun workerCount() = prefs.getInt("downloadWorkerCount", 4).coerceIn(1, 12)

    /** Queue these games (id, title); ones already queued stay as they are, failed ones try again. */
    fun add(games: List<Pair<String, String>>): Int {
        var added = 0
        synchronized(lock) {
            val have = tasks.associateBy { it.id }
            val fresh = ArrayList<Task>()
            for ((id, title) in games) {
                val t = have[id]
                when {
                    t == null -> { Task(id, title, gen).also { fresh += it; waiting += it }; added++ }
                    t.state == State.FAILED -> { t.state = State.WAITING; t.note = ""; failures--; waiting += t; added++ }
                }
            }
            tasks.addAll(fresh)
        }
        start()
        return added
    }

    fun start() {
        rateLimit = prefs.getInt("downloadRateLimit", 0).coerceAtLeast(0) * 1024L
        running = true
        staff()
        tick()
    }

    /** Stop: every worker leaves its game where it got to, and Resume carries on from there. */
    fun stop() {
        running = false
    }

    /** Stop and empty the queue. */
    fun clear() {
        running = false
        synchronized(lock) {
            gen++
            waiting.clear()
            tasks.clear()
            done = 0
            failures = 0
        }
        progress.clear()
    }

    /** Download Workers or the speed limit changed in Config. */
    fun settingsChanged() {
        rateLimit = prefs.getInt("downloadRateLimit", 0).coerceAtLeast(0) * 1024L
        if (running) staff() else trim()
    }

    /** As many workers as the setting asks for; extra idle ones go, busy ones after their game. */
    private fun staff() = synchronized(lock) {
        val want = workerCount()
        while (workers.size < want) workers += Worker((workers.maxOfOrNull { it.n } ?: 0) + 1)
        trim()
        for (w in workers) if (!w.busy && waiting.isNotEmpty()) work(w)
    }

    private fun trim() = synchronized(lock) {
        val want = workerCount()
        while (workers.size > want) {
            val idle = workers.lastOrNull { !it.busy } ?: break
            workers.remove(idle)
        }
    }

    private fun next(): Task? = synchronized(lock) {
        if (!running) null else waiting.removeFirstOrNull()?.also { it.state = State.ACTIVE }
    }

    private fun work(w: Worker) {
        w.busy = true
        scope.launch {
            try {
                while (true) {
                    val t = next() ?: break
                    w.task = t
                    run(w, t)
                    w.task = null; w.step = ""; w.done = 0; w.total = 0
                    // Fewer workers wanted: this one goes once its game is done.
                    synchronized(lock) { if (workers.size > workerCount()) { workers.remove(w); return@launch } }
                }
            } finally {
                w.task = null; w.step = ""; w.done = 0; w.total = 0
                w.busy = false
            }
        }
    }

    /** The desktop worker's steps: logo, screenshot, then the game data. */
    private suspend fun run(w: Worker, t: Task) {
        val lib = (app as FpApp).library
        val notes = mutableListOf<String>()
        try {
            w.step = "Downloading logo"
            if (!image(lib.logoUrl(t.id))) notes += "No logo"
            if (!running) throw Library.Stopped()
            w.step = "Downloading screenshot"
            if (!image(lib.screenshotUrl(t.id))) notes += "No screenshot"
            if (!running) throw Library.Stopped()
            val game = FpCore.game(t.id) ?: throw IllegalStateException("Not in the database")
            val gd = game.activeData
            when {
                gd == null -> notes += "No game data to download"
                !com.armsx.flashpoint.game.Launch.plan(game).runner.ready -> notes += "Not playable on Android yet: logo and screenshot only"
                lib.zipFor(gd).isFile -> {
                    if (!gd.presentOnDisk) runCatching { FpCore.markOnDisk(gd.id, lib.zipFor(gd).name) }
                    notes += "Already downloaded"
                }
                else -> {
                    w.step = "Downloading game data"
                    w.total = gd.size
                    progress[t.id] = Download(0, gd.size)
                    lib.download(gd, gate) { d, n ->
                        w.done = d; w.total = n
                        progress[t.id] = Download(d, n)
                    }
                }
            }
            finish(t, State.DONE, notes.joinToString(". "))
        } catch (e: Library.Stopped) {
            // Back to the front of the queue, unless the queue was cleared meanwhile.
            synchronized(lock) { if (t.gen == gen) { t.state = State.WAITING; waiting.addFirst(t) } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("ARMFlash", "Download failed for ${t.title} (${t.id}): ${e.message}")
            finish(t, State.FAILED, e.message ?: e.javaClass.simpleName)
        } finally {
            progress.remove(t.id)
        }
    }

    private fun finish(t: Task, state: State, note: String) = synchronized(lock) {
        if (t.gen != gen) return@synchronized
        t.state = state
        t.note = note
        if (state == State.DONE) done++ else failures++
    }

    /**
     * Fetch an image into the launcher's image cache, where the grid and details find it.
     * False when the server has none. With On Demand Images off there is nothing to fetch.
     */
    private suspend fun image(url: String): Boolean {
        if (url.isEmpty()) return true
        val loader = app.imageLoader
        loader.diskCache?.openSnapshot(url)?.use { return true }
        val r = loader.execute(
            coil.request.ImageRequest.Builder(app).data(url).size(64)
                .memoryCachePolicy(coil.request.CachePolicy.DISABLED).build(),
        )
        return r is coil.request.SuccessResult
    }

    /** Images the cache has for this game already (both, when On Demand Images is on). */
    fun hasImages(lib: Library, id: String): Boolean {
        val cache = app.imageLoader.diskCache ?: return true
        return listOf(lib.logoUrl(id), lib.screenshotUrl(id)).all { it.isEmpty() || cache.openSnapshot(it)?.use { true } == true }
    }

    /** Counts bytes for the speed readout, keeps to the speed limit, and stops on Stop. */
    private val gate = Library.Gate { n ->
        if (!running) throw Library.Stopped()
        bytes.addAndGet(n.toLong())
        Bucket.take(n)
    }

    /** The desktop's TokenBucket: up to a second's worth at once, then the set rate. */
    private object Bucket {
        private var tokens = 0.0
        private var last = System.nanoTime()
        fun take(n: Int) {
            val rate = rateLimit
            if (rate <= 0) return
            val wait: Long
            synchronized(this) {
                val now = System.nanoTime()
                tokens = minOf(rate.toDouble(), tokens + (now - last) / 1e9 * rate)
                last = now
                tokens -= n
                wait = if (tokens < 0) (-tokens * 1000 / rate).toLong() else 0L
            }
            var left = wait
            while (left > 0) {
                if (!running) throw Library.Stopped()
                val s = minOf(left, 200L)
                Thread.sleep(s)
                left -= s
            }
        }
    }

    /** The speed readout, over the last five seconds, while the queue runs. */
    private fun tick() {
        if (ticking) return
        ticking = true
        scope.launch {
            val samples = ArrayDeque<Long>()
            try {
                while (running || workers.any { it.busy }) {
                    samples.addLast(bytes.get())
                    if (samples.size > 10) samples.removeFirst()
                    speed = if (samples.size > 1) (samples.last() - samples.first()) * 2 / (samples.size - 1) else 0L
                    if (running && !busy) running = false
                    delay(500)
                }
            } finally {
                speed = 0
                ticking = false
            }
        }
    }
}
